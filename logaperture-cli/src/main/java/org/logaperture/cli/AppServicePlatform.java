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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fan-out to the instances of an Azure App Service app on Linux (doc/specs/exec-fan-out.md, E4): a tunnel per
 * instance with {@code az webapp create-remote-connection}, then the system {@code ssh} through it as {@code root},
 * with App Service's fixed SSH password given through {@code SSH_ASKPASS}, never on a command line.
 */
final class AppServicePlatform implements FanOutPlatform {

    /** Where the node-side {@code logctl} is looked for, in order, unless {@code --remote-logctl} names it (E5). */
    static final List<String> USUAL_PATHS = List.of("/home/logaperture/bin/logctl", "/mnt/logaperture/bin/logctl");

    /** What the remote shell prints when no node-side {@code logctl} is found; never printed by {@code logctl}. */
    static final String NOT_FOUND_MARKER = "logaperture-fan-out: no logctl";

    /** The password App Service's SSH server takes, documented by Microsoft for its images and custom containers. */
    static final String SSH_PASSWORD = "Docker!";

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT)
            .startsWith("windows");

    /** {@code az} is a batch file on Windows, which a process can't be started from by its bare name. */
    static final String AZ = WINDOWS ? "az.cmd" : "az";

    /** Opens a TCP connection to a local port, to tell when a tunnel is ready. Tests replace it. */
    interface Ports {

        /** A local port nothing listens on. */
        int free();

        /** Whether something accepts connections on the local port. */
        boolean open(int port);

        Ports REAL = new Ports() {
            @Override
            public int free() {
                try (ServerSocket socket = new ServerSocket(0)) {
                    return socket.getLocalPort();
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public boolean open(int port) {
                try (Socket socket = new Socket()) {
                    socket.connect(new InetSocketAddress("127.0.0.1", port), 500);
                    return true;
                } catch (IOException e) {
                    return false;
                }
            }
        };
    }

    private static final Pattern OPENSSH_VERSION = Pattern.compile("OpenSSH_(?:for_Windows_)?(\\d+)\\.(\\d+)");

    private final ProcessRunner runner;
    private final Ports ports;
    private final Duration pollEvery;
    /** The local ports handed to this run's tunnels and not yet given back, so no two instances share one. */
    private final Set<Integer> portsInUse = new HashSet<>();
    private Path askpass;

    AppServicePlatform(ProcessRunner runner) {
        this(runner, Ports.REAL, Duration.ofMillis(250));
    }

    AppServicePlatform(ProcessRunner runner, Ports ports, Duration pollEvery) {
        this.runner = runner;
        this.ports = ports;
        this.pollEvery = pollEvery;
    }

    @Override
    public Listing list(FanOutTarget target) {
        checkSsh();
        List<String> command = az(target, "webapp", "list-instances", "--query", "[].name", "-o", "tsv");
        ProcessRunner.Result result;
        try {
            result = runner.run(command, Map.of(), KubernetesPlatform.LIST_TIMEOUT);
        } catch (ProcessRunner.NotFound e) {
            throw new CliError(CliError.NO_TARGET, "logctl: az isn't installed or isn't on the PATH. Nothing ran.");
        }
        if (result.exitCode() == null && !result.timedOut()) {
            throw new CliError(CliError.NO_TARGET, "logctl: stopped. Nothing ran.");
        }
        if (result.timedOut()) {
            throw new CliError(CliError.NO_TARGET, "logctl: az didn't answer within "
                    + KubernetesPlatform.LIST_TIMEOUT.toSeconds() + "s. Nothing ran.");
        }
        if (result.exitCode() != 0) {
            throw new CliError(CliError.NO_TARGET, "logctl: couldn't list the app's instances. Nothing ran.\n"
                    + result.stderr().strip());
        }
        List<String> instances = new ArrayList<>();
        for (String line : result.stdout().split("\\R")) {
            if (!line.isBlank()) {
                instances.add(line.strip());
            }
        }
        return new Listing(instances, List.of());
    }

    @Override
    public Reply run(FanOutTarget target, String instance, FanOutRequest request, List<String> args) {
        long deadline = System.nanoTime() + request.timeout().toNanos();
        int port = reservePort();
        try {
            return runThroughTunnel(target, instance, request, args, port, deadline);
        } finally {
            releasePort(port);
        }
    }

    private Reply runThroughTunnel(FanOutTarget target, String instance, FanOutRequest request, List<String> args,
            int port, long deadline) {
        List<String> tunnelCommand = az(target, "webapp", "create-remote-connection", "--instance", instance,
                "--port", String.valueOf(port));
        ProcessRunner.Background tunnel;
        try {
            tunnel = runner.start(tunnelCommand);
        } catch (ProcessRunner.NotFound e) {
            return Reply.failed("az isn't installed or isn't on the PATH.");
        } catch (ProcessRunner.Stopped e) {
            return Reply.failed("stopped.");
        }
        try {
            while (!ports.open(port) || !ownTunnel(tunnel)) {
                if (!tunnel.isAlive()) {
                    return Reply.failed("the tunnel to the instance didn't open: " + lastLine(tunnel.output()));
                }
                if (System.nanoTime() >= deadline) {
                    return Reply.failed("the tunnel to the instance didn't open within " + request.timeoutText() + ".");
                }
                if (!pause()) {
                    return Reply.failed("stopped.");
                }
            }
            Duration left = Duration.ofNanos(Math.max(deadline - System.nanoTime(), 1_000_000L));
            ProcessRunner.Result result;
            try {
                // The remote command goes on ssh's standard input, read by the instance's shell (sh -s): on a command
                // line, a Windows client would mangle its quotes on the way to ssh.exe (issue #447).
                result = runner.run(ssh(port, REMOTE_SHELL), askpassEnvironment(), left,
                        remoteCommand(request, args) + "\n");
            } catch (ProcessRunner.NotFound e) {
                return Reply.failed("ssh isn't installed or isn't on the PATH.");
            }
            if (result.timedOut()) {
                return Reply.failed(KubernetesPlatform.noReply(request));
            }
            if (result.exitCode() == null) {
                return Reply.failed("stopped.");
            }
            if (result.stderr().contains(NOT_FOUND_MARKER)) {
                List<String> tried = request.remoteLogctl() != null ? List.of(request.remoteLogctl()) : USUAL_PATHS;
                return Reply.failed("no logctl on the instance (tried: " + String.join(", ", tried)
                        + "). Unpack the release into /home/logaperture, or name it with --remote-logctl.");
            }
            if (result.exitCode() == 255) {
                // ssh's own failure: the login or the connection, not the node-side logctl
                // LogLevel=ERROR hides negotiation failures, so ssh can exit 255 without a word (issue #513)
                String why = result.stderr().isBlank()
                        ? "exit 255 with no message; run ssh -v through the tunnel to see why."
                        : lastLine(result.stderr());
                return Reply.failed("ssh failed: " + why);
            }
            return new Reply(result.exitCode(), result.stdout(), result.stderr(), null);
        } finally {
            tunnel.stop();
        }
    }

    /**
     * Whether the port is open because of this instance's own tunnel: its {@code az} is still running a moment
     * after the port opened. An {@code az} that couldn't bind the port (another program took it after {@link
     * Ports#free}) exits at once, and the port then belongs to someone else.
     */
    private boolean ownTunnel(ProcessRunner.Background tunnel) {
        return tunnel.isAlive() && pause() && tunnel.isAlive();
    }

    private int reservePort() {
        for (int attempt = 0; ; attempt++) {
            int port = ports.free();
            synchronized (portsInUse) {
                if (portsInUse.add(port)) {
                    return port;
                }
            }
            if (attempt > 100) {
                throw new IllegalStateException("no free local port for a tunnel");
            }
        }
    }

    private void releasePort(int port) {
        synchronized (portsInUse) {
            portsInUse.remove(port);
        }
    }

    /**
     * Refuses an OpenSSH older than 8.4, which reads the password from the terminal rather than from {@code
     * SSH_ASKPASS} when there is one, so every instance would wait for a password nobody types. Another {@code
     * ssh}, or a version it can't read, is let through.
     */
    private void checkSsh() {
        ProcessRunner.Result result;
        try {
            result = runner.run(List.of("ssh", "-V"), Map.of(), KubernetesPlatform.LIST_TIMEOUT);
        } catch (ProcessRunner.NotFound e) {
            throw new CliError(CliError.NO_TARGET, "logctl: ssh isn't installed or isn't on the PATH. Nothing ran.");
        }
        Matcher version = OPENSSH_VERSION.matcher(result.stderr() + result.stdout());
        if (version.find()) {
            int major = Integer.parseInt(version.group(1));
            int minor = Integer.parseInt(version.group(2));
            if (major < 8 || (major == 8 && minor < 4)) {
                throw new CliError(CliError.NO_TARGET, "logctl: --target appservice: needs OpenSSH 8.4 or later, "
                        + "and this ssh is " + major + "." + minor + ". Nothing ran.");
            }
        }
    }

    @Override
    public String operator() {
        try {
            ProcessRunner.Result result = runner.run(List.of(AZ, "account", "show", "--query", "user.name", "-o", "tsv"),
                    Map.of(), KubernetesPlatform.LIST_TIMEOUT);
            if (result.exitCode() != null && result.exitCode() == 0 && !result.stdout().isBlank()) {
                return result.stdout().strip();
            }
        } catch (ProcessRunner.NotFound e) {
            // listing would already have failed
        }
        return null;
    }

    /**
     * The command the instance's shell runs: the first node-side {@code logctl} found, with every argument in
     * single quotes, or {@link #NOT_FOUND_MARKER} on standard error and exit 127.
     */
    static String remoteCommand(FanOutRequest request, List<String> args) {
        List<String> paths = request.remoteLogctl() != null ? List.of(request.remoteLogctl()) : USUAL_PATHS;
        StringBuilder quotedArgs = new StringBuilder();
        for (String arg : args) {
            quotedArgs.append(' ').append(quote(arg));
        }
        StringBuilder command = new StringBuilder("for p in");
        for (String path : paths) {
            command.append(' ').append(quote(path));
        }
        command.append("; do if [ -x \"$p\" ]; then exec \"$p\"").append(quotedArgs)
                .append("; fi; done; echo '").append(NOT_FOUND_MARKER).append("' >&2; exit 127");
        return command.toString();
    }

    /** POSIX shell single quotes: everything literal, a {@code '} closed, escaped and reopened. */
    static String quote(String arg) {
        return "'" + arg.replace("'", "'\\''") + "'";
    }

    /** What {@code ssh} asks the instance to run: a shell reading the command from standard input. */
    static final String REMOTE_SHELL = "sh -s";

    private static List<String> ssh(int port, String remoteCommand) {
        return List.of("ssh", "-p", String.valueOf(port),
                "-o", "StrictHostKeyChecking=no",
                "-o", "UserKnownHostsFile=" + (WINDOWS ? "NUL" : "/dev/null"),
                "-o", "LogLevel=ERROR",
                // App Service's sshd offers only hmac-sha1 MACs, which newer OpenSSH clients (Windows') don't offer
                // by default (issue #513)
                "-o", "MACs=+hmac-sha1,hmac-sha1-96",
                "-o", "PreferredAuthentications=password,keyboard-interactive",
                "-o", "PubkeyAuthentication=no",
                "-o", "NumberOfPasswordPrompts=1",
                "root@127.0.0.1", remoteCommand);
    }

    /** {@code ssh} reads the password from a small program it runs, so the password is never on a command line. */
    private synchronized Map<String, String> askpassEnvironment() {
        if (askpass == null) {
            try {
                Path dir = Files.createTempDirectory("logctl-askpass");
                dir.toFile().deleteOnExit();
                Path file = dir.resolve(WINDOWS ? "askpass.cmd" : "askpass.sh");
                String script = WINDOWS ? "@echo " + SSH_PASSWORD + "\r\n"
                        : "#!/bin/sh\necho '" + SSH_PASSWORD + "'\n";
                Files.writeString(file, script, StandardCharsets.UTF_8);
                file.toFile().setExecutable(true, true);
                file.toFile().deleteOnExit();
                askpass = file;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }
        // SSH_ASKPASS_REQUIRE=force (OpenSSH 8.4+) uses it even with a terminal; DISPLAY for older versions
        return Map.of("SSH_ASKPASS", askpass.toString(), "SSH_ASKPASS_REQUIRE", "force", "DISPLAY", ":0");
    }

    private static List<String> az(FanOutTarget target, String... args) {
        List<String> command = new ArrayList<>();
        command.add(AZ);
        command.addAll(List.of(args));
        command.add("-g");
        command.add(target.group());
        command.add("-n");
        command.add(target.name());
        if (target.slot() != null) {
            command.add("--slot");
            command.add(target.slot());
        }
        return command;
    }

    /** Waits before looking at the tunnel again; {@code false} when interrupted. */
    private boolean pause() {
        try {
            Thread.sleep(pollEvery.toMillis());
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static String lastLine(String text) {
        String stripped = text.strip();
        int newline = stripped.lastIndexOf('\n');
        return stripped.isEmpty() ? "no message." : newline < 0 ? stripped : stripped.substring(newline + 1);
    }
}
