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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/exec-fan-out.md "Running the command on each instance", App Service (E4, E5). */
class AppServicePlatformTest {

    private static final FanOutTarget TARGET = FanOutTarget.parse("appservice:orders-rg/orders/staging");

    /** Stand-in for {@code az} and {@code ssh}: answers {@code run} from a function, and a tunnel that opens or dies. */
    private static class FakeRunner implements ProcessRunner {
        final List<List<String>> calls = new ArrayList<>();
        final List<Map<String, String>> environments = new ArrayList<>();
        /** What each run got on standard input, or null. */
        final List<String> inputs = new ArrayList<>();
        final Function<List<String>, Result> answer;
        final AtomicBoolean tunnelAlive = new AtomicBoolean(true);
        final AtomicInteger tunnelsStopped = new AtomicInteger();
        String tunnelOutput = "";

        FakeRunner(Function<List<String>, Result> answer) {
            this.answer = answer;
        }

        @Override
        public synchronized Result run(List<String> command, Map<String, String> environment, Duration timeout) {
            calls.add(command);
            environments.add(environment);
            return answer.apply(command);
        }

        @Override
        public Result run(List<String> command, Map<String, String> environment, Duration timeout, String input) {
            synchronized (this) {
                inputs.add(input);
            }
            return run(command, environment, timeout); // a test's own override of the above still applies
        }

        @Override
        public synchronized Background start(List<String> command) {
            calls.add(command);
            return new Background() {
                @Override
                public boolean isAlive() {
                    return tunnelAlive.get();
                }

                @Override
                public String output() {
                    return tunnelOutput;
                }

                @Override
                public void stop() {
                    tunnelsStopped.incrementAndGet();
                }
            };
        }

        @Override
        public void stopAll() {
        }
    }

    /** Port 40123 is free, and opens once it has been looked at {@code opensAfter} times. */
    private static AppServicePlatform.Ports ports(int opensAfter) {
        AtomicInteger looks = new AtomicInteger();
        return new AppServicePlatform.Ports() {
            @Override
            public int free() {
                return 40123;
            }

            @Override
            public boolean open(int port) {
                return looks.incrementAndGet() > opensAfter;
            }
        };
    }

    private static AppServicePlatform platform(FakeRunner runner, int opensAfter) {
        return new AppServicePlatform(runner, ports(opensAfter), Duration.ofMillis(1));
    }

    private static FanOutRequest request(String... extra) {
        List<String> args = new ArrayList<>(List.of("--target", "appservice:orders-rg/orders/staging"));
        args.addAll(List.of(extra));
        args.add("status");
        return FanOutRequest.parse(args.toArray(String[]::new));
    }

    private static ProcessRunner.Result ok(String stdout) {
        return new ProcessRunner.Result(0, stdout, "", false);
    }

    @Test
    void listsTheAppsInstances() {
        FakeRunner runner = new FakeRunner(command -> ok("5c9d1ea0\n8b21f03c\n"));

        FanOutPlatform.Listing listing = platform(runner, 0).list(TARGET);

        assertEquals(List.of("5c9d1ea0", "8b21f03c"), listing.instances());
        assertEquals(List.of("ssh", "-V"), runner.calls.get(0));
        assertEquals(List.of(AppServicePlatform.AZ, "webapp", "list-instances", "--query", "[].name", "-o", "tsv",
                "-g", "orders-rg", "-n", "orders", "--slot", "staging"), runner.calls.get(1));
    }

    @Test
    void notSignedInIsExit8WithAzsMessage() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(1, "",
                "ERROR: Please run 'az login' to setup account.\n", false));

        CliError e = assertThrows(CliError.class, () -> platform(runner, 0).list(TARGET));
        assertEquals(CliError.NO_TARGET, e.exitCode());
        assertTrue(e.getMessage().contains("az login"), e.getMessage());
    }

    @Test
    void opensATunnelThenRunsLogctlOverSshAndClosesTheTunnel() {
        FakeRunner runner = new FakeRunner(command -> ok("Overrides: none\n"));

        FanOutPlatform.Reply reply = platform(runner, 3).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertEquals(0, reply.exitCode());
        assertEquals("Overrides: none\n", reply.stdout());
        assertEquals(List.of(AppServicePlatform.AZ, "webapp", "create-remote-connection", "--instance", "5c9d1ea0",
                "--port", "40123", "-g", "orders-rg", "-n", "orders", "--slot", "staging"), runner.calls.get(0));
        List<String> ssh = runner.calls.get(1);
        assertEquals("ssh", ssh.get(0));
        assertTrue(ssh.containsAll(List.of("-p", "40123", "root@127.0.0.1")), ssh.toString());
        assertFalse(String.join(" ", ssh).contains(AppServicePlatform.SSH_PASSWORD), "never on the command line");
        // issue #513: App Service's sshd only offers hmac-sha1, which a newer client leaves out by default
        assertTrue(ssh.contains("MACs=+hmac-sha1,hmac-sha1-96"), ssh.toString());
        // issue #447: the remote command goes on standard input, so no client quoting touches it
        assertEquals(AppServicePlatform.REMOTE_SHELL, ssh.get(ssh.size() - 1));
        assertEquals(AppServicePlatform.remoteCommand(request(), List.of("status")) + "\n", runner.inputs.get(0));
        assertEquals("force", runner.environments.get(0).get("SSH_ASKPASS_REQUIRE"));
        assertTrue(Files.isRegularFile(Path.of(runner.environments.get(0).get("SSH_ASKPASS"))));
        assertEquals(1, runner.tunnelsStopped.get());
    }

    @Test
    void aTunnelThatDiesFailsWithItsLastWords() {
        FakeRunner runner = new FakeRunner(command -> ok(""));
        runner.tunnelAlive.set(false);
        runner.tunnelOutput = "Opening tunnel\nERROR: Basic authentication is disabled for the SCM site.\n";

        FanOutPlatform.Reply reply = platform(runner, Integer.MAX_VALUE).run(TARGET, "5c9d1ea0", request(),
                List.of("status"));

        assertNull(reply.exitCode());
        assertEquals("the tunnel to the instance didn't open: ERROR: Basic authentication is disabled for the SCM site.",
                reply.error());
        assertEquals(1, runner.tunnelsStopped.get());
    }

    @Test
    void aTunnelThatNeverOpensRunsOutOfTime() {
        FakeRunner runner = new FakeRunner(command -> ok(""));

        FanOutPlatform.Reply reply = platform(runner, Integer.MAX_VALUE).run(TARGET, "5c9d1ea0",
                request("--instance-timeout", "1s"), List.of("status"));

        assertEquals("the tunnel to the instance didn't open within 1s.", reply.error());
    }

    @Test
    void noLogctlOnTheInstanceNamesThePathsTried() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(127, "",
                AppServicePlatform.NOT_FOUND_MARKER + "\n", false));

        FanOutPlatform.Reply reply = platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertNull(reply.exitCode());
        assertTrue(reply.error().contains("/home/logaperture/bin/logctl, /mnt/logaperture/bin/logctl"), reply.error());
    }

    @Test
    void sshsOwnFailureIsNotTheNodesExitCode() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(255, "",
                "root@127.0.0.1: Permission denied (password).\n", false));

        FanOutPlatform.Reply reply = platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertNull(reply.exitCode());
        assertEquals("ssh failed: root@127.0.0.1: Permission denied (password).", reply.error());
    }

    @Test
    void aSilentSshFailureSaysSoInsteadOfNoMessage() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(255, "", "", false));

        FanOutPlatform.Reply reply = platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertNull(reply.exitCode());
        assertEquals("ssh failed: exit 255 with no message; run ssh -v through the tunnel to see why.", reply.error());
    }

    @Test
    void theNodesFailureComesBackWithItsCode() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(5, "", "couldn't attach\n", false));

        FanOutPlatform.Reply reply = platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertEquals(5, reply.exitCode());
        assertEquals("couldn't attach\n", reply.stderr());
    }

    @Test
    void anOpenSshOlderThan84IsRefusedBeforeAnythingRuns() {
        FakeRunner runner = new FakeRunner(command -> command.equals(List.of("ssh", "-V"))
                ? new ProcessRunner.Result(0, "", "OpenSSH_8.0p1, OpenSSL 1.1.1k  FIPS 25 Mar 2021\n", false)
                : ok("5c9d1ea0\n"));

        CliError e = assertThrows(CliError.class, () -> platform(runner, 0).list(TARGET));
        assertEquals(CliError.NO_TARGET, e.exitCode());
        assertTrue(e.getMessage().contains("OpenSSH 8.4 or later, and this ssh is 8.0"), e.getMessage());
        assertEquals(1, runner.calls.size(), "az was never asked");
    }

    @Test
    void newerOpenSshPasses() {
        FakeRunner runner = new FakeRunner(command -> command.equals(List.of("ssh", "-V"))
                ? new ProcessRunner.Result(0, "", "OpenSSH_for_Windows_9.5p1, LibreSSL 3.8.2\n", false)
                : ok("5c9d1ea0\n"));

        assertEquals(List.of("5c9d1ea0"), platform(runner, 0).list(TARGET).instances());
    }

    @Test
    void aPortThatOpensWithoutOurTunnelIsNotUsed() {
        // the port answers at once, but this instance's az has already exited: someone else holds the port
        FakeRunner runner = new FakeRunner(command -> ok("wrong instance\n"));
        runner.tunnelAlive.set(false);
        runner.tunnelOutput = "ERROR: [Errno 98] Address already in use\n";

        FanOutPlatform.Reply reply = platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertNull(reply.exitCode());
        assertTrue(reply.error().contains("Address already in use"), reply.error());
        assertEquals(1, runner.calls.size(), "ssh never ran through someone else's port");
    }

    @Test
    void parallelInstancesNeverShareAPort() throws Exception {
        AtomicInteger next = new AtomicInteger();
        int[] offered = {40123, 40123, 40123, 40124};
        AppServicePlatform.Ports samePortTwice = new AppServicePlatform.Ports() {
            @Override
            public int free() {
                return offered[Math.min(next.getAndIncrement(), offered.length - 1)];
            }

            @Override
            public boolean open(int port) {
                return true;
            }
        };
        Function<List<String>, ProcessRunner.Result> slowSsh = command -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ok("");
        };
        FakeRunner runner = new FakeRunner(slowSsh) {
            @Override
            public Result run(List<String> command, Map<String, String> environment, Duration timeout) {
                return answer.apply(command); // unsynchronized, so the two instances overlap
            }
        };
        AppServicePlatform platform = new AppServicePlatform(runner, samePortTwice, Duration.ofMillis(1));
        Thread other = new Thread(() -> platform.run(TARGET, "a", request(), List.of("status")));
        other.start();
        Thread.sleep(50);
        platform.run(TARGET, "b", request(), List.of("status"));
        other.join();

        List<String> tunnelPorts = runner.calls.stream().filter(c -> c.contains("create-remote-connection"))
                .map(c -> c.get(c.indexOf("--port") + 1)).toList();
        assertEquals(List.of("40123", "40124"), tunnelPorts);
    }

    @Test
    void nothingStartsOnceStopping() {
        FakeRunner runner = new FakeRunner(command -> ok("")) {
            @Override
            public synchronized Background start(List<String> command) {
                throw new Stopped();
            }
        };

        assertEquals("stopped.", platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status")).error());
    }

    @Test
    void operatorIsTheAzAccount() {
        FakeRunner runner = new FakeRunner(command -> ok("ops@example.com\n"));
        assertEquals("ops@example.com", platform(runner, 0).operator());
    }

    @Test
    void quoting() {
        assertEquals("'plain'", AppServicePlatform.quote("plain"));
        assertEquals("'it'\\''s $HOME'", AppServicePlatform.quote("it's $HOME"));
    }

    /** The remote command, run by a real shell: the first logctl found gets every argument unchanged. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theRemoteCommandPassesArgumentsThroughAShellUnchanged(@TempDir Path dir) throws IOException {
        Path logctl = dir.resolve("logctl");
        Files.writeString(logctl, "#!/bin/sh\nfor a in \"$@\"; do printf '[%s]\\n' \"$a\"; done\nexit 3\n");
        logctl.toFile().setExecutable(true);
        FanOutRequest request = request("--remote-logctl", logctl.toString());
        String command = AppServicePlatform.remoteCommand(request,
                List.of("set", "logger", "org.acme", "--reason", "it's \"slow\" $HOME `id` ; rm -rf x", ""));

        ProcessRunner.Result result = new ProcessRunner.Real().run(List.of("sh", "-c", command), Map.of(),
                Duration.ofSeconds(30));

        assertEquals(3, result.exitCode());
        assertEquals("[set]\n[logger]\n[org.acme]\n[--reason]\n[it's \"slow\" $HOME `id` ; rm -rf x]\n[]\n",
                result.stdout());
    }

    /** Issue #447: the same, read by sh -s from standard input as ssh hands it over, through the real runner. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theRemoteCommandOnStandardInputPassesArgumentsUnchanged(@TempDir Path dir) throws IOException {
        Path logctl = dir.resolve("logctl");
        Files.writeString(logctl, "#!/bin/sh\nfor a in \"$@\"; do printf '[%s]\\n' \"$a\"; done\nexit 3\n");
        logctl.toFile().setExecutable(true);
        FanOutRequest request = request("--remote-logctl", logctl.toString());
        String command = AppServicePlatform.remoteCommand(request,
                List.of("set", "logger", "org.acme", "--reason", "ticket \"4412\" it's $HOME `id` ; rm -rf x", ""));

        ProcessRunner.Result result = new ProcessRunner.Real().run(List.of("sh", "-s"), Map.of(),
                Duration.ofSeconds(30), command + "\n");

        assertEquals(3, result.exitCode(), result.stderr());
        assertEquals("[set]\n[logger]\n[org.acme]\n[--reason]\n[ticket \"4412\" it's $HOME `id` ; rm -rf x]\n[]\n",
                result.stdout());
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theRemoteCommandSaysWhenNoLogctlIsFound(@TempDir Path dir) {
        FanOutRequest request = request("--remote-logctl", dir.resolve("missing").toString());
        String command = AppServicePlatform.remoteCommand(request, List.of("status"));

        ProcessRunner.Result result = new ProcessRunner.Real().run(List.of("sh", "-c", command), Map.of(),
                Duration.ofSeconds(30));

        assertEquals(127, result.exitCode());
        assertTrue(result.stderr().contains(AppServicePlatform.NOT_FOUND_MARKER));
    }
}
