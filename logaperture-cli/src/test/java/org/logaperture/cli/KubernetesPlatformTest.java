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

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/exec-fan-out.md "Listing the instances" and "Running the command on each instance", for Kubernetes. */
class KubernetesPlatformTest {

    /** Answers each {@code kubectl} call from a function of its arguments, and records them. */
    private static final class FakeRunner implements ProcessRunner {
        final List<List<String>> calls = new ArrayList<>();
        final Function<List<String>, Result> answer;

        FakeRunner(Function<List<String>, Result> answer) {
            this.answer = answer;
        }

        @Override
        public Result run(List<String> command, Map<String, String> environment, Duration timeout) {
            calls.add(command);
            return answer.apply(command);
        }

        @Override
        public Background start(List<String> command) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void stopAll() {
        }
    }

    private static ProcessRunner.Result ok(String stdout) {
        return new ProcessRunner.Result(0, stdout, "", false);
    }

    private static final FanOutTarget TARGET = FanOutTarget.parse("k8s:shop/deploy/orders");

    private static FanOutRequest request(String... extra) {
        List<String> args = new ArrayList<>(List.of("--target", "k8s:shop/deploy/orders"));
        args.addAll(List.of(extra));
        args.add("status");
        return FanOutRequest.parse(args.toArray(String[]::new));
    }

    @Test
    void listsRunningPodsAndSkipsTheRest() {
        FakeRunner runner = new FakeRunner(command -> command.contains("pods")
                ? ok("orders-1\tRunning\t\norders-2\tPending\t\norders-3\tRunning\t2026-12-04T10:00:00Z\n")
                : ok("app=orders,tier=web,\n"));

        FanOutPlatform.Listing listing = new KubernetesPlatform(runner, false).list(TARGET);

        assertEquals(List.of("orders-1"), listing.instances());
        assertEquals(List.of(new FanOutPlatform.Skipped("orders-2", "Pending"),
                new FanOutPlatform.Skipped("orders-3", "Terminating")), listing.skipped());
        assertEquals(List.of("kubectl", "-n", "shop", "get", "deployment", "orders"), runner.calls.get(0).subList(0, 6));
        assertEquals(List.of("kubectl", "-n", "shop", "get", "pods", "-l", "app=orders,tier=web"),
                runner.calls.get(1).subList(0, 7));
    }

    @Test
    void aSelectorWithExpressionsCannotBeFollowed() {
        FakeRunner runner = new FakeRunner(command -> ok("app=orders,\nexpressions"));

        CliError e = assertThrows(CliError.class, () -> new KubernetesPlatform(runner, false).list(TARGET));
        assertEquals(CliError.NO_TARGET, e.exitCode());
    }

    @Test
    void kubectlFailingToListIsExit8WithItsMessage() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(1, "",
                "Error from server (NotFound): deployments.apps \"orders\" not found\n", false));

        CliError e = assertThrows(CliError.class, () -> new KubernetesPlatform(runner, false).list(TARGET));
        assertEquals(CliError.NO_TARGET, e.exitCode());
        assertTrue(e.getMessage().contains("NotFound"), e.getMessage());
    }

    @Test
    void kubectlMissingIsExit8() {
        Function<List<String>, ProcessRunner.Result> noKubectl = command -> {
            throw new ProcessRunner.NotFound("kubectl", null);
        };
        FakeRunner runner = new FakeRunner(noKubectl);

        CliError e = assertThrows(CliError.class, () -> new KubernetesPlatform(runner, false).list(TARGET));
        assertEquals(CliError.NO_TARGET, e.exitCode());
    }

    @Test
    void runsLogctlThroughExecWithArgumentsUnquoted() {
        FakeRunner runner = new FakeRunner(command -> ok("done\n"));

        FanOutPlatform.Reply reply = new KubernetesPlatform(runner, false).run(TARGET, "orders-1",
                request("--container", "app"), List.of("set", "logger", "org.acme", "DEBUG", "--reason",
                        "it's \"slow\" $HOME"));

        assertEquals(0, reply.exitCode());
        assertEquals(List.of("kubectl", "-n", "shop", "exec", "orders-1", "-c", "app", "--", "logctl", "set", "logger",
                "org.acme", "DEBUG", "--reason", "it's \"slow\" $HOME"), runner.calls.get(0));
    }

    /** Issue #447: from a Windows client every kubectl argument is quoted for kubectl.exe, and arrives as given. */
    @Test
    void fromWindows_everyKubectlArgumentIsQuotedSoItArrivesAsGiven() {
        FakeRunner runner = new FakeRunner(command -> ok("orders-1\tRunning\t\n"));
        KubernetesPlatform windows = new KubernetesPlatform(runner, true);
        List<String> args = List.of("set", "logger", "org.acme", "DEBUG", "--reason", "ticket \"4412\" hotfix");

        windows.run(TARGET, "orders-1", request(), args);

        List<String> sent = runner.calls.get(0);
        assertEquals("\"ticket \\\"4412\\\" hotfix\"", sent.get(sent.size() - 1));
        List<String> expected = new ArrayList<>(List.of("kubectl", "-n", "shop", "exec", "orders-1", "--", "logctl"));
        expected.addAll(args);
        assertEquals(expected, WindowsArgsTest.split(WindowsArgsTest.jdkLegacyCommandLine(sent)),
                "what kubectl.exe receives");
    }

    @Test
    void theNodeSideExitCodeAndMessageComeBackWithoutKubectlsTrailer() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(5, "",
                "logctl: couldn't attach to the JVM.\ncommand terminated with exit code 5\n", false));

        FanOutPlatform.Reply reply = new KubernetesPlatform(runner, false).run(TARGET, "orders-1", request(), List.of("status"));

        assertEquals(5, reply.exitCode());
        assertEquals("logctl: couldn't attach to the JVM.\n", reply.stderr());
    }

    @Test
    void logctlMissingInTheContainerSaysWhereItLooked() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(126, "",
                "OCI runtime exec failed: exec failed: unable to start container process: exec: \"logctl\": "
                        + "executable file not found in $PATH: unknown\ncommand terminated with exit code 126\n", false));

        FanOutPlatform.Reply reply = new KubernetesPlatform(runner, false).run(TARGET, "orders-1", request(), List.of("status"));

        assertNull(reply.exitCode());
        assertTrue(reply.error().contains("--remote-logctl"), reply.error());
    }

    @Test
    void kubectlsOwnFailureIsNotTheNodesExitCode() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(1, "",
                "Error from server (NotFound): pods \"orders-1\" not found\n", false));

        FanOutPlatform.Reply reply = new KubernetesPlatform(runner, false).run(TARGET, "orders-1", request(), List.of("status"));

        assertNull(reply.exitCode());
        assertEquals("Error from server (NotFound): pods \"orders-1\" not found", reply.error());
    }

    @Test
    void aTimeoutSaysAChangeMayHaveApplied() {
        FakeRunner runner = new FakeRunner(command -> new ProcessRunner.Result(null, "", "", true));
        FanOutRequest change = FanOutRequest.parse(new String[] {"--target", "k8s:shop/deploy/orders",
                "--instance-timeout", "30s", "reset", "loggers"});

        FanOutPlatform.Reply reply = new KubernetesPlatform(runner, false).run(TARGET, "orders-1", change,
                List.of("reset", "loggers"));

        assertEquals("no reply within 30s; the change may or may not have been applied.", reply.error());
    }

    @Test
    void operatorIsTheKubernetesUser() {
        FakeRunner runner = new FakeRunner(command -> ok("ops@example.com"));
        assertEquals("ops@example.com", new KubernetesPlatform(runner, false).operator());

        FakeRunner unknown = new FakeRunner(command -> new ProcessRunner.Result(1, "", "unknown command", false));
        assertNull(new KubernetesPlatform(unknown).operator());
    }
}
