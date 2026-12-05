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
    private static final class FakeRunner implements ProcessRunner {
        final List<List<String>> calls = new ArrayList<>();
        final List<Map<String, String>> environments = new ArrayList<>();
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
        assertEquals(List.of(AppServicePlatform.AZ, "webapp", "list-instances", "--query", "[].name", "-o", "tsv",
                "-g", "orders-rg", "-n", "orders", "--slot", "staging"), runner.calls.get(0));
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
    void theNodesFailureComesBackWithItsCode() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(5, "", "couldn't attach\n", false));

        FanOutPlatform.Reply reply = platform(runner, 0).run(TARGET, "5c9d1ea0", request(), List.of("status"));

        assertEquals(5, reply.exitCode());
        assertEquals("couldn't attach\n", reply.stderr());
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
