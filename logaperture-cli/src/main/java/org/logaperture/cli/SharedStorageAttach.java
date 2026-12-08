/*
 * Copyright 2026 David Deuchert
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.logaperture.cli;

import com.sun.tools.attach.AttachNotSupportedException;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Starts a JVM's attach listener when its working directory is on a network share where HotSpot would reject
 * the JDK's attach trigger (doc/specs/attach-on-shared-storage.md, issue #468).
 *
 * <p>The JDK's attach creates {@code .attach_pid<pid>} in the JVM's working directory. On a CIFS share, as App
 * Service's {@code /home}, every file shows as owned by {@code nobody}, so HotSpot ignores it and the attach
 * times out. Here the trigger goes in the JVM's {@code /tmp} instead, where it has the right owner; once the
 * listener's socket exists, the JDK's attach connects to it directly. Linux only; everywhere else, and on every
 * other file system, nothing is done. Nothing here ever throws: when in doubt, the attach goes ahead as before.
 */
final class SharedStorageAttach {

    /** File systems whose file owners can't be trusted (G1). */
    static final Set<String> SHARES = Set.of("cifs", "smb3", "smbfs");

    /** SIGQUIT is signal 3: bit 2 of the masks in {@code /proc/<pid>/status}. */
    private static final long SIGQUIT_BIT = 1L << 2;

    /** How long to wait for the listener's socket (G4). */
    static final long WAIT_MILLIS = 5_000;
    private static final long POLL_MILLIS = 50;

    /** What {@link #prepare} did. */
    enum Outcome {
        /** Not Linux, not on a share, or the listener was already running: nothing done. */
        NOT_NEEDED,
        /** The listener was started. */
        STARTED,
        /** On a share, but the JVM doesn't handle SIGQUIT (G3): nothing sent. */
        NO_SIGQUIT,
        /** On a share, but the listener didn't start (no permission, or no socket in time). */
        NOT_STARTED
    }

    /** Sends SIGQUIT; a seam for the test. */
    @FunctionalInterface
    interface Quit {
        boolean send(long pid);
    }

    private final Path proc;
    private final Quit quit;
    private final long waitMillis;

    SharedStorageAttach(Path proc, Quit quit, long waitMillis) {
        this.proc = proc;
        this.quit = quit;
        this.waitMillis = waitMillis;
    }

    private static final SharedStorageAttach SYSTEM =
            new SharedStorageAttach(Path.of("/proc"), SharedStorageAttach::kill, WAIT_MILLIS);

    /**
     * Called before every {@code VirtualMachine.attach} (G2). When the JVM runs from a share and its listener
     * couldn't be started, the JDK's own attach could only fail the same way, after writing a trigger the JVM
     * rejects, a second {@code SIGQUIT} and its own 10.5 s wait: so it is refused here instead, and the caller
     * reports it as any refused attach.
     */
    static void beforeAttach(long pid) throws AttachNotSupportedException {
        if (linux()) {
            Outcome outcome = SYSTEM.prepare(pid);
            if (outcome == Outcome.NOT_STARTED || outcome == Outcome.NO_SIGQUIT) {
                throw new AttachNotSupportedException("PID " + pid + " runs from a network share and did not start "
                        + "its attach listener (" + outcome + ")");
            }
        }
    }

    /**
     * The line a failed attach adds when the JVM runs from a network share (G5), or {@code ""}.
     */
    static String hint(long pid) {
        return linux() && SYSTEM.onShare(pid) ? HINT : "";
    }

    /** True when any of these JVMs runs from a network share, for discovery's count of uninspectable JVMs. */
    static boolean anyOnShare(List<Long> pids) {
        if (!linux()) {
            return false;
        }
        for (long pid : pids) {
            if (SYSTEM.onShare(pid)) {
                return true;
            }
        }
        return false;
    }

    /** Why, and what to do: the end of both hints. */
    static final String SHARE_REASON = "network share (such as Azure App Service's /home), where the JVM may ignore "
            + "attach requests: start the application with -XX:+StartAttachListener.";
    static final String HINT = "Its working directory is on a " + SHARE_REASON;

    private static boolean linux() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("linux");
    }

    Outcome prepare(long pid) {
        try {
            if (!onShare(pid)) {
                return Outcome.NOT_NEEDED;
            }
            String status = Files.readString(proc.resolve(pid + "/status"));
            long nsPid = nsPid(status, pid);
            Path socket = proc.resolve(pid + "/root/tmp/.java_pid" + nsPid);
            if (Files.exists(socket)) {
                return Outcome.NOT_NEEDED; // started earlier: every later command lands here
            }
            if ((mask(status, "SigCgt") & SIGQUIT_BIT) == 0) {
                return Outcome.NO_SIGQUIT; // with -Xrs, SIGQUIT would end the process (G3)
            }
            // HotSpot looks in the working directory first: a trigger left there would be found and rejected.
            Files.deleteIfExists(proc.resolve(pid + "/cwd/.attach_pid" + nsPid));
            Path trigger = proc.resolve(pid + "/root/tmp/.attach_pid" + nsPid);
            boolean created = false;
            try {
                Files.createFile(trigger);
                created = true;
            } catch (java.nio.file.FileAlreadyExistsException leftOver) {
                // another logctl is attaching: it serves the same purpose, and that run removes it
            }
            try {
                if (!quit.send(pid)) {
                    return Outcome.NOT_STARTED;
                }
                long deadline = System.nanoTime() + waitMillis * 1_000_000L;
                while (!Files.exists(socket)) {
                    if (System.nanoTime() >= deadline) {
                        return Outcome.NOT_STARTED;
                    }
                    Thread.sleep(POLL_MILLIS);
                }
                return Outcome.STARTED;
            } finally {
                if (created) {
                    Files.deleteIfExists(trigger);
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return Outcome.NOT_STARTED;
        } catch (IOException | RuntimeException cannot) {
            return Outcome.NOT_STARTED; // the JDK's own attach then reports what it finds
        }
    }

    /** Whether the JVM's working directory is on one of {@link #SHARES}. */
    boolean onShare(long pid) {
        try {
            String cwd = Files.readSymbolicLink(proc.resolve(pid + "/cwd")).toString();
            String type = fileSystemOf(cwd, Files.readAllLines(proc.resolve(pid + "/mountinfo")));
            return type != null && SHARES.contains(type);
        } catch (IOException | RuntimeException unknown) {
            return false;
        }
    }

    /**
     * The type of the file system holding {@code path}: that of the longest mount point containing it, from
     * {@code mountinfo} lines ("36 35 98:0 /root /mnt/point rw - ext4 /dev/sda rw"). Null when none matches.
     */
    static String fileSystemOf(String path, List<String> mountinfo) {
        String best = null;
        String type = null;
        for (String line : mountinfo) {
            String[] fields = line.split(" ");
            int dash = java.util.Arrays.asList(fields).indexOf("-");
            if (fields.length < 5 || dash < 0 || dash + 1 >= fields.length) {
                continue;
            }
            String point = unescape(fields[4]);
            boolean contains = point.equals("/") || path.equals(point) || path.startsWith(point + "/");
            if (contains && (best == null || point.length() >= best.length())) {
                best = point;
                type = fields[dash + 1];
            }
        }
        return type;
    }

    /** mountinfo writes a space, tab, newline and backslash in a path as octal escapes. */
    private static String unescape(String field) {
        return field.replace("\\040", " ").replace("\\011", "\t").replace("\\012", "\n").replace("\\134", "\\");
    }

    /** The JVM's own pid inside its container: the last value of {@code NSpid}, else {@code pid}. */
    static long nsPid(String status, long pid) {
        for (String line : status.split("\n")) {
            if (line.startsWith("NSpid:")) {
                String[] values = line.substring("NSpid:".length()).trim().split("\\s+");
                return Long.parseLong(values[values.length - 1]);
            }
        }
        return pid;
    }

    /** A signal mask line of {@code /proc/<pid>/status}, as a number; 0 when missing. */
    static long mask(String status, String name) {
        for (String line : status.split("\n")) {
            if (line.startsWith(name + ":")) {
                return Long.parseUnsignedLong(line.substring(name.length() + 1).trim(), 16);
            }
        }
        return 0;
    }

    private static boolean kill(long pid) {
        try {
            Process process = new ProcessBuilder("kill", "-QUIT", Long.toString(pid))
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            return process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
