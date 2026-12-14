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

import com.sun.tools.attach.VirtualMachine;
import com.sun.tools.attach.VirtualMachineDescriptor;

import java.io.PrintStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.regex.Pattern;

/**
 * "No PID argument when exactly one candidate JVM is running. Discover it."
 * (doc/logaperture-spec.md §14.5). A candidate is a JVM this OS user can
 * attach to whose system properties carry the {@code logaperture.version}
 * marker the agent sets once it has installed
 * (doc/specs/cli-transport.md "Discovery"). On Windows the JVMs of other accounts, such as a
 * service running as {@code LocalSystem}, are added to the candidates from {@link HostProcesses}
 * (doc/specs/service-account-access.md).
 */
final class Discovery {

    static final String MARKER_PROPERTY = "logaperture.version";

    /** Set by an agent that is holding back the control surface (doc/specs/wait-for-log-manager.md "logctl"). */
    static final String WAITING_PROPERTY = "logaperture.waiting";

    /** Whether the properties are those of a JVM that must not be connected to yet. */
    static boolean isWaiting(Properties target) {
        return target.getProperty(WAITING_PROPERTY) != null && target.getProperty(MARKER_PROPERTY) == null;
    }

    /** doc/specs/pick-jvm.md: the numbered question's rows are shortened to fit this width. */
    static final int QUESTION_WIDTH = 120;

    private static final DateTimeFormatter STARTED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    private Discovery() {
    }

    static long resolveTargetPid(Long explicitPid) {
        return resolveTargetPid(explicitPid, null);
    }

    /**
     * @param jvmQuestion asks which JVM when several are candidates (doc/specs/pick-jvm.md), or
     *                    {@code null} when nothing may be asked -- several is then exit 4, as before
     */
    static long resolveTargetPid(Long explicitPid, Prompter jvmQuestion) {
        return resolveTargetPid(explicitPid, jvmQuestion, HostProcesses.system(), SYSTEM_JVMS);
    }

    static long resolveTargetPid(Long explicitPid, Prompter jvmQuestion, HostProcesses host, Jvms jvms) {
        if (explicitPid != null) {
            if (!host.exists(explicitPid)) {
                throw new CliError(CliError.NO_JVM, "No process with PID " + explicitPid + ".");
            }
            return explicitPid;
        }

        Found found = find(host, jvms);
        if (found.candidates().isEmpty() && found.waiting().isEmpty() && !found.managed().isEmpty()) {
            // doc/specs/hub.md S6: the agent is there, but logctl may not change these JVMs -- exit 6, not "none".
            if (found.managed().size() == 1) {
                Map.Entry<Long, String> only = found.managed().entrySet().iterator().next();
                throw ManagedNodes.refusal(only.getKey(), only.getValue());
            }
            throw new CliError(CliError.REFUSED, ManagedNodes.severalRefused(found.managed()));
        }
        if (found.candidates().isEmpty()) {
            // With a JVM waiting, the advice to add the agent would be to do what has been done.
            String message = found.waiting().isEmpty()
                    ? "No LogAperture-enabled JVM found. Start the application with -javaagent:logaperture-agent.jar."
                    : "No LogAperture-enabled JVM is ready.";
            for (Map.Entry<Long, String> node : found.managed().entrySet()) {
                message += "\nPID " + node.getKey() + " is managed by LogAperture Hub (" + node.getValue()
                        + "): change its logging on the hub's host with logctl --fleet.";
            }
            for (long pid : found.waiting()) {
                message += "\nPID " + pid + " is waiting for the application to set up java.util.logging "
                        + "(--wait-for-log-manager): logctl can't connect to it until then.";
            }
            if (found.uninspectable() > 0) {
                message += "\n(" + found.uninspectable() + " running JVM(s) could not be inspected — if one of them "
                        + "is yours, name it with --pid <n>.)";
                if (found.onShare()) {
                    message += "\n(One of them runs from a " + SharedStorageAttach.SHARE_REASON + ")"; // #468, G5
                }
            }
            if (host.windows()) {
                message += "\n(If the JVM runs LogAperture as another account, such as a Windows service, but is not "
                        + "listed, find its PID and pass --pid <n>.)";
            }
            if (found.waiting().isEmpty() && found.managed().isEmpty() && found.uninspectable() == 0) {
                throw new NothingHere(message);
            }
            throw new CliError(CliError.NO_JVM, message);
        }
        return choose(found.candidates(), jvmQuestion);
    }

    /**
     * No LogAperture JVM of any kind was found: none ready, none waiting, none managed, and none that couldn't be
     * looked at. Only then may a command go to a hub on this host instead (doc/specs/hub.md #17).
     */
    static final class NothingHere extends CliError {
        private static final long serialVersionUID = 1L;

        NothingHere(String message) {
            super(CliError.NO_JVM, message);
        }
    }

    /**
     * The JVMs running our agent, those still waiting to publish, and how many JVMs could not be
     * inspected. The JDK's list comes first; on Windows the other accounts' JVMs from {@link
     * HostProcesses#otherAccountJvmPids} are added, each PID probed once. The CLI's own JVM is never a
     * candidate.
     */
    static Found find(HostProcesses host, Jvms jvms) {
        Map<Long, String> targets = new LinkedHashMap<>();
        for (Listed listed : jvms.listed()) {
            targets.putIfAbsent(listed.pid(), listed.displayName());
        }
        for (long pid : host.otherAccountJvmPids()) {
            targets.putIfAbsent(pid, null);
        }
        targets.remove(host.currentPid());

        List<Candidate> candidates = new ArrayList<>();
        List<Long> waiting = new ArrayList<>();
        Map<Long, String> managed = new LinkedHashMap<>();
        int uninspectable = 0;
        List<Long> failed = new ArrayList<>();
        for (Map.Entry<Long, String> target : targets.entrySet()) {
            Probe probe = jvms.probe(target.getKey(), target.getValue());
            if (probe.candidate() != null) {
                candidates.add(probe.candidate());
            } else if (probe.managedBy() != null) {
                managed.put(target.getKey(), probe.managedBy());
            } else if (probe.waiting()) {
                waiting.add(target.getKey());
            } else if (probe.failed()) {
                uninspectable++;
                failed.add(target.getKey());
            }
        }
        waiting.sort(null);
        return new Found(candidates, waiting, uninspectable, managed, jvms.anyOnShare(failed));
    }

    /**
     * What {@link #find} saw: the candidates, the PIDs of the JVMs not yet to be connected to, and the count of JVMs
     * it could not look into.
     */
    record Found(List<Candidate> candidates, List<Long> waiting, int uninspectable, Map<Long, String> managed,
            boolean onShare) {

        Found(List<Candidate> candidates, List<Long> waiting, int uninspectable, Map<Long, String> managed) {
            this(candidates, waiting, uninspectable, managed, false);
        }

        Found(List<Candidate> candidates, List<Long> waiting, int uninspectable) {
            this(candidates, waiting, uninspectable, Map.of());
        }
    }

    /** A JVM the JDK's list names. */
    record Listed(long pid, String displayName) {
    }

    /** The JDK end of discovery: its list of JVMs, and attaching to one to read the marker property. */
    interface Jvms {
        List<Listed> listed();

        /** @param displayName the list's name for the JVM, or {@code null} to ask the JVM itself */
        Probe probe(long pid, String displayName);

        /** Whether any of these JVMs runs from a network share (#468, G5). */
        default boolean anyOnShare(List<Long> pids) {
            return SharedStorageAttach.anyOnShare(pids);
        }
    }

    /** An attach that has not answered by now is given up on, so one wedged JVM cannot stall discovery. */
    static final long PROBE_TIMEOUT_SECONDS = 10;

    /** {@code java -jar <path>/logaperture-cli.jar …}, as the JDK's list names it; the path may have spaces. */
    private static final Pattern LOGCTL = Pattern.compile("((?!\\.jar ).)*\\blogaperture-cli[\\w.-]*\\.jar( .*)?",
            Pattern.DOTALL);

    /**
     * Whether a listed JVM is another {@code logctl}. It is never what a command looks for, and attaching to one that
     * is still starting can make it print a thread dump into its own output (issue #492).
     */
    static boolean isLogctl(String displayName) {
        return displayName != null && LOGCTL.matcher(displayName).matches();
    }

    static final Jvms SYSTEM_JVMS = new Jvms() {
        @Override
        public List<Listed> listed() {
            List<Listed> listed = new ArrayList<>();
            for (VirtualMachineDescriptor descriptor : VirtualMachine.list()) {
                if (isLogctl(descriptor.displayName())) {
                    continue;
                }
                try {
                    listed.add(new Listed(Long.parseLong(descriptor.id()), descriptor.displayName()));
                } catch (NumberFormatException notAPid) {
                    // not a local process
                }
            }
            return listed;
        }

        @Override
        public Probe probe(long pid, String displayName) {
            return probeWithin(PROBE_TIMEOUT_SECONDS, () -> Discovery.probe(pid, displayName));
        }
    };

    /**
     * One of one or more candidates, in PID order: the only one, the one the operator picks when
     * {@code jvmQuestion} may ask, or else exit 4 with the table (doc/specs/pick-jvm.md J1-J6).
     */
    static long choose(List<Candidate> candidates, Prompter jvmQuestion) {
        if (candidates.size() == 1) {
            return candidates.get(0).pid();
        }
        List<Candidate> sorted = new ArrayList<>(candidates);
        sorted.sort(java.util.Comparator.comparingLong(Candidate::pid));
        if (jvmQuestion == null) {
            throw new CliError(CliError.AMBIGUOUS, ambiguityMessage(sorted));
        }
        PrintStream out = jvmQuestion.out();
        out.println(sorted.size() + " LogAperture JVMs are running:");
        out.println(numberedTable(sorted).indent(2).stripTrailing());
        while (true) {
            String answer;
            try {
                answer = jvmQuestion.ask("", "Which? (a number from the list, or a PID; Enter to cancel)");
            } catch (Prompter.Cancelled endOfInput) {
                answer = "";
            }
            if (answer.isEmpty()) {
                throw new CliError(CliError.AMBIGUOUS, "No JVM chosen.");
            }
            Candidate chosen = pick(sorted, answer);
            if (chosen == null) {
                out.println("'" + answer + "' isn't in the list -- answer 1 to " + sorted.size()
                        + ", or one of the PIDs shown.");
                continue;
            }
            out.println("Using PID " + chosen.pid() + " — pass --pid " + chosen.pid() + " to skip this question.");
            out.println();
            return chosen.pid();
        }
    }

    /** J4: a list number, or one of the listed PIDs; {@code null} for anything else. */
    private static Candidate pick(List<Candidate> sorted, String answer) {
        long n;
        try {
            n = Long.parseLong(answer.trim());
        } catch (NumberFormatException notANumber) {
            return null;
        }
        if (n >= 1 && n <= sorted.size()) {
            return sorted.get((int) n - 1);
        }
        for (Candidate candidate : sorted) {
            if (candidate.pid() == n) {
                return candidate;
            }
        }
        return null;
    }

    private static Probe probe(long pid, String displayName) {
        VirtualMachine vm = null;
        try {
            SharedStorageAttach.beforeAttach(pid);
            vm = VirtualMachine.attach(Long.toString(pid));
            Properties properties = vm.getSystemProperties();
            String version = properties.getProperty(MARKER_PROPERTY);
            String managedBy = ManagedNodes.managedBy(properties);
            if (managedBy != null) {
                return Probe.managed(managedBy);
            }
            if (version == null) {
                return isWaiting(properties) ? Probe.WAITING : Probe.NOT_APPLICABLE;
            }
            Instant startedAt = ProcessHandle.of(pid).flatMap(process -> process.info().startInstant()).orElse(null);
            String name = displayName != null ? displayName : properties.getProperty("sun.java.command", "?");
            return Probe.of(new Candidate(pid, name, version, startedAt, properties.getProperty("user.dir")));
        } catch (Exception cannotInspect) {
            // A JVM we can't attach to (a race, a different user, this same VM) can't be a candidate.
            // Still count it: if discovery then finds nothing, the message should own up to the JVMs
            // it couldn't see rather than flatly claim none is enabled (doc/specs/cli-transport.md
            // "Discovery" — "skipped silently" for the resolve step, but the zero-candidate report
            // is more honest with the count).
            return Probe.FAILED;
        } finally {
            Quietly.detach(vm);
        }
    }

    /**
     * Runs one probe on a daemon thread and gives up after {@code seconds}; the abandoned thread
     * ends with the process. A probe that times out counts as one that could not be inspected.
     */
    static Probe probeWithin(long seconds, java.util.concurrent.Callable<Probe> probe) {
        java.util.concurrent.FutureTask<Probe> task = new java.util.concurrent.FutureTask<>(probe);
        Thread thread = new Thread(task, "logctl-probe");
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(seconds, java.util.concurrent.TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Probe.FAILED;
        } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
            task.cancel(true);
            return Probe.FAILED;
        }
    }

    private static String ambiguityMessage(List<Candidate> candidates) {
        List<List<String>> rows = new ArrayList<>();
        for (Candidate candidate : candidates) {
            rows.add(List.of(Long.toString(candidate.pid()), candidate.version(), started(candidate),
                    directory(candidate), candidate.displayName()));
        }
        return Format.table(List.of("PID", "VERSION", "STARTED", "DIRECTORY", "COMMAND"), rows)
                + "\nSeveral candidates — pass --pid <n>.";
    }

    /** The question's table: numbered, and COMMAND shortened so an indented row fits {@link #QUESTION_WIDTH}. */
    private static String numberedTable(List<Candidate> sorted) {
        List<String> headers = List.of("#", "PID", "VERSION", "STARTED", "DIRECTORY", "COMMAND");
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i++) {
            Candidate candidate = sorted.get(i);
            rows.add(new ArrayList<>(List.of(Integer.toString(i + 1), Long.toString(candidate.pid()),
                    candidate.version(), started(candidate), directory(candidate), candidate.displayName())));
        }
        int before = 0;
        for (int c = 0; c < headers.size() - 1; c++) {
            int width = headers.get(c).length();
            for (List<String> row : rows) {
                width = Math.max(width, row.get(c).length());
            }
            before += width + 2;
        }
        int commandWidth = Math.max("COMMAND".length(), QUESTION_WIDTH - 2 - before);
        for (List<String> row : rows) {
            String command = row.get(headers.size() - 1);
            if (command.length() > commandWidth) {
                row.set(headers.size() - 1, command.substring(0, commandWidth - 1) + "…");
            }
        }
        return Format.table(headers, rows);
    }

    static String started(Candidate candidate) {
        return candidate.startedAt() == null ? "?" : STARTED.format(candidate.startedAt());
    }

    /** {@code user.dir}, with this user's home shortened to {@code ~}; {@code ?} if the JVM didn't say. */
    static String directory(Candidate candidate) {
        String dir = candidate.directory();
        if (dir == null) {
            return "?";
        }
        String home = System.getProperty("user.home");
        if (home != null && !home.isEmpty() && (dir.equals(home) || dir.startsWith(home + "/"))) {
            return "~" + dir.substring(home.length());
        }
        return dir;
    }

    /**
     * @param startedAt the process start time, {@code null} if the OS didn't say
     * @param directory the JVM's {@code user.dir}, {@code null} if unset
     */
    record Candidate(long pid, String displayName, String version, Instant startedAt, String directory) {
    }

    /** One descriptor's outcome: our agent (a {@link Candidate}), not ours, or un-attachable. */
    record Probe(Candidate candidate, boolean failed, boolean waiting, String managedBy) {
        static final Probe NOT_APPLICABLE = new Probe(null, false, false);
        static final Probe FAILED = new Probe(null, true, false);
        static final Probe WAITING = new Probe(null, false, true);

        Probe(Candidate candidate, boolean failed, boolean waiting) {
            this(candidate, failed, waiting, null);
        }

        static Probe of(Candidate candidate) {
            return new Probe(candidate, false, false);
        }

        /** A managed node (doc/specs/hub.md S6): never a candidate, named when nothing else is found. */
        static Probe managed(String managedBy) {
            return new Probe(null, false, false, managedBy);
        }
    }
}
