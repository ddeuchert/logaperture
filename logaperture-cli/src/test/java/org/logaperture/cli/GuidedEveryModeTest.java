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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.RuleData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.protocol.FleetChange;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.Setting;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Guided {@code set} and {@code list} with {@code --fleet} and {@code --target}
 * (doc/specs/guided-commands-every-mode.md). Each instance is a fake agent, reached as the mode reaches a real one:
 * through a fake hub's reads, or by running {@code logctl} on it and reading its {@code --json}.
 */
class GuidedEveryModeTest {

    private static final String TARGET = "k8s:shop/deploy/orders";

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

    private final FleetCommandTest.FakeHub hub = new FleetCommandTest.FakeHub();
    private final FakeTarget target = new FakeTarget();

    /** A target whose instances run {@code logctl} against their own fake agent. */
    private static final class FakeTarget implements FanOutPlatform {
        final Map<String, FakeLevelControlMXBean> agents = new LinkedHashMap<>();
        final Map<String, Reply> broken = new LinkedHashMap<>();
        /** What the next run on an instance gives instead, once. */
        final Map<String, Reply> garbledOnce = new java.util.concurrent.ConcurrentHashMap<>();
        /** {@code <instance> <arguments>} of every run. */
        final List<String> ran = Collections.synchronizedList(new ArrayList<>());

        @Override
        public Listing list(FanOutTarget target) {
            return new Listing(List.copyOf(agents.keySet()), List.of());
        }

        @Override
        public Reply run(FanOutTarget target, String instance, FanOutRequest request, List<String> args) {
            ran.add(instance + " " + String.join(" ", args));
            Reply garbled = garbledOnce.remove(instance);
            if (garbled != null) {
                return garbled;
            }
            if (broken.containsKey(instance)) {
                return broken.get(instance);
            }
            ByteArrayOutputStream stdout = new ByteArrayOutputStream();
            ByteArrayOutputStream stderr = new ByteArrayOutputStream();
            LevelControlMXBean agent = agents.get(instance);
            ControlPlane controlPlane = new ControlPlane() {
                @Override
                public LevelControlMXBean mbean() {
                    return agent;
                }

                @Override
                public void close() {
                }
            };
            int code = Main.run(args.toArray(String[]::new), new PrintStream(stdout, true, StandardCharsets.UTF_8),
                    new PrintStream(stderr, true, StandardCharsets.UTF_8), pid -> controlPlane,
                    InputStream.nullInputStream(), false);
            return new Reply(code, stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8),
                    null);
        }

        @Override
        public String operator() {
            return "ops@example.com";
        }

        List<String> changes() {
            return ran.stream().filter(line -> !line.contains(" list ")).sorted().toList();
        }

        long reads() {
            return ran.stream().filter(line -> line.contains(" list ")).count();
        }
    }

    @BeforeEach
    void twoOfEach() throws IOException {
        Files.deleteIfExists(RecentLoggers.file());
        Files.deleteIfExists(LastLevels.file());
        hub.connect("shop-1", "n1");
        hub.connect("shop-2", "n2");
        target.agents.put("pod-a", new FakeLevelControlMXBean());
        target.agents.put("pod-b", new FakeLevelControlMXBean());
        List<FakeLevelControlMXBean> agents = new ArrayList<>(hub.agents.values());
        agents.addAll(target.agents.values());
        for (FakeLevelControlMXBean agent : agents) {
            agent.loggers = new ArrayList<>(List.of(logger("com.acme.shop.OrderService", "INFO", false),
                    logger("com.acme.batch.OrderService", "INFO", false)));
            agent.handlerCatalog = new ArrayList<>(List.of(handler("CONSOLE", "INFO", null),
                    handler("ALL_HANDLERS", null, null), handler("DEFAULT_HANDLERS", null, "(auto: CONSOLE)")));
        }
    }

    private static LoggerInfoData logger(String name, String level, boolean overridden) {
        return new LoggerInfoData(name, level, level, overridden, overridden ? "jmx" : null, null,
                overridden ? "SESSION" : null, null);
    }

    private static HandlerInfoData handler(String ref, String level, String members) {
        return new HandlerInfoData(ref, level, false, null, null, false, null, null, null, null, members, null, null);
    }

    private static InputStream answers(String... lines) {
        String text = lines.length == 0 ? "" : String.join("\n", lines) + "\n";
        return new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8));
    }

    private int fleet(InputStream in, boolean terminal, String... command) {
        List<String> argv = new ArrayList<>(List.of("--fleet", "keywordservice"));
        argv.addAll(List.of(command));
        HubConnection.Connector connector = (pid, name, question) -> new HubConnection(null, null, hub);
        return FleetCommand.run(argv.toArray(String[]::new), out, err, in, terminal, connector);
    }

    private int target(InputStream in, boolean terminal, String... command) {
        List<String> argv = new ArrayList<>(List.of("--target", TARGET));
        argv.addAll(List.of(command));
        return FanOut.run(argv.toArray(String[]::new), out, err, in, terminal, platform -> target);
    }

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private FleetChange sent(int index) {
        String line = hub.changes.get(index);
        return FleetChange.read(Json.parseObject(line.substring(line.indexOf(' ') + 1)));
    }

    // --- a fleet -------------------------------------------------------------------------------------------------

    @Test
    void fleet_setLoggerAsksForEveryPartAndSendsWhatItPrinted() {
        int exit = fleet(answers("OrderService", "2", "d", "30m", "incident 4412", ""), true, "set", "logger");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("Fleet KeywordService: 2 nodes connected.\nWhich logger?"), out());
        assertTrue(out().contains("How long? for <duration> (e.g. for 30m), or sticky [for 4h]\n"), out());
        assertTrue(out().contains("This is the command:\n  logctl --fleet KeywordService set logger "
                + "com.acme.shop.OrderService DEBUG for 30m --reason \"incident 4412\"\n"
                + "CONSOLE will follow it (AUTO) until the change ends.\nApply to fleet KeywordService? [Y/n]"), out());
        assertEquals(1, hub.changes.size());
        FleetChange change = sent(0);
        assertEquals("com.acme.shop.OrderService", change.logger());
        assertEquals("DEBUG", change.level());
        assertEquals(Setting.Tier.FOR, change.tier());
        assertEquals(30 * 60_000L, change.forMillis());
        assertEquals("incident 4412", change.reason());
        assertTrue(out().contains("Fleet KeywordService, revision 42 (saved).\n"), out());
        assertEquals(List.of("com.acme.shop.OrderService"), RecentLoggers.read());
        assertEquals("DEBUG", LastLevels.read(LastLevels.Kind.LOGGER), "remember-last-level.md M3: a fleet change too");
    }

    @Test
    void fleet_partsGivenAreNotAskedForAndTheFleetsOptionsAreRepeated() {
        int exit = fleet(answers("w", "sticky", ""), true, "set", "logger", "com.acme.shop.OrderService", "--reason",
                "quiet", "--wait", "0");

        assertEquals(CliError.OK, exit, err());
        assertFalse(out().contains("Which logger?"), out());
        assertFalse(out().contains("Reason"), out());
        assertTrue(out().contains("  logctl --fleet KeywordService --wait 0 set logger com.acme.shop.OrderService WARN "
                + "sticky --reason quiet\n"), out());
        assertEquals(Setting.Tier.STICKY, sent(0).tier());
    }

    @Test
    void fleet_sessionIsExplainedAndAskedAgain() {
        int exit = fleet(answers("d", "session", "", "", "n"), true, "set", "logger", "com.acme.shop.OrderService");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("never 'session'"), out());
        assertTrue(out().endsWith("Not applied.\n"), out());
        assertEquals(List.of(), hub.changes);
    }

    @Test
    void fleet_theListSaysWhereNodesDiffer() {
        hub.agents.get("n2").loggers = new ArrayList<>(List.of(logger("com.acme.shop.OrderService", "DEBUG", true)));

        fleet(answers("OrderService", ""), true, "set", "logger");

        assertTrue(out().contains("  1  com.acme.batch.OrderService (INFO, native)\n"
                + "  2  com.acme.shop.OrderService  (INFO, native on 1; DEBUG, override on 1)\n"), out());
        assertTrue(out().endsWith("Not applied.\n"), out());
    }

    /** doc/specs/recent-list-levels.md L6 (issue #406): the recent list says where nodes differ, as a match list does. */
    @Test
    void fleet_theRecentListSaysWhereNodesDiffer_andOnlyWhatSomeNodeHas() {
        hub.agents.get("n2").loggers = new ArrayList<>(List.of(logger("com.acme.shop.OrderService", "DEBUG", true)));
        RecentLoggers.record("com.gone.Batch");
        RecentLoggers.record("com.acme.batch.OrderService"); // on n1 only
        RecentLoggers.record("com.acme.shop.OrderService");

        fleet(answers("?", "", ""), true, "set", "logger");

        assertTrue(out().contains("Recent:\n  1  com.acme.shop.OrderService  (INFO, native on 1; DEBUG, override on 1)\n"
                + "  2  com.acme.batch.OrderService (INFO, native)\n"), out());
        assertFalse(out().contains("com.gone.Batch"), out());
    }

    @Test
    void fleet_aNodeThatDoesNotAnswerIsNamedAndTheRestAreListed() {
        hub.silent.add("n2");

        int exit = fleet(answers("OrderService", "1", "d", "", "", ""), true, "set", "logger");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("1 of 2 nodes didn't answer (shop-2: The node didn't answer within 10s). "
                + "The list is from the other 1.\n"), out());
        assertEquals("com.acme.batch.OrderService", sent(0).logger());
    }

    @Test
    void fleet_withNoNodeTakesAnExactName() {
        hub.nodes.clear();

        int exit = fleet(answers("OrderService", "*.OrderService", "com.acme.Orders", "d", "", "", ""), true, "set",
                "logger");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("No node is connected.\n"), out());
        assertTrue(out().contains("Type the logger's exact name.\n"), out());
        assertEquals("com.acme.Orders", sent(0).logger());
    }

    /** Review of #406: with no node to read levels from, the recent list is still there, names as they are. */
    @Test
    void fleet_withNoNodeTheRecentListStillOffersTheHistory() {
        hub.nodes.clear();
        RecentLoggers.record("com.acme.Orders");

        int exit = fleet(answers("?", "1", "d", "", "", ""), true, "set", "logger");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("No node is connected.\nRecent:\n  1  com.acme.Orders\n"), out());
        assertEquals("com.acme.Orders", sent(0).logger());
    }

    @Test
    void fleet_severalPicksAreARevisionEachAndOneWait() {
        hub.results.add(List.of(new org.logaperture.hub.control.HubNodeResultData("shop-1", "n1", "applied", "", true,
                42)));

        int exit = fleet(answers("all", ""), true, "set", "logger", "*.OrderService", "DEBUG", "for", "1h");

        assertEquals(CliError.OK, exit, err());
        assertEquals(2, hub.changes.size());
        assertEquals("com.acme.batch.OrderService", sent(0).logger());
        assertEquals("com.acme.shop.OrderService", sent(1).logger());
        assertEquals(3_600_000L, sent(1).forMillis());
        assertEquals(1, hub.resultCalls);
        assertEquals(1, out().split("NODE ", -1).length - 1, "one table of nodes: " + out());
        assertTrue(out().contains("These are the commands:\n"), out());
    }

    @Test
    void fleet_aPatternInAScriptIsMatchedOnEveryNodeAndSavedAsOneChange() {
        hub.agents.get("n2").loggers.add(logger("com.acme.gift.OrderService", "INFO", false));
        assertEquals(CliError.USAGE, fleet(answers(), false, "set", "logger", "*.OrderService", "DEBUG"));
        assertTrue(err().contains("'*.OrderService' matches 3 currently-known loggers. Pass --yes"), err());
        assertEquals(CliError.USAGE, fleet(answers(), true, "set", "logger", "*.OrderService", "DEBUG", "session"));
        assertTrue(err().contains("never 'session'"), err());
        assertEquals(CliError.USAGE, fleet(answers(), false, "set", "logger", "com.acme.*", "DEBUG", "--yes"));
        assertTrue(err().contains("set 'com.acme' instead"), err());
        assertEquals(List.of(), hub.changes);

        hub.results.add(List.of());
        assertEquals(CliError.OK, fleet(answers(), false, "set", "logger", "*.OrderService", "DEBUG", "--yes"), err());

        assertEquals(1, hub.changes.size(), "M7: one revision");
        assertEquals(List.of("com.acme.batch.OrderService", "com.acme.gift.OrderService",
                "com.acme.shop.OrderService"), sent(0).loggerNames());
    }

    @Test
    void fleet_anInvalidPatternIsTheOperatorsMistakeNotTheNodes() {
        assertEquals(CliError.USAGE, fleet(answers(), false, "set", "logger", "com.*.Svc", "DEBUG", "--yes"));
        assertTrue(err().contains("invalid filter 'com.*.Svc'"), err());
        assertEquals(List.of(), hub.changes);
    }

    @Test
    void fleet_setDefaultHandlerWithoutNamesOpensThePicker() {
        hub.results.add(List.of());
        assertEquals(CliError.OK, fleet(answers("1", ""), true, "set", "default-handler"), err());
        assertTrue(out().contains("Choose its members:"), out());
        assertEquals(List.of("CONSOLE"), sent(0).handlers());
    }

    @Test
    void fleet_aPatternIsNotMatchedWhenANodeDoesntAnswer() {
        hub.silent.add("n2");
        assertEquals(CliError.MIXED, fleet(answers(), false, "set", "logger", "*.OrderService", "DEBUG", "--yes"));
        assertTrue(err().contains("1 of 2 nodes of fleet KeywordService didn't answer"), err());
        assertEquals(List.of(), hub.changes);
    }

    @Test
    void fleet_aPatternInResetIsMatchedInTheFleetsSettings() {
        hub.settings.add(new org.logaperture.hub.protocol.Setting("l-1",
                org.logaperture.hub.protocol.Setting.Kind.LEVEL, "com.acme.shop.OrderService", "DEBUG", null, null,
                0, false, org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L));
        hub.settings.add(new org.logaperture.hub.protocol.Setting("l-2",
                org.logaperture.hub.protocol.Setting.Kind.LEVEL, "org.other", "DEBUG", null, null,
                0, false, org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L));
        hub.silent.add("n1");
        hub.silent.add("n2");
        hub.results.add(List.of());

        fleet(answers(), false, "reset", "logger", "*.OrderService", "--include-sticky");

        assertEquals(List.of("com.acme.shop.OrderService"), sent(0).loggerNames(), "no node needed");
    }

    @Test
    void fleet_aRefusedPickDoesNotStopTheReport() {
        hub.refusal = new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub is stopping.");

        int exit = fleet(answers("all", ""), true, "set", "logger", "*.OrderService", "DEBUG");

        assertEquals(CliError.UNAVAILABLE, exit);
        assertTrue(err().contains("set logger com.acme.batch.OrderService DEBUG: The hub is stopping.\n"), err());
        assertTrue(err().contains("set logger com.acme.shop.OrderService DEBUG: The hub is stopping.\n"), err());
    }

    @Test
    void fleet_whatWasSavedIsShownWhenTheHubGoesAway() {
        hub.lostFrom = 1;

        int exit = fleet(answers("all", ""), true, "set", "logger", "*.OrderService", "DEBUG");

        assertEquals(CliError.UNEXPECTED, exit);
        assertTrue(out().contains("Fleet KeywordService, revision 42 (saved).\n"), out());
        assertTrue(err().contains("set logger com.acme.shop.OrderService DEBUG: failed (connection lost), so it may or "
                + "may not be saved."), err());
        assertEquals(List.of("com.acme.batch.OrderService"), RecentLoggers.read());
    }

    @Test
    void fleet_changesAfterALostConnectionAreNamedAsNotSent() {
        hub.lostFrom = 0;

        assertEquals(CliError.UNEXPECTED, fleet(answers("all", ""), true, "set", "logger", "*.OrderService", "DEBUG"));
        assertTrue(err().contains("set logger com.acme.shop.OrderService DEBUG: not sent.\n"), err());
        assertFalse(out().contains("(saved)"), out());
    }

    @Test
    void fleet_aSearchThatMatchesTooMuchIsNarrowedNotTheEndOfTheNode() {
        hub.tooLargeUnder.put("n1", 6);
        hub.tooLargeUnder.put("n2", 6);

        int exit = fleet(answers("?", "com.*", "OrderService", ""), true, "set", "logger");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("There are too many loggers to list."), out());
        assertTrue(out().contains("That matches too many loggers to list. Type a narrower name.\n"), out());
        assertTrue(out().contains("2 loggers match '*.OrderService':"), out());
        assertFalse(out().contains("didn't answer"), out());
    }

    @Test
    void fleet_oneNodeWithTooManyLoggersIsNamedAndAskedAgain() {
        hub.tooLargeUnder.put("n2", 18);
        hub.agents.get("n2").loggers.add(logger("com.acme.shop.only.OrderServiceOnTwo", "INFO", false));

        fleet(answers("OrderService", "OrderServiceOnTwo", "n"), true, "set", "logger");

        assertTrue(out().contains("Too many loggers match to list those of shop-2: a narrower name shows them too.\n"),
                out());
        assertTrue(out().contains("com.acme.shop.only.OrderServiceOnTwo"), out());
    }

    @Test
    void anInvalidPatternOnTheCommandLineIsAUsageError() {
        assertEquals(CliError.USAGE, fleet(answers(), true, "set", "logger", "com.*.Fo*o", "DEBUG"));
        assertEquals(1, err().lines().count(), err());
        errBytes.reset();
        assertEquals(CliError.USAGE, target(answers(), true, "set", "logger", "com.*.Fo*o", "DEBUG"));
        assertEquals(1, err().lines().count(), err());
        assertEquals(List.of(), target.changes());
    }

    @Test
    void fleet_loggersThatKeepTheirLevelAreOfferedForce() {
        hub.agents.get("n1").loggers.add(logger("com.acme.shop.OrderService.Audit", "WARN", false));

        hub.results.add(List.of());

        int exit = fleet(answers("d", "", "", "", ""), true, "set", "logger", "com.acme.shop.OrderService");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("1 logger under com.acme.shop.OrderService has its own level and won't follow DEBUG:\n"
                + "  com.acme.shop.OrderService.Audit  WARN\n"), out());
        assertTrue(out().contains("Set it to DEBUG too? [Y/n]"), out());
        assertTrue(out().contains("set logger com.acme.shop.OrderService DEBUG --force\n"), out());
        assertTrue(sent(0).force(), "M6: stored with the setting");
    }

    @Test
    void fleet_bareSetGoesToTheLogger() {
        assertEquals(CliError.OK, fleet(answers("l", ""), true, "set"), err());
        assertTrue(out().contains("Set a logger, a handler, or the default handlers?"), out());
        assertTrue(out().contains("Which logger?"), out());
    }

    @Test
    void fleet_unavailableIsSaidBeforeTheFirstQuestion() {
        HubConnection.Connector connector = (pid, name, question) -> new HubConnection(null, null, hub);
        int exit = FleetCommand.run(new String[] {"--fleet", "Orders", "set", "logger"}, out, err, answers(), true,
                connector);

        assertEquals(CliError.UNAVAILABLE, exit);
        assertTrue(err().contains("Fleet Orders is unavailable (its file is missing)"), err());
        assertEquals("", out());
    }

    @Test
    void fleet_anIncompleteCommandInAScriptSaysHowToBeAsked() {
        assertEquals(CliError.USAGE, fleet(answers(), false, "set", "logger"));
        assertTrue(err().contains(Parser.PROMPT_HINT), err());
        assertEquals(CliError.USAGE, fleet(answers(), true, "set", "logger", "--json"));
        assertEquals(CliError.USAGE, fleet(answers(), false, "list"));
        assertEquals("", out());
        assertEquals(List.of(), hub.reads);
    }

    @Test
    void fleet_listAsksThenRunsTheCompleteCommand() {
        int exit = fleet(answers("l", "OrderService"), true, "list", "--node", "shop-2");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().startsWith("List loggers, handlers or rules? [loggers/handlers/rules]\n"), out());
        assertTrue(out().contains("Command: logctl --fleet KeywordService --node shop-2 list loggers "
                + "\"*.OrderService\" --show-all\n=== shop-2 ===\n"), out());
        assertTrue(out().contains("1 of 1 node done.\n"), out());
        assertEquals(List.of("n2 listLoggers"), hub.reads);
    }

    // --- a target ------------------------------------------------------------------------------------------------

    @Test
    void target_setLoggerAsksOnceAndRunsWhatItPrinted() {
        int exit = target(answers("OrderService", "2", "d", "session", "incident 4412", ""), true, "--parallel", "4",
                "set", "logger");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().startsWith("Instances of " + TARGET + ":\n  pod-a\n  pod-b\nReading from 2 instances…\n"
                + "Which logger?"), out());
        assertTrue(out().contains("  logctl --target " + TARGET + " --parallel 4 set logger com.acme.shop.OrderService "
                + "DEBUG session --reason \"incident 4412\"\nCONSOLE will follow it (AUTO) until the change ends.\n"
                + "Apply to 2 instances? [Y/n]"), out());
        assertFalse(out().contains("Run '"), out());
        String args = " set logger com.acme.shop.OrderService DEBUG session --yes --reason incident 4412 "
                + "(via logctl --target, by ops@example.com)";
        assertEquals(List.of("pod-a" + args, "pod-b" + args), target.changes());
        assertEquals(4, target.reads(), "loggers and handlers once on each instance: " + target.ran);
        assertTrue(out().endsWith("2 of 2 instances done.\n"), out());
        assertEquals(List.of("com.acme.shop.OrderService"), RecentLoggers.read());
        assertEquals("DEBUG", LastLevels.read(LastLevels.Kind.LOGGER), "remember-last-level.md M3: --target too");
    }

    @Test
    void target_onlyTheInstancesGivenAreReadAndChanged() {
        int exit = target(answers("d", "", "", ""), true, "--instance", "pod-b", "set", "logger",
                "com.acme.shop.OrderService");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("  logctl --target " + TARGET + " --instance pod-b set logger "
                + "com.acme.shop.OrderService DEBUG\n"), out());
        assertTrue(out().contains("Apply to 1 instance? [Y/n]"), out());
        assertTrue(target.ran.stream().allMatch(line -> line.startsWith("pod-b ")), target.ran.toString());
    }

    @Test
    void target_aPatternOnATerminalPicksInsteadOfTakingEveryMatch() {
        int exit = target(answers("1", ""), true, "set", "logger", "*.OrderService", "DEBUG");

        assertEquals(CliError.OK, exit, err());
        assertEquals(2, target.changes().size());
        assertTrue(target.changes().get(0).startsWith("pod-a set logger com.acme.batch.OrderService DEBUG --yes"),
                target.changes().toString());
    }

    @Test
    void target_aPatternWithYesTakesEveryMatchAsBefore() {
        target(answers(), true, "set", "logger", "*.OrderService", "DEBUG", "--yes");

        assertEquals(0, target.reads());
        assertTrue(target.changes().get(0).startsWith("pod-a set logger *.OrderService DEBUG --yes"),
                target.changes().toString());
    }

    @Test
    void target_aCompleteCommandKeepsItsQuestion() {
        int exit = target(answers("n"), true, "set", "logger", "com.acme.shop.OrderService", "DEBUG");

        assertEquals(CliError.OK, exit);
        assertTrue(err().contains("on 2 instances of orders? [y/N]"), err());
        assertEquals(List.of(), target.ran);
    }

    @Test
    void target_anInstanceThatFailsIsNamedButStillChanged() {
        target.broken.put("pod-b", new FanOutPlatform.Reply(5, "", "couldn't attach to the JVM.\n", null));

        int exit = target(answers("OrderService", "1", "d", "", "", ""), true, "set", "logger");

        assertEquals(CliError.MIXED, exit);
        assertTrue(out().contains("1 of 2 instances didn't answer (pod-b: couldn't attach to the JVM). The list is "
                + "from the other 1.\n"), out());
        assertTrue(out().contains("1 of 2 instances done, 1 failed.\n"), out());
    }

    @Test
    void target_whenNoneAnswersItStopsWithTheirCode() {
        target.broken.put("pod-a", new FanOutPlatform.Reply(5, "", "couldn't attach to the JVM.\n", null));
        target.broken.put("pod-b", new FanOutPlatform.Reply(5, "", "couldn't attach to the JVM.\n", null));

        int exit = target(answers("OrderService"), true, "set", "logger");

        assertEquals(CliError.ATTACH_DENIED, exit);
        assertEquals("None of the 2 instances answered:\n  pod-a: couldn't attach to the JVM\n  pod-b: couldn't attach "
                + "to the JVM\n", err());
        assertEquals(List.of(), target.changes());
    }

    @Test
    void target_anInvalidPatternIsExplainedAndAskedAgain() {
        target(answers("Order*", ""), true, "set", "logger");

        assertTrue(out().contains("wildcard must be its own"), out());
        assertTrue(out().endsWith("Not applied.\n"), out());
    }

    @Test
    void target_theForceQuestionCoversEveryInstance() {
        target.agents.get("pod-b").loggers.add(logger("com.acme.shop.OrderService.Audit", "WARN", false));

        int exit = target(answers("d", "", "", "", ""), true, "set", "logger", "com.acme.shop.OrderService");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("Set it to DEBUG too? [Y/n]"), out());
        assertTrue(out().contains("set logger com.acme.shop.OrderService DEBUG --force\n"), out());
    }

    @Test
    void target_aHandlerOnlySomeHaveIsMarkedAndItsCommandNamesThem() {
        target.agents.get("pod-b").handlerCatalog.add(0, handler("FILE", "INFO", null));

        int exit = target(answers("4", "w", "", "", ""), true, "set", "handler");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("  4  FILE              INFO, on 1 of 2\n"), out());
        assertTrue(out().contains("  logctl --target " + TARGET + " --instance pod-b set handler FILE WARN\n"), out());
        assertTrue(out().contains("Apply to 1 instance? [Y/n]"), out());
        assertEquals(1, target.changes().size());
        assertTrue(target.changes().get(0).startsWith("pod-b set handler FILE WARN"), target.changes().toString());
    }

    @Test
    void fleet_setHandlerPicksFromEveryNodeAndAsksNoSession() {
        hub.agents.get("n2").handlerCatalog.add(0, handler("FILE", "INFO", null));
        hub.results.add(List.of());

        int exit = fleet(answers("h", "4", "w", "session", "", "", ""), true, "set");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("  4  FILE              INFO, on 1 of 2\n"), out());
        assertTrue(out().contains("never 'session'"), out());
        assertTrue(out().contains("  logctl --fleet KeywordService set handler FILE WARN\n"), out());
        FleetChange change = sent(0);
        assertEquals(FleetChange.Kind.SET_HANDLER, change.kind());
        assertEquals("FILE", change.handler());
        assertEquals("WARN", change.level());
    }

    @Test
    void fleet_severalHandlersAreCheckedAndWarnedAboutEach() {
        for (FakeLevelControlMXBean agent : hub.agents.values()) {
            agent.handlerCatalog.set(0, handler("CONSOLE", "DEBUG", null));
            agent.handlerCatalog.add(handler("FILE", "DEBUG", null));
        }
        hub.settings.add(new org.logaperture.hub.protocol.Setting("l-1",
                org.logaperture.hub.protocol.Setting.Kind.LEVEL, "com.acme.Worker", "DEBUG", null, null, 0, false,
                org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L));
        hub.results.add(List.of());

        int exit = fleet(answers("h", "1,4", "w", "", "", ""), true, "set");

        assertEquals(CliError.OK, exit, err());
        assertEquals(2, hub.changes.size(), out());
        assertTrue(out().contains("WARN: handler CONSOLE is now WARN and will drop DEBUG records from "
                + "com.acme.Worker."), out());
        assertTrue(out().contains("WARN: handler FILE is now WARN and will drop DEBUG records from "
                + "com.acme.Worker."), out());
    }

    @Test
    void fleet_resetOffersTheFleetsHandlerSettings() {
        hub.settings.add(org.logaperture.hub.protocol.Setting.handler("h-1", "CONSOLE", "WARN",
                org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L, null));
        hub.saved = true;
        hub.results.add(List.of());

        int exit = fleet(answers("1", "y", ""), true, "reset", "handler");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("CONSOLE  WARN  sticky"), out());
        assertEquals(1, hub.changes.size(), out());
        FleetChange change = sent(0);
        assertEquals(FleetChange.Kind.RESET_HANDLER, change.kind());
        assertEquals("CONSOLE", change.handler());
        assertTrue(change.includeSticky(), "a sticky one is picked on purpose");
    }

    @Test
    void target_defaultHandlersAreChosenFromEveryInstance() {
        int exit = target(answers("d", "1", ""), true, "set");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("DEFAULT_HANDLERS is now: (auto: CONSOLE)\n"), out());
        assertEquals(List.of("pod-a set default-handler CONSOLE", "pod-b set default-handler CONSOLE"),
                target.changes());
    }

    @Test
    void fleet_defaultHandlersAreChosenFromEveryNodeAndResetFromTheHub() {
        hub.results.add(List.of());
        int exit = fleet(answers("d", "1", ""), true, "set");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("DEFAULT_HANDLERS is now: (auto: CONSOLE)\n"), out());
        assertTrue(out().contains("  logctl --fleet KeywordService set default-handler CONSOLE\n"), out());
        assertEquals(List.of("CONSOLE"), sent(0).handlers());

        outBytes.reset();
        hub.settings.add(org.logaperture.hub.protocol.Setting.defaultHandlers("d-1", List.of("CONSOLE"), "alice", 1L,
                null));
        hub.settings.add(org.logaperture.hub.protocol.Setting.storms("s-1", true,
                org.logaperture.hub.protocol.Setting.Tier.STICKY, null, null, "alice", 1L, null)); // not offered
        exit = fleet(answers("1", ""), true, "reset");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("Default handlers\n    1  CONSOLE  kept across restarts"), out());
        assertEquals(FleetChange.Kind.RESET_DEFAULT_HANDLERS, sent(1).kind());
    }

    @Test
    void target_listAsksAndReadsNothingBeforehand() {
        int exit = target(answers("handlers"), true, "list");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("Command: logctl --target " + TARGET + " list handlers\n=== pod-a ===\n"), out());
        assertEquals(2, target.ran.size());
    }

    @Test
    void target_inAScriptItIsTheUsageErrorItWas() {
        assertEquals(CliError.USAGE, target(answers(), false, "set", "logger"));
        assertEquals(CliError.USAGE, target(answers(), true, "set", "logger", "--json"));
        assertTrue(err().contains(Parser.PROMPT_HINT), err());
        assertEquals(List.of(), target.ran);
    }

    @Test
    void target_aCommandThatCannotAskThereYetIsAUsageError() {
        assertEquals(CliError.USAGE, target(answers(), true, "apply", "recipe"));
        assertEquals(List.of(), target.ran);
    }

    // --- add rule ------------------------------------------------------------------------------------------------

    @Test
    void fleet_addRuleAsksForEveryPart() {
        int exit = fleet(answers("OrderService", "2", "d", "retrying", "n", "", "", "", "", "2h", "noise", ""), true,
                "add", "rule");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("How long should the rule last? for <duration>"), out());
        assertTrue(out().contains("  logctl --fleet KeywordService add rule drop com.acme.shop.OrderService "
                + "--message-contains retrying for 2h --reason noise\n"), out());
        FleetChange change = sent(0);
        assertEquals(FleetChange.Kind.ADD_RULE, change.kind());
        assertEquals("com.acme.shop.OrderService", change.logger());
        assertEquals("retrying", change.message());
        assertEquals(7_200_000L, change.forMillis());
        assertEquals(List.of("com.acme.shop.OrderService"), RecentLoggers.read());
    }

    @Test
    void fleet_aCompleteAddRuleWithAPatternOnlyPicks() {
        int exit = fleet(answers("1-2", ""), true, "add", "rule", "trim", "*.OrderService", "--frames", "5", "sticky");

        assertEquals(CliError.OK, exit, err());
        assertFalse(out().contains("Message contains"), out());
        assertEquals(2, hub.changes.size());
        assertEquals(5, sent(1).frames());
        assertEquals(Setting.Tier.STICKY, sent(1).tier());
    }

    @Test
    void fleet_anAddRuleForASessionIsRefusedBeforeAnyQuestion() {
        assertEquals(CliError.USAGE, fleet(answers(), true, "add", "rule", "drop", "com.acme.Worker", "session"));
        assertTrue(err().contains("never 'session'"), err());
        assertEquals(CliError.USAGE, fleet(answers(), false, "add", "rule", "drop"));
        assertTrue(err().contains(Parser.PROMPT_HINT), err());
        assertEquals("", out());
    }

    @Test
    void target_addRuleAsksForWhatIsMissing() {
        int exit = target(answers("Worn \"out\"", "n", "", "", "", "", "session", "", ""), true, "add", "rule", "drop",
                "com.acme.shop.OrderService");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("  logctl --target " + TARGET + " add rule drop com.acme.shop.OrderService "
                + "--message-contains \"Worn \\\"out\\\"\" session\nApply to 2 instances? [Y/n]"), out());
        assertEquals(2, target.changes().size());
        assertTrue(target.changes().get(1).startsWith("pod-b add rule drop com.acme.shop.OrderService "
                + "--message-contains Worn \"out\" session --yes"), target.changes().toString());
        assertEquals(2, target.reads(), "only the loggers are read");
    }

    // --- reset and alter rule ------------------------------------------------------------------------------------

    private static RuleData rule(String id, String action, String logger, String message, String tier) {
        boolean drop = action.equals("drop");
        return new RuleData(id, logger, action, "WARN", message, false, null, null, false, null, tier, null, null, null,
                0L, drop ? null : 3, drop ? null : false, null, false, drop ? true : null, drop ? 300_000L : null, false);
    }

    private void fleetSettings() {
        hub.settings.add(new Setting("l-1", Setting.Kind.LEVEL, "com.acme.orders", "DEBUG", null, null, 0, false,
                Setting.Tier.FOR, 1_790_000L, "incident", "ann", 1L));
        hub.settings.add(new Setting("r-77", Setting.Kind.DROP, "com.acme.noisy", null,
                new Setting.Match("retrying", false, null, null, false, "WARN"), 300_000L, 0, false,
                Setting.Tier.STICKY, null, null, "ann", 1L));
    }

    @Test
    void fleet_resetListsTheHubsSettingsEvenWithNoNodeConnected() {
        fleetSettings();
        hub.nodes.clear();

        int exit = fleet(answers("all", "y", ""), true, "reset");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("Currently changed:\n  Loggers\n    1  com.acme.orders  DEBUG  reverts in 29m\n"
                + "  Rules\n    2  r-77  drop com.acme.noisy  sticky\n"), out());
        assertTrue(out().contains("These are the commands:\n"
                + "  logctl --fleet KeywordService reset rule r-77 --include-sticky\n"
                + "  logctl --fleet KeywordService reset logger com.acme.orders\n"
                + "Apply to fleet KeywordService? [Y/n]"), out());
        assertEquals(FleetChange.Kind.RESET_RULE, sent(0).kind());
        assertTrue(sent(0).includeSticky());
        assertEquals(FleetChange.Kind.RESET_LOGGER, sent(1).kind());
        assertFalse(sent(1).includeSticky());
        assertEquals(List.of(), hub.reads, "nodes aren't asked");
    }

    @Test
    void fleet_resetWithNothingSetSaysSo() {
        assertEquals(CliError.OK, fleet(answers(), true, "reset", "rule"), err());
        assertTrue(out().contains("No rules are attached; nothing to reset.\n"), out());
        assertEquals(CliError.OK, fleet(answers(), true, "reset", "handler"), err());
        assertTrue(out().contains("No handler is overridden; nothing to reset.\n"), out());
    }

    @Test
    void fleet_alterRuleShowsItsPartsAndSendsOnlyWhatChanged() {
        fleetSettings();

        int exit = fleet(answers("1", "1,8", "gave up", "session", "2h", ""), true, "alter", "rule");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("Rules:\n  1  r-77  drop com.acme.noisy  --message-contains retrying"), out());
        assertTrue(out().contains("How long should the rule last? for <duration>"), out());
        assertTrue(out().contains("never 'session'"), out());
        assertTrue(out().contains("  logctl --fleet KeywordService alter rule r-77 --message-contains \"gave up\" "
                + "for 2h\n"), out());
        FleetChange change = sent(0);
        assertEquals(FleetChange.Kind.ALTER_RULE, change.kind());
        assertEquals("r-77", change.ruleId());
        assertEquals("gave up", change.message());
        assertEquals(7_200_000L, change.forMillis());
        assertEquals(null, change.below());
    }

    @Test
    void fleet_anAlterRuleWithAnUnknownIdOrAnOlderHubIsRefused() {
        assertEquals(CliError.USAGE, fleet(answers(), true, "alter", "rule", "r-9"));
        assertTrue(err().contains("No rule with id 'r-9' -- see 'logctl --fleet KeywordService list rules'."), err());

        hub.settingsFailure = new java.lang.reflect.UndeclaredThrowableException(
                new javax.management.ReflectionException(new NoSuchMethodException("settings")));
        assertEquals(CliError.UNAVAILABLE, fleet(answers(), true, "reset"));
        assertTrue(err().contains("it runs another version of LogAperture"), err());
    }

    @Test
    void target_resetListsARuleOnceAndNamesTheInstancesOfEachId() {
        target.agents.get("pod-a").rules = new ArrayList<>(List.of(rule("r1", "drop", "com.acme.noisy", "x", "SESSION"),
                rule("r2", "trim", "com.acme.http", null, "SESSION")));
        target.agents.get("pod-b").rules = new ArrayList<>(List.of(
                rule("r3", "drop", "com.acme.noisy", "x", "SESSION")));
        target.agents.get("pod-a").loggers.add(logger("com.acme.orders", "DEBUG", true));
        target.agents.get("pod-b").loggers.add(logger("com.acme.orders", "TRACE", true));

        int exit = target(answers("all", ""), true, "reset");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("    1  com.acme.orders  DEBUG on 1; TRACE on 1  session\n"), out());
        assertTrue(out().contains("    2  r1, r3  drop com.acme.noisy --message-contains x --below ERROR "
                + "--sample-full 5m  session\n         r1 on pod-a; r3 on pod-b\n    3  r2      trim com.acme.http "), out());
        assertTrue(out().contains("session, on 1 of 2\n"), out());
        assertTrue(out().contains("These are the commands:\n"
                + "  logctl --target " + TARGET + " --instance pod-a reset rule r1\n"
                + "  logctl --target " + TARGET + " --instance pod-b reset rule r3\n"
                + "  logctl --target " + TARGET + " --instance pod-a reset rule r2\n"
                + "  logctl --target " + TARGET + " reset logger com.acme.orders\nApply to 2 instances? [Y/n]"), out());
        assertEquals(List.of("pod-a reset logger com.acme.orders", "pod-a reset rule r1", "pod-a reset rule r2",
                "pod-b reset logger com.acme.orders", "pod-b reset rule r3"), target.changes());
        assertEquals(6, target.reads(), "loggers, handlers and rules, once on each");
    }

    @Test
    void target_aRuleIsNeverResetOnAnInstanceThatDidNotAnswer() {
        target.agents.get("pod-a").rules = new ArrayList<>(List.of(rule("r1", "drop", "com.acme.noisy", "x",
                "SESSION")));
        target.broken.put("pod-b", new FanOutPlatform.Reply(null, "", "", "no answer within 2m"));

        int exit = target(answers("1", ""), true, "reset", "rule");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("1 of 2 instances didn't answer (pod-b: no answer within 2m)"), out());
        assertTrue(out().contains("  logctl --target " + TARGET + " --instance pod-a reset rule r1\n"
                + "Apply to 1 instance? [Y/n]"), out());
    }

    @Test
    void target_aReplyThatIsNotJsonIsAskedForOnceMore() {
        target.agents.get("pod-a").rules = new ArrayList<>(List.of(rule("r1", "drop", "com.acme.noisy", "x",
                "SESSION")));
        target.garbledOnce.put("pod-a", new FanOutPlatform.Reply(0, "2026-12-14 01:43:25\nFull thread dump", "", null));

        target(answers(""), true, "reset", "rule");

        assertFalse(out().contains("didn't answer"), out());
        assertTrue(out().contains("  r1  drop com.acme.noisy"), out());
    }

    @Test
    void target_alterRuleByAnIdThatMeansDifferentRulesIsRefused() {
        target.agents.get("pod-a").rules = new ArrayList<>(List.of(rule("r1", "drop", "com.acme.noisy", "x",
                "SESSION")));
        target.agents.get("pod-b").rules = new ArrayList<>(List.of(rule("r1", "trim", "com.acme.http", null,
                "SESSION")));

        assertEquals(CliError.USAGE, target(answers(), true, "alter", "rule", "r1"));
        assertTrue(err().contains("r1 isn't the same rule on every instance:\n  pod-a: drop com.acme.noisy "), err());
        assertTrue(err().contains("\n  pod-b: trim com.acme.http"), err());
        assertEquals(List.of(), target.changes());
    }

    @Test
    void target_rulesThatDifferOnlyInTheirLifetimeCanBeToldApart() {
        target.agents.get("pod-a").rules = new ArrayList<>(List.of(rule("r1", "drop", "com.acme", "x", "STICKY")));
        target.agents.get("pod-b").rules = new ArrayList<>(List.of(rule("r1", "drop", "com.acme", "x", "SESSION")));

        target(answers(""), true, "alter", "rule");

        assertTrue(out().contains("--sample-full 5m  (sticky, on 1 of 2)\n       r1 on pod-a\n"), out());
        assertTrue(out().contains("--sample-full 5m  (session, on 1 of 2)\n       r1 on pod-b\n"), out());
        assertEquals(CliError.USAGE, target(answers(), true, "alter", "rule", "r1"));
        assertTrue(err().contains("pod-a: drop com.acme --message-contains x --below ERROR --sample-full 5m  (sticky)"),
                err());
        assertTrue(err().contains("  (session)\n"), err());
    }

    @Test
    void target_alterRulePrintsACommandForEachId() {
        target.agents.get("pod-a").rules = new ArrayList<>(List.of(rule("r1", "trim", "com.acme.http", null,
                "SESSION")));
        target.agents.get("pod-b").rules = new ArrayList<>(List.of(rule("r2", "trim", "com.acme.http", null,
                "SESSION")));

        for (FakeLevelControlMXBean agent : target.agents.values()) {
            agent.alterRuleResult = new org.logaperture.control.jmx.RuleAlterationData(agent.rules.get(0),
                    "--frames 3", "SESSION", null, true);
        }

        int exit = target(answers("1", ""), true, "alter", "rule", "--frames", "9");

        assertEquals(CliError.OK, exit, err());
        assertTrue(out().contains("  1  r1, r2  trim com.acme.http  --below ERROR --frames 3  (session)\n"
                + "       r1 on pod-a; r2 on pod-b\n"), out());
        assertEquals(2, target.changes().size());
        assertTrue(target.changes().get(0).startsWith("pod-a alter rule r1 --frames 9"), target.changes().toString());
        assertTrue(target.changes().get(1).startsWith("pod-b alter rule r2 --frames 9"), target.changes().toString());
    }
}
