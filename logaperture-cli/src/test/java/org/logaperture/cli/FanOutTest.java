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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/exec-fan-out.md, driven through a stand-in platform. */
class FanOutTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

    /** A platform whose instances reply as told; records each node-side command line. */
    private static class FakePlatform implements FanOutPlatform {
        final Map<String, Reply> replies = new LinkedHashMap<>();
        final List<Skipped> skipped = new ArrayList<>();
        final List<List<String>> ran = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger mostAtOnce = new AtomicInteger();
        String operator = "ops@example.com";
        CliError listFailure;
        long delayMillis;

        FakePlatform reply(String instance, Reply reply) {
            replies.put(instance, reply);
            return this;
        }

        @Override
        public Listing list(FanOutTarget target) {
            if (listFailure != null) {
                throw listFailure;
            }
            return new Listing(List.copyOf(replies.keySet()), skipped);
        }

        @Override
        public Reply run(FanOutTarget target, String instance, FanOutRequest request, List<String> args) {
            int now = running.incrementAndGet();
            mostAtOnce.accumulateAndGet(now, Math::max);
            try {
                if (delayMillis > 0) {
                    Thread.sleep(delayMillis);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                running.decrementAndGet();
            }
            ran.add(args);
            return replies.get(instance);
        }

        @Override
        public String operator() {
            return operator;
        }
    }

    private static FanOutPlatform.Reply ok(String stdout) {
        return new FanOutPlatform.Reply(0, stdout, "", null);
    }

    private int run(FakePlatform platform, boolean interactive, String input, String... args) {
        InputStream in = new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8));
        return FanOut.run(args, out, err, in, interactive, p -> platform);
    }

    private int run(FakePlatform platform, String... args) {
        return run(platform, false, "", args);
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    @Test
    void readOnlyCommandRunsOnEveryInstanceInListedOrder() {
        FakePlatform platform = new FakePlatform()
                .reply("pod-a", ok("Overrides: none\n"))
                .reply("pod-b", ok("Overrides: none\n"));
        platform.delayMillis = 20;

        int code = run(platform, "--target", "k8s:shop/deploy/orders", "status");

        assertEquals(0, code);
        assertEquals("=== pod-a ===\nOverrides: none\n\n=== pod-b ===\nOverrides: none\n\n2 of 2 instances done.\n",
                out());
        assertEquals(List.of(List.of("status"), List.of("status")), platform.ran);
    }

    @Test
    void aFailedInstanceIsShownAndTheExitCodeSaysMixed() {
        FakePlatform platform = new FakePlatform()
                .reply("pod-a", ok("Overrides: none\n"))
                .reply("pod-b", new FanOutPlatform.Reply(5, "", "logctl: couldn't attach to the JVM.\n", null))
                .reply("pod-c", FanOutPlatform.Reply.failed("no reply within 2m."));

        int code = run(platform, "--target", "k8s:deploy/orders", "status");

        assertEquals(CliError.MIXED, code);
        assertTrue(out().contains("=== pod-b ===\nFAILED (exit 5): logctl: couldn't attach to the JVM.\n"), out());
        assertTrue(out().contains("=== pod-c ===\nFAILED: no reply within 2m.\n"), out());
        assertTrue(out().endsWith("1 of 3 instances done, 2 failed.\n"), out());
    }

    @Test
    void everyInstanceFailingAlikeGivesThatCode() {
        FanOutPlatform.Reply denied = new FanOutPlatform.Reply(5, "", "couldn't attach\n", null);
        FakePlatform platform = new FakePlatform().reply("a", denied).reply("b", denied);

        assertEquals(5, run(platform, "--target", "k8s:deploy/orders", "status"));
    }

    @Test
    void everyInstanceUnreachableIsMixedNotACodeOfItsOwn() {
        FakePlatform platform = new FakePlatform()
                .reply("a", FanOutPlatform.Reply.failed("tunnel didn't open"))
                .reply("b", FanOutPlatform.Reply.failed("tunnel didn't open"));

        assertEquals(CliError.MIXED, run(platform, "--target", "k8s:deploy/orders", "status"));
    }

    @Test
    void jsonEmbedsEachReplyUnchanged() {
        FakePlatform platform = new FakePlatform()
                .reply("pod-a", ok("{\"overrides\":[]}\n"))
                .reply("pod-b", new FanOutPlatform.Reply(5, "", "couldn't attach\n", null));
        platform.skipped.add(new FanOutPlatform.Skipped("pod-c", "Pending"));

        int code = run(platform, "--target", "k8s:deploy/orders", "status", "--json");

        assertEquals(CliError.MIXED, code);
        assertEquals("{\"target\":\"k8s:deploy/orders\",\"instances\":["
                + "{\"instance\":\"pod-a\",\"exitCode\":0,\"result\":{\"overrides\":[]},\"error\":null},"
                + "{\"instance\":\"pod-b\",\"exitCode\":5,\"result\":null,\"error\":\"couldn't attach\"}],"
                + "\"skipped\":[{\"instance\":\"pod-c\",\"reason\":\"Pending\"}],\"succeeded\":1,\"failed\":1}\n", out());
        assertEquals(List.of("status", "--json"), platform.ran.get(0));
    }

    @Test
    void aReplyThatIsNotJsonFails() {
        FakePlatform platform = new FakePlatform().reply("pod-a", ok("Overrides: none\n"));

        int code = run(platform, "--target", "k8s:deploy/orders", "status", "--json");

        assertEquals(CliError.MIXED, code);
        assertTrue(out().contains("\"exitCode\":null,\"result\":null,\"error\":\"the reply wasn't JSON: Overrides: none\""),
                out());
    }

    @Test
    void aChangeOffATerminalNeedsYesAndNothingRuns() {
        FakePlatform platform = new FakePlatform().reply("a", ok(""));

        int code = run(platform, "--target", "k8s:deploy/orders", "set", "logger", "org.acme", "DEBUG");

        assertEquals(CliError.USAGE, code);
        assertTrue(err().contains("needs --yes"), err());
        assertTrue(platform.ran.isEmpty());
    }

    @Test
    void aChangeWithYesPassesYesAndTheOperatorInTheReason() {
        FakePlatform platform = new FakePlatform().reply("a", ok("Set.\n"));

        int code = run(platform, "--target", "k8s:deploy/orders", "set", "logger", "org.acme.*", "DEBUG", "for", "30m",
                "--reason", "incident 4412", "--yes");

        assertEquals(0, code);
        assertEquals(List.of("set", "logger", "org.acme.*", "DEBUG", "for", "30m", "--yes", "--reason",
                "incident 4412 (via logctl --target, by ops@example.com)"), platform.ran.get(0));
    }

    @Test
    void aReasonIsAddedEvenWhenTheOperatorGaveNone() {
        FakePlatform platform = new FakePlatform().reply("a", ok(""));
        platform.operator = null;

        run(platform, "--target", "k8s:deploy/orders", "set", "handler", "CONSOLE", "DEBUG", "--yes");

        assertEquals(List.of("set", "handler", "CONSOLE", "DEBUG", "--reason", "via logctl --target"),
                platform.ran.get(0));
    }

    @Test
    void yesIsNotPassedToACommandThatDoesNotTakeIt() {
        FakePlatform platform = new FakePlatform().reply("a", ok(""));

        run(platform, "--target", "k8s:deploy/orders", "reset", "loggers", "--yes");

        assertEquals(List.of("reset", "loggers"), platform.ran.get(0));
    }

    @Test
    void onATerminalAChangeAsksFirst() {
        FakePlatform platform = new FakePlatform().reply("pod-a", ok("")).reply("pod-b", ok(""));

        int code = run(platform, true, "y\n", "--target", "k8s:deploy/orders", "set", "logger", "org.acme", "DEBUG");

        assertEquals(0, code);
        assertTrue(err().contains("Instances of k8s:deploy/orders:\n  pod-a\n  pod-b\n"), err());
        assertTrue(err().contains("Run 'set logger org.acme DEBUG' on 2 instances of orders? [y/N]"), err());
        assertEquals("--yes", platform.ran.get(0).get(4), "a confirmed change runs without asking on the node");
    }

    @Test
    void answeringNoRunsNothing() {
        FakePlatform platform = new FakePlatform().reply("pod-a", ok(""));

        int code = run(platform, true, "n\n", "--target", "k8s:deploy/orders", "reset", "loggers");

        assertEquals(0, code);
        assertTrue(err().contains("Not applied."));
        assertTrue(platform.ran.isEmpty());
    }

    @Test
    void readOnlyCommandsNeverAsk() {
        FakePlatform platform = new FakePlatform().reply("pod-a", ok(""));

        assertEquals(0, run(platform, true, "", "--target", "k8s:deploy/orders", "list", "loggers"));
        assertFalse(err().contains("[y/N]"));
    }

    @Test
    void instanceKeepsOnlyTheNamedOnes() {
        FakePlatform platform = new FakePlatform().reply("a", ok("")).reply("b", ok("")).reply("c", ok(""));

        run(platform, "--target", "k8s:deploy/orders", "--instance", "c,a", "status");

        assertTrue(out().startsWith("=== a ===\n\n=== c ===\n"), out());
        assertEquals(2, platform.ran.size());
    }

    @Test
    void anUnknownInstanceNameIsAUsageErrorBeforeAnythingRuns() {
        FakePlatform platform = new FakePlatform().reply("a", ok(""));

        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "--instance", "b", "status"));
        assertTrue(err().contains("has no instance named b. Its instances: a."), err());
        assertTrue(platform.ran.isEmpty());
    }

    /** doc/specs/instance-identity.md I11. */
    @Test
    void onAppServiceTheFirstCharactersOfAnIdAreEnough() {
        FakePlatform platform = new FakePlatform().reply("0646918ae0", ok("")).reply("59ed24a751", ok(""))
                .reply("59aa00", ok(""));

        assertEquals(0, run(platform, "--target", "appservice:rg/shop", "--instance", "59ed,0646918ae0", "status"));
        assertTrue(out().startsWith("=== 0646918ae0 ===\n\n=== 59ed24a751 ===\n"), out());
        assertEquals(2, platform.ran.size());

        assertEquals(CliError.USAGE, run(platform, "--target", "appservice:rg/shop", "--instance", "59", "status"));
        assertTrue(err().contains("59 matches 2 instances of appservice:rg/shop: 59ed24a751, 59aa00."), err());
        assertEquals(CliError.USAGE, run(platform, "--target", "appservice:rg/shop", "--instance", "ff", "status"));
        assertTrue(err().contains("has no instance named ff."), err());
        assertEquals(2, platform.ran.size(), "nothing ran");
    }

    @Test
    void aFullIdWinsOverALongerOneThatStartsWithIt() {
        FakePlatform platform = new FakePlatform().reply("59ed", ok("")).reply("59ed24", ok(""));

        assertEquals(0, run(platform, "--target", "appservice:rg/shop", "--instance", "59ed", "status"));
        assertEquals(1, platform.ran.size());
    }

    @Test
    void aPodMustBeNamedInFull() {
        FakePlatform platform = new FakePlatform().reply("orders-a", ok(""));

        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "--instance", "orders", "status"));
        assertTrue(platform.ran.isEmpty());
    }

    @Test
    void listingFailureIsExit8() {
        FakePlatform platform = new FakePlatform();
        platform.listFailure = new CliError(CliError.NO_TARGET, "logctl: kubectl isn't installed.");

        assertEquals(CliError.NO_TARGET, run(platform, "--target", "k8s:deploy/orders", "status"));
    }

    @Test
    void noRunningInstanceIsExit8() {
        FakePlatform platform = new FakePlatform();
        platform.skipped.add(new FanOutPlatform.Skipped("pod-a", "Pending"));

        assertEquals(CliError.NO_TARGET, run(platform, "--target", "k8s:deploy/orders", "status"));
        assertTrue(err().contains("Skipped: pod-a (Pending)."), err());
    }

    @Test
    void parallelLimitsHowManyRunAtOnce() {
        FakePlatform platform = new FakePlatform();
        for (int i = 0; i < 6; i++) {
            platform.reply("pod-" + i, ok(""));
        }
        platform.delayMillis = 50;

        run(platform, "--target", "k8s:deploy/orders", "--parallel", "2", "status");

        assertEquals(2, platform.mostAtOnce.get());
        assertEquals(6, platform.ran.size());
    }

    @Test
    void wrongCommandLinesFailBeforeListing() {
        FakePlatform platform = new FakePlatform();
        platform.listFailure = new CliError(CliError.NO_TARGET, "should not list");

        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "attach"));
        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "export", "vendor-defaults"));
        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "set", "logger"));
        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "--pid", "12", "status"));
        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "status", "--yes"));
        assertEquals(CliError.USAGE, run(platform, "--target", "k8s:deploy/orders", "reset", "loggers", "--reason", "x",
                "--yes"));
        assertEquals(CliError.USAGE, run(platform, "--target", "nomad:x", "status"));
        assertFalse(err().contains("should not list"));
    }

    @Test
    void anInstanceThatThrowsFailsAloneAndTheOthersAreShown() {
        FakePlatform platform = new FakePlatform() {
            @Override
            public Reply run(FanOutTarget target, String instance, FanOutRequest request, List<String> args) {
                if (instance.equals("b")) {
                    throw new java.io.UncheckedIOException(new java.io.IOException("Read-only file system"));
                }
                return super.run(target, instance, request, args);
            }
        }.reply("a", ok("done\n")).reply("b", ok(""));

        int code = run(platform, "--target", "k8s:deploy/orders", "status");

        assertEquals(CliError.MIXED, code);
        assertTrue(out().contains("=== a ===\ndone\n"), out());
        assertTrue(out().contains("=== b ===\nFAILED: logctl: java.io.IOException: Read-only file system"), out());
    }

    @Test
    void alterRuleKeepsTheRulesReasonUnlessOneIsGiven() {
        FakePlatform platform = new FakePlatform().reply("a", ok(""));

        run(platform, "--target", "k8s:deploy/orders", "alter", "rule", "r3", "--below", "WARN", "--yes");
        assertEquals(List.of("alter", "rule", "r3", "--below", "WARN"), platform.ran.get(0));

        run(platform, "--target", "k8s:deploy/orders", "alter", "rule", "r3", "--reason", "quieter", "--yes");
        assertEquals(List.of("alter", "rule", "r3", "--reason", "quieter (via logctl --target, by ops@example.com)"),
                platform.ran.get(1));
    }

    @Test
    void exitCodesLeave7Reserved() {
        assertEquals(8, CliError.MIXED);
        assertEquals(9, CliError.NO_TARGET);
    }

    @Test
    void targetParsing() {
        FanOutTarget app = FanOutTarget.parse("appservice:orders-rg/orders/staging");
        assertEquals("orders-rg", app.group());
        assertEquals("orders", app.name());
        assertEquals("staging", app.slot());

        FanOutTarget pod = FanOutTarget.parse("k8s:shop/sts/orders");
        assertEquals("shop", pod.namespace());
        assertEquals("statefulset", pod.kind());
        assertEquals("orders", pod.name());

        FanOutTarget noNamespace = FanOutTarget.parse("k8s:deploy/orders");
        assertNull(noNamespace.namespace());
        assertEquals("deployment", noNamespace.kind());

        assertThrows(CliError.class, () -> FanOutTarget.parse("k8s:pod/orders"));
        assertThrows(CliError.class, () -> FanOutTarget.parse("appservice:orders"));
        assertThrows(CliError.class, () -> FanOutTarget.parse("k8s:shop//orders"));
        assertThrows(CliError.class, () -> FanOutTarget.parse("orders"));
    }

    @Test
    void requestDefaultsAndOptions() {
        FanOutRequest request = FanOutRequest.parse(new String[] {"--target", "k8s:deploy/orders", "status"});
        assertEquals(8, request.parallel());
        assertEquals(Duration.ofMinutes(2), request.timeout());

        FanOutRequest custom = FanOutRequest.parse(new String[] {"--instance-timeout", "30s", "--container", "app",
                "--remote-logctl", "/opt/la/bin/logctl", "status", "--target", "k8s:deploy/orders"});
        assertEquals(Duration.ofSeconds(30), custom.timeout());
        assertEquals("app", custom.container());
        assertEquals("/opt/la/bin/logctl", custom.remoteLogctl());
        assertEquals(List.of("status"), custom.commandArgs());

        assertThrows(CliError.class, () -> FanOutRequest.parse(new String[] {"--target", "appservice:rg/app",
                "--container", "app", "status"}));
        assertThrows(CliError.class, () -> FanOutRequest.parse(new String[] {"--target", "k8s:deploy/orders",
                "--parallel", "0", "status"}));
    }

    @Test
    void helpAndVersionStayLocal() {
        assertFalse(FanOutRequest.isFanOut(new String[] {"--target", "k8s:deploy/x", "status", "--help"}));
        assertFalse(FanOutRequest.isFanOut(new String[] {"--target", "k8s:deploy/x", "--version"}));
        assertTrue(FanOutRequest.isFanOut(new String[] {"status", "--target", "k8s:deploy/x"}));
        assertFalse(FanOutRequest.isFanOut(new String[] {"set", "logger", "x", "DEBUG", "--reason", "--target"}));
    }

    @Test
    void confirmationQuotesArgumentsWithSpaces() {
        FanOutRequest request = FanOutRequest.parse(new String[] {"--target", "k8s:deploy/orders", "add", "rule",
                "drop", "org.acme", "--message-contains", "it's slow", "--yes"});
        assertEquals("add rule drop org.acme --message-contains 'it'\\''s slow'", request.commandText());
    }

    @Test
    void jsonCheck() {
        assertTrue(JsonCheck.isOneValue("{\"a\":[1,-2.5e3,true,false,null,\"x\\u00e9\\n\"]}\n"));
        assertTrue(JsonCheck.isOneValue("  [] "));
        assertFalse(JsonCheck.isOneValue("{} {}"));
        assertFalse(JsonCheck.isOneValue("{\"a\":1,}"));
        assertFalse(JsonCheck.isOneValue("Overrides: none"));
        assertFalse(JsonCheck.isOneValue(""));
        assertFalse(JsonCheck.isOneValue("{\"a\":01}"));
    }
}
