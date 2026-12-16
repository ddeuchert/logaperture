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
import org.logaperture.hub.control.HubChangeData;
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.control.jmx.DoctorFindingData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubNodeData;
import org.logaperture.hub.control.HubNodeResultData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubResultsData;
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;
import org.logaperture.hub.control.OpenJson;
import org.logaperture.hub.protocol.FleetChange;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.Setting;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.management.MBeanException;
import javax.management.MBeanOperationInfo;
import javax.management.MBeanParameterInfo;
import javax.management.StandardMBean;
import javax.management.openmbean.OpenType;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code logctl --fleet} and {@code logctl list fleets} against a fake hub (doc/specs/hub.md, #3, #7, #17, C7, C17). */
class FleetCommandTest {

    /** A hub with three fleets that records changes and answers results from a queue. */
    static final class FakeHub implements HubControlMXBean {
        @Override
        public String backup() {
            throw new UnsupportedOperationException("not a fleet command");
        }

        @Override
        public org.logaperture.hub.control.HubRepairData compare(String backup) {
            throw new UnsupportedOperationException("not a fleet command");
        }

        @Override
        public org.logaperture.hub.control.HubRepairData restore(String backup, String fleet, boolean confirm,
                String operator, String reason) {
            throw new UnsupportedOperationException("not a fleet command");
        }

        @Override
        public org.logaperture.hub.control.HubRepairData rebuildList(List<String> missing, boolean confirm,
                String operator) {
            throw new UnsupportedOperationException("not a fleet command");
        }

        @Override
        public org.logaperture.hub.control.HubRepairData startEmpty(String fleet, boolean confirm, String operator,
                String reason) {
            throw new UnsupportedOperationException("not a fleet command");
        }

        @Override
        public org.logaperture.hub.control.HubRepairData deleteFleet(String fleet, boolean confirm, String operator,
                String reason) {
            throw new UnsupportedOperationException("not a fleet command");
        }

        final List<String> changes = new ArrayList<>();
        final Deque<List<HubNodeResultData>> results = new ArrayDeque<>();
        boolean saved = true;
        RuntimeException refusal;
        RuntimeException resultsFailure;
        int resultCalls;
        /** The connected nodes, and each one's agent, which a read runs on as a node would. */
        final List<HubNodeData> nodes = new ArrayList<>();
        final Map<String, FakeLevelControlMXBean> agents = new LinkedHashMap<>();
        /** Nodes that don't answer in time; and nodes that answer this many reads, then go quiet. */
        final Set<String> silent = new java.util.HashSet<>();
        /** Nodes whose logger list is too large to send, unless it is filtered by a pattern or name this long. */
        final Map<String, Integer> tooLargeUnder = new java.util.concurrent.ConcurrentHashMap<>();
        /** The change with this index, and later ones, fail as when the connection to the hub is lost. */
        int lostFrom = Integer.MAX_VALUE;
        final Map<String, Integer> answersBeforeSilence = new java.util.concurrent.ConcurrentHashMap<>();
        /** logctl reads several nodes at once (FleetReads), so what reads touch is thread-safe. */
        final List<String> reads = java.util.Collections.synchronizedList(new ArrayList<>());

        void connect(String name, String id) {
            nodes.add(new HubNodeData(name, id, "1.1.0", true));
            agents.put(id, new FakeLevelControlMXBean());
        }

        @Override
        public List<HubNodeData> nodes(String fleet) {
            return nodes;
        }

        /** As a node runs it (HubEngine.read): the operation on its agent's MXBean, its result as JSON. */
        @Override
        public String read(String fleet, String node, String read) {
            Map<String, Object> asked = Json.parseObject(read);
            String operation = Json.string(asked, "operation");
            List<Object> args = Json.listOrEmpty(asked, "args");
            reads.add(node + " " + operation);
            Integer left = answersBeforeSilence.computeIfPresent(node, (name, answers) -> answers - 1);
            if (silent.contains(node) || left != null && left < 0) {
                throw new HubRefusedException(HubRefusedException.UNAVAILABLE, "The node didn't answer within 10s.");
            }
            if (operation.equals("listLoggers") && tooLargeUnder.containsKey(node)
                    && (args.get(0) == null || args.get(0).toString().length() < tooLargeUnder.get(node))) {
                return "{\"result\":null,\"code\":\"too-large\",\"message\":\"the answer is too large\"}";
            }
            StandardMBean agent = new StandardMBean(agents.get(node), LevelControlMXBean.class, true);
            Map<String, Object> answer = new LinkedHashMap<>();
            try {
                for (MBeanOperationInfo info : agent.getMBeanInfo().getOperations()) {
                    if (info.getName().equals(operation) && info.getSignature().length == args.size()) {
                        MBeanParameterInfo[] parameters = info.getSignature();
                        Object[] values = new Object[parameters.length];
                        String[] signature = new String[parameters.length];
                        for (int i = 0; i < parameters.length; i++) {
                            values[i] = OpenJson.read(args.get(i),
                                    (OpenType<?>) parameters[i].getDescriptor().getFieldValue("openType"));
                            signature[i] = parameters[i].getType();
                        }
                        answer.put("result", OpenJson.write(agent.invoke(operation, values, signature)));
                        return Json.write(answer);
                    }
                }
                throw new AssertionError("no " + operation);
            } catch (MBeanException | javax.management.ReflectionException | RuntimeException e) {
                // as HubEngine.failure tells them apart
                Throwable cause = e instanceof javax.management.RuntimeMBeanException wrapped
                        ? wrapped.getTargetException() : e instanceof MBeanException wrapped
                        ? wrapped.getTargetException() : e;
                answer.put("result", null);
                if (cause instanceof org.logaperture.core.CapabilityDeniedException denied) {
                    answer.put("code", "denied");
                    answer.put("message", String.valueOf(denied.capability()));
                } else {
                    answer.put("code", cause instanceof IllegalArgumentException ? "invalid" : "failed");
                    answer.put("message", cause.getMessage());
                }
                return Json.write(answer);
            }
        }

        String state = HubStatusData.SERVING;

        @Override
        public HubStatusData status() {
            return new HubStatusData("prod-hub", "1.1.0", state, false, List.of(), "/d/state",
                    "/dev/sdc1", "ext4", 4L << 30, 8L << 30, "0.0.0.0:8443", List.of("sha256/AAAA"), 0L,
                    List.of(new HubFleetData("KeywordService", 41, true, "", 3, 4),
                            new HubFleetData("KeywordServices", 0, true, "", 0, 1),
                            new HubFleetData("Orders", 0, false, "its file is missing", 0)),
                    List.of());
        }

        @Override
        public HubSetupData setup(boolean confirm) {
            throw new UnsupportedOperationException();
        }

        @Override
        public HubStatusData serve() {
            throw new UnsupportedOperationException();
        }

        @Override
        public HubChangeData change(String fleet, String change) {
            if (refusal != null) {
                throw refusal;
            }
            if (changes.size() >= lostFrom) {
                throw new java.lang.reflect.UndeclaredThrowableException(new java.io.IOException("connection lost"));
            }
            changes.add(fleet + " " + change);
            FleetChange read = FleetChange.read(Json.parseObject(change));
            return new HubChangeData(fleet, saved ? 42 : 41, saved, read.request(),
                    saved ? List.of("com.acme → DEBUG (for 30m)") : List.of(),
                    saved ? List.of() : List.of("com.acme has no fleet settings in " + fleet + "."), "");
        }

        /** The fleet's settings, as {@code settings} answers them. */
        final List<org.logaperture.hub.protocol.Setting> settings = new ArrayList<>();
        RuntimeException settingsFailure;

        @Override
        public String settings(String fleet) {
            if (settingsFailure != null) {
                throw settingsFailure;
            }
            return Json.write(Map.of("revision", 41L, "settings",
                    settings.stream().map(org.logaperture.hub.protocol.Setting::toJson).toList()));
        }

        @Override
        public HubResultsData results(String fleet, long revision) {
            resultCalls++;
            if (resultsFailure != null) {
                throw resultsFailure;
            }
            List<HubNodeResultData> rows = results.size() > 1 ? results.poll() : results.peek();
            return new HubResultsData(fleet, revision, rows == null ? List.of() : rows);
        }
    }

    private static HubNodeResultData node(String name, String state, String detail, boolean connected) {
        return new HubNodeResultData(name, name + "-id", state, detail, connected, 42);
    }

    private final FakeHub hub = new FakeHub();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();

    private int run(String input, boolean interactive, String... argv) {
        HubConnection.Connector connector = (pid, name, question) -> new HubConnection(null, null, hub);
        return FleetCommand.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), interactive, connector);
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    private FleetChange sent() {
        String line = hub.changes.get(0);
        return FleetChange.read(Json.parseObject(line.substring(line.indexOf(' ') + 1)));
    }

    private static FleetChange parsed(String... argv) {
        return FleetCommand.parse(argv, "alice", "req-1").change();
    }

    @Test
    void handlerChangesAreWhatOneJvmWouldTake() {
        FleetChange set = parsed("--fleet", "k", "set", "handler", "CONSOLE", "warn", "--reason", "noisy");
        assertEquals(FleetChange.Kind.SET_HANDLER, set.kind());
        assertEquals("CONSOLE", set.handler());
        assertEquals("WARN", set.level());
        assertEquals(4 * 3_600_000L, set.forMillis(), "for 4h, as for set logger");
        assertEquals("noisy", set.reason());
        assertEquals("AUTO", parsed("--fleet", "k", "set", "handler", "FILE", "auto", "sticky").level());
        assertEquals(Setting.Tier.STICKY, parsed("--fleet", "k", "set", "handler", "FILE", "auto", "sticky").tier());

        FleetChange reset = parsed("--fleet", "k", "reset", "handler", "FILE", "--include-sticky");
        assertEquals(FleetChange.Kind.RESET_HANDLER, reset.kind());
        assertTrue(reset.includeSticky());
        assertEquals(FleetChange.Kind.RESET_HANDLERS, parsed("--fleet", "k", "reset", "handlers").kind());

        assertTrue(parsed("--fleet", "k", "set", "logger", "com.acme", "DEBUG", "--keep-handlers").keepHandlers());
        assertFalse(parsed("--fleet", "k", "set", "logger", "com.acme", "DEBUG").keepHandlers());
    }

    private static org.logaperture.control.jmx.HandlerInfoData handler(String ref) {
        return new org.logaperture.control.jmx.HandlerInfoData(ref, "INFO", false, null, null, false, null, null, null,
                null, null, null, null);
    }

    @Test
    void forceAndTheDefaultHandlersAreWhatOneJvmWouldTake() {
        FleetChange forced = parsed("--fleet", "k", "set", "logger", "com.acme", "DEBUG", "--force");
        assertTrue(forced.force());
        assertEquals(List.of("com.acme"), forced.loggerNames());
        assertThrows(CliError.class, () -> parsed("--fleet", "k", "set", "handler", "CONSOLE", "WARN", "--force"));

        FleetChange members = parsed("--fleet", "k", "set", "default-handler", "FILE", "CONSOLE", "FILE");
        assertEquals(FleetChange.Kind.SET_DEFAULT_HANDLERS, members.kind());
        assertEquals(List.of("FILE", "CONSOLE"), members.handlers(), "in the order given, each once");
        assertNull(members.tier(), "kept until reset");
        assertEquals(FleetChange.Kind.RESET_DEFAULT_HANDLERS,
                parsed("--fleet", "k", "reset", "default-handler").kind());
    }

    @Test
    void aDefaultHandlerNoNodeHasIsRefused() {
        hub.connect("shop-1", "n1");
        hub.agents.get("n1").handlerCatalog = new ArrayList<>(List.of(handler("CONSOLE"), handler("FILE"),
                handler("ALL_HANDLERS")));

        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "set", "default-handler", "FILE",
                "AUDIT", "ALL_HANDLERS"));
        assertTrue(err().contains("No node of fleet KeywordService has a handler named 'AUDIT', 'ALL_HANDLERS'. "
                + "Its handlers: CONSOLE, FILE."), err());
        assertEquals(List.of(), hub.changes);

        hub.results.add(List.of());
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "set", "default-handler", "FILE",
                "CONSOLE"));
        assertEquals(List.of("FILE", "CONSOLE"), sent().handlers());
    }

    @Test
    void aHandlerNoNodeHasIsRefusedListingTheirs() {
        hub.connect("shop-1", "n1");
        hub.connect("shop-2", "n2");
        hub.agents.get("n1").handlerCatalog = new ArrayList<>(List.of(handler("CONSOLE"), handler("FILE"),
                handler("ALL_HANDLERS")));
        hub.agents.get("n2").handlerCatalog = new ArrayList<>(List.of(handler("CONSOLE")));

        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "set", "handler", "FIEL", "DEBUG"));

        assertEquals(List.of(), hub.changes);
        assertTrue(err().contains("No node of fleet KeywordService has a handler named 'FIEL'. Its handlers: CONSOLE, "
                + "FILE (1 of 2 nodes). Nothing was changed."), err());
    }

    @Test
    void aHandlerSomeNodesHaveIsSaved() {
        hub.connect("shop-1", "n1");
        hub.connect("shop-2", "n2");
        hub.agents.get("n1").handlerCatalog = new ArrayList<>(List.of(handler("FILE")));
        hub.agents.get("n2").handlerCatalog = new ArrayList<>(List.of(handler("CONSOLE")));
        hub.results.add(List.of(node("shop-1", HubNodeResultData.APPLIED, "", true),
                node("shop-2", HubNodeResultData.PARTLY, "handler FILE: failed (no-such-handler)", true)));

        int exit = run("", false, "--fleet", "KeywordService", "set", "handler", "FILE", "DEBUG", "for", "1h");

        assertEquals(CliError.MIXED, exit, "M2: the instance without it says so, and the command exits 8");
        assertEquals(FleetChange.Kind.SET_HANDLER, sent().kind());
        assertTrue(out().contains("handler FILE: failed (no-such-handler)"), out());
    }

    @Test
    void quietingAHandlerWarnsOnceForTheFleetAboutTheLevelsItWillDrop() {
        // n2's CONSOLE follows the fleet's DEBUG; n1's is at INFO, which drops DEBUG already
        hub.connect("shop-1", "n1");
        hub.connect("shop-2", "n2");
        hub.agents.get("n1").handlerCatalog = new ArrayList<>(List.of(handler("CONSOLE")));
        hub.agents.get("n2").handlerCatalog = new ArrayList<>(List.of(new org.logaperture.control.jmx.HandlerInfoData(
                "CONSOLE", "DEBUG", false, null, null, false, null, null, null, null, null, null, null)));
        hub.settings.add(new Setting("l-1", Setting.Kind.LEVEL, "com.acme.Worker", "DEBUG", null, null, 0, false,
                Setting.Tier.STICKY, null, null, "alice", 1L));
        hub.settings.add(new Setting("l-2", Setting.Kind.LEVEL, "com.acme.Audit", "WARN", null, null, 0, false,
                Setting.Tier.STICKY, null, null, "alice", 1L));
        hub.results.add(List.of());

        run("", false, "--fleet", "KeywordService", "set", "handler", "CONSOLE", "WARN");

        assertTrue(out().contains("  com.acme → DEBUG (for 30m)\n"
                + "WARN: handler CONSOLE is now WARN and will drop DEBUG records from com.acme.Worker.\n"
                + "      To keep seeing them: logctl --fleet KeywordService set handler CONSOLE DEBUG\n"), out());
        out.reset();
        run("", false, "--fleet", "KeywordService", "set", "handler", "CONSOLE", "AUTO");
        assertFalse(out().contains("WARN:"), out());
    }

    @Test
    void aHandlerIsSavedUncheckedWhenNoNodeIsConnected() {
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "set", "handler", "FILE", "DEBUG"));
        assertEquals(1, hub.changes.size());
        assertTrue(out().contains("No node of fleet KeywordService is connected, so the name FILE wasn't checked."),
                out());
    }

    @Test
    void withJsonTheUncheckedNameIsANoteInTheDocument() {
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "set", "handler", "FILE", "DEBUG",
                "--json"));
        assertTrue(out().startsWith("{"), "nothing but the document on stdout: " + out());
        assertTrue(out().contains("so the name FILE wasn't checked."), out());
    }

    @Test
    void handlersWithoutLevelsAreRefused() {
        hub.connect("shop-1", "n1"); // Logback: no handler rows

        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "set", "handler", "CONSOLE", "WARN"));
        assertTrue(err().contains("have no level of their own"), err());
        assertEquals(List.of(), hub.changes);
    }

    @Test
    void resettingAHandlerTheFleetDoesntSetSaysHowToStopItFollowing() {
        hub.saved = false;
        hub.settings.add(new Setting("l-1", Setting.Kind.LEVEL, "com.acme", "DEBUG", null, null, 0, false,
                Setting.Tier.STICKY, null, null, "alice", 1L));

        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "reset", "handler", "CONSOLE"));
        assertTrue(out().contains("If CONSOLE follows a logger the fleet sets (com.acme), it follows until that "
                + "setting ends. To stop it now, set the logger again with --keep-handlers."), out());
    }

    @Test
    void recognisesFleetLines() {
        assertTrue(FleetCommand.isFleet(new String[] {"--fleet", "x", "set", "logger", "a", "DEBUG"}));
        assertTrue(FleetCommand.isFleet(new String[] {"list", "fleets"}));
        assertTrue(FleetCommand.isFleet(new String[] {"--hub", "h", "reset", "loggers"}));
        assertFalse(FleetCommand.isFleet(new String[] {"list", "loggers"}));
        assertFalse(FleetCommand.isFleet(new String[] {"--reason", "--fleet", "status"}), "a value, not an option");
    }

    @Test
    void theOperatorIsTheSudoUserOrThisAccount() {
        assertEquals("alice", FleetCommand.operator("alice", "hub"));
        assertEquals("hub", FleetCommand.operator(" ", "hub"));
        assertEquals("hub", FleetCommand.operator(null, "hub"));
    }

    @Test
    void aChangeIsWhatOneJvmWouldTakeWithItsDefaultsFilledIn() {
        FleetChange set = parsed("--fleet", "k", "set", "logger", "com.acme", "debug");
        assertEquals(FleetChange.Kind.SET_LEVEL, set.kind());
        assertEquals("DEBUG", set.level());
        assertEquals(Setting.Tier.FOR, set.tier());
        assertEquals(4 * 3_600_000L, set.forMillis(), "for 4h, as on one JVM");
        assertEquals("alice", set.operator());
        assertEquals("req-1", set.request());

        FleetChange drop = parsed("--fleet", "k", "add", "rule", "drop", "com.acme", "--message-contains", "retrying",
                "sticky");
        assertEquals(Setting.Kind.DROP, drop.rule());
        assertEquals("WARN", drop.below(), "--below ERROR by default: ERROR and above are spared");
        assertEquals(Boolean.TRUE, drop.sampleFull());
        assertEquals(org.logaperture.api.SampleFullPolicy.DEFAULT_INTERVAL.toMillis(), drop.sampleEveryMillis());
        assertEquals(Setting.Tier.STICKY, drop.tier());

        FleetChange trim = parsed("--fleet", "k", "add", "rule", "trim", "com.acme", "--frames", "3");
        assertEquals(3, trim.frames());
        assertNull(trim.sampleEveryMillis());

        FleetChange alter = parsed("--fleet", "k", "alter", "rule", "r-1", "--no-message-contains", "for", "1h");
        assertTrue(alter.clearMessage());
        assertEquals(3_600_000L, alter.forMillis());
        assertNull(parsed("--fleet", "k", "alter", "rule", "r-1", "--reason", "x").tier(), "no tier: kept");

        assertTrue(parsed("--fleet", "k", "reset", "logger", "com.acme", "--include-sticky").includeSticky());
    }

    @Test
    void whatAFleetCantTakeIsExit2BeforeAnythingIsSent() {
        String[][] refused = {
            {"--fleet", "k", "set", "logger", "com.acme", "DEBUG", "session"},
            {"--fleet", "k", "reset", "logger", "com.acme", "--force"},
            {"--fleet", "k", "add", "rule", "drop", "*.Worker", "--message-contains", "x"},
            {"--fleet", "k", "set", "handler", "CONSOLE", "DEBUG", "session"},
            {"--fleet", "k", "set", "logger", "com.acme", "DEBUG", "--keep-handlers", "--to-native"},
            {"--fleet", "k", "reset", "loggers", "--keep-handlers"},
            {"--fleet", "k", "apply", "recipe", "x"},
            {"--fleet", "k", "list", "recipes"},
            {"--fleet", "k", "list"},
            {"--fleet", "k", "status", "--wait", "5s"},
            {"--fleet", "k", "--node", "n-1", "reset", "loggers"},
            {"--fleet", "k", "reset", "logger", "com.acme", "--to-native"},
            {"--fleet", "k", "add", "rule", "drop", "com.acme"},
            {"--fleet", "k", "set", "logger", "com.acme", "DEBUG", "--target", "k8s:x/deploy/y"},
            {"--fleet", "bad name", "reset", "loggers"},
        };
        for (String[] argv : refused) {
            out.reset();
            err.reset();
            assertEquals(CliError.USAGE, run("", false, argv), String.join(" ", argv));
        }
        assertEquals(List.of(), hub.changes);
        run("", false, "--fleet", "k", "apply", "recipe", "x");
        assertTrue(err().contains("isn't available on managed nodes"), err());
        err.reset();
        run("", false, "--fleet", "k", "reset", "logger", "com.acme", "--to-native");
        assertTrue(err().contains("it lasts until the JVM restarts, and a fleet's settings outlive restarts"), err());
        err.reset();
        run("", false, "--fleet", "k", "list", "recipes");
        assertTrue(err().contains("Reads with --fleet: 'status', 'list loggers'"), "the reads are named too: " + err());
    }

    @Test
    void aSavedChangeShowsEveryNode() {
        hub.results.add(List.of(node("keyword-2kq4z", HubNodeResultData.APPLIED, "", true),
                node("keyword-x7p3m", HubNodeResultData.PARTLY, "rule r-8f2a: unsupported (rules-unsupported)", true),
                node("keyword-zz91a", HubNodeResultData.OUT_OF_DATE, "disconnected 4m ago", false)));
        int code = run("", false, "--fleet", "keywordservice", "set", "logger", "com.acme", "DEBUG", "for", "30m",
                "--reason", "incident 4412");
        assertEquals(CliError.MIXED, code, "C7: saved, but a node didn't apply it");
        assertTrue(hub.changes.get(0).startsWith("KeywordService "), "the hub's spelling");
        assertEquals("incident 4412", sent().reason());
        assertEquals("""
                Fleet KeywordService, revision 42 (saved).
                  com.acme → DEBUG (for 30m)
                NODE           STATE        DETAIL
                keyword-2kq4z  applied
                keyword-x7p3m  partly       rule r-8f2a: unsupported (rules-unsupported)
                keyword-zz91a  out of date  disconnected 4m ago
                1 of 2 connected nodes applied it. 1 node disconnected.
                The change is saved: the nodes that didn't apply it say why above.
                """, out());
    }

    @Test
    void aSharedNameIsShownWithItsId() {
        // #463: on App Service the name is the worker's id, so a restarted instance and its replacement share it.
        hub.results.add(List.of(new HubNodeResultData("ecc65c11", "81fbf60e", HubNodeResultData.APPLIED, "", true, 42),
                new HubNodeResultData("ecc65c11", "0a2db12d", HubNodeResultData.OUT_OF_DATE, "disconnected 6s ago",
                        false, 41),
                node("keyword-2kq4z", HubNodeResultData.APPLIED, "", true)));
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "set", "logger", "com.acme", "DEBUG"));
        assertTrue(out().contains("""
                NODE                 STATE        DETAIL
                ecc65c11 (81fbf60e)  applied
                ecc65c11 (0a2db12d)  out of date  disconnected 6s ago
                keyword-2kq4z        applied
                """), "a shared name gets its id, a unique one doesn't: " + out());
    }

    @Test
    void itWaitsForTheConnectedNodes() {
        hub.results.add(List.of(node("a", HubNodeResultData.OUT_OF_DATE, "on revision 41", true)));
        hub.results.add(List.of(node("a", HubNodeResultData.APPLIED, "", true)));
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "reset", "loggers", "--wait", "5s"));
        assertEquals(2, hub.resultCalls);
        assertTrue(out().endsWith("1 of 1 connected node applied it.\n"), out());
    }

    @Test
    void itStopsWaitingWhenWaitEnds() {
        hub.results.add(List.of(node("a", HubNodeResultData.OUT_OF_DATE, "on revision 41", true)));
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "reset", "loggers", "--wait", "0s"));
        assertTrue(out().contains("a     out of date  on revision 41"), out());
    }

    @Test
    void noConnectedNodesIsStillSaved() {
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "reset", "loggers"));
        assertTrue(out().contains("No node of the fleet is connected"), out());
    }

    @Test
    void aChangeThatChangesNothingSaysSo() {
        hub.saved = false;
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "reset", "logger", "com.acme"));
        assertEquals("""
                Fleet KeywordService, revision 41: nothing to change.
                com.acme has no fleet settings in KeywordService.
                """, out());
    }

    @Test
    void jsonIsOneDocument() {
        hub.results.add(List.of(node("a", HubNodeResultData.APPLIED, "", true)));
        assertEquals(CliError.OK, run("", false, "--json", "--fleet", "KeywordService", "reset", "loggers"));
        Map<String, Object> doc = Json.parseObject(out());
        assertEquals("KeywordService", doc.get("fleet"));
        assertEquals(42L, doc.get("revision"));
        assertEquals(true, doc.get("saved"));
        assertEquals(sent().request(), doc.get("request"));
        List<Object> nodes = Json.list(doc, "nodes");
        assertEquals("applied", Json.asObject(nodes.get(0), "node").get("state"));
    }

    @Test
    void anUnknownFleetIsExit2WithSimilarNames() {
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordServis", "reset", "loggers"));
        assertEquals("Hub prod-hub has no fleet KeywordServis. Did you mean KeywordService or KeywordServices?\n",
                err());
        err.reset();
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordSrevice", "reset", "loggers"));
        assertEquals("Hub prod-hub has no fleet KeywordSrevice. Did you mean KeywordService?\n",
                err());
        err.reset();
        run("", false, "--fleet", "billing", "reset", "loggers");
        assertTrue(err().contains("Its fleets: KeywordService, KeywordServices, Orders."), err());
        assertEquals(List.of(), hub.changes);
    }

    @Test
    void withoutFleetAScriptIsToldAndATerminalIsAsked() {
        assertEquals(CliError.USAGE, run("", false, "--hub", "prod-hub", "reset", "loggers"));
        assertTrue(err().contains("Name the fleet to change with --fleet <name>"), err());
        assertEquals(CliError.USAGE, run("", true, "--yes", "--hub", "prod-hub", "reset", "loggers"),
                "--yes: nothing is asked");

        err.reset();
        assertEquals(CliError.OK, run("x\n1\n", true, "--hub", "prod-hub", "reset", "loggers"));
        assertTrue(err().contains("Fleets KeywordService and KeywordServices have similar names"), err());
        assertTrue(err().contains("'x' isn't in the list."), err());
        assertTrue(err().contains("Using fleet KeywordService"), err());
        assertTrue(hub.changes.get(0).startsWith("KeywordService "));
    }

    @Test
    void refusalsKeepTheirExitCodes() {
        hub.refusal = new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub is in maintenance.");
        assertEquals(CliError.UNAVAILABLE, run("", false, "--fleet", "KeywordService", "reset", "loggers"));
        hub.refusal = new HubRefusedException(HubRefusedException.NOT_CONFIRMED, "Not confirmed: …");
        assertEquals(CliError.NOT_CONFIRMED, run("", false, "--fleet", "KeywordService", "reset", "loggers"));
        hub.refusal = new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "Fleet has no rule r-9.");
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "reset", "rule", "r-9"));
    }

    @Test
    void inMaintenanceAFleetCommandIsExit9_notAMissingFleet() {
        hub.state = HubStatusData.MAINTENANCE;
        assertEquals(CliError.UNAVAILABLE, run("", false, "--fleet", "Nope", "reset", "loggers"));
        assertTrue(err().contains("Hub prod-hub is in maintenance"), err());
        assertEquals(CliError.UNAVAILABLE, run("", false, "--fleet", "KeywordService", "status"));
        assertEquals(CliError.OK, run("", false, "list", "fleets"));
        assertTrue(out().startsWith("Hub prod-hub is in maintenance, not answering nodes"), out());
    }

    @Test
    void listFleetsWarnsAboutSimilarNames() {
        assertEquals(CliError.OK, run("", false, "list", "fleets"));
        assertEquals("""
                FLEET            REVISION  SETTINGS  NODES  STATE
                KeywordService   41        3         4      available
                KeywordServices  0         0         1      available
                Orders           -         0         0      unavailable: its file is missing
                Fleets KeywordService and KeywordServices have similar names: if they were meant to be one fleet, \
                a node's --hub address names the wrong one.
                """, out());
        out.reset();
        assertEquals(CliError.OK, run("", false, "list", "fleets", "--json"));
        Map<String, Object> doc = Json.parseObject(out());
        assertEquals("prod-hub", doc.get("hub"));
        assertEquals(3, Json.list(doc, "fleets").size());
        assertEquals(1, Json.list(doc, "warnings").size());
    }

    @Test
    void textTheHubWouldRefuseIsExit2NotACrash() {
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "reset", "rule", "r".repeat(70)));
        assertTrue(err().startsWith("The rule id is longer than"), err());
        err.reset();
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "set", "logger", "com.acme",
                "DEBUG", "--reason", "a\tb"));
        assertTrue(err().contains("control character"), err());
        assertEquals(List.of(), hub.changes);
    }

    @Test
    void aBareVerbAsksForWhatToChange() {
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "set"));
        assertTrue(err().startsWith("'set' needs what to change. With --fleet: 'set logger'"), err());
    }

    @Test
    void aSavedChangeIsNeverReportedAsNothingChanged() {
        hub.resultsFailure = new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub is stopping.");
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "reset", "loggers"),
                "not 9, which says nothing changed");
        assertEquals("""
                Fleet KeywordService, revision 42 (saved).
                  com.acme → DEBUG (for 30m)
                The change is saved, but the hub couldn't say how the nodes stand: The hub is stopping.
                """, out());
    }

    // ---- reads (slice 4)

    /** What {@code command} prints against {@code agent} directly, as on one JVM. */
    private static String direct(Command command, LevelControlMXBean agent) {
        ByteArrayOutputStream text = new ByteArrayOutputStream();
        command.run(agent, new PrintStream(text, true, StandardCharsets.UTF_8), System.err,
                java.io.InputStream.nullInputStream(), false);
        return text.toString(StandardCharsets.UTF_8);
    }

    private void twoNodes() {
        hub.connect("orders-a", "id-a");
        hub.connect("orders-b", "id-b");
        hub.agents.get("id-a").loggers = new ArrayList<>(List.of(
                new LoggerInfoData("com.acme", "DEBUG", "INFO", true, "hub", null, "FOR", "2026-12-05T10:00:00Z")));
        hub.agents.get("id-b").findings = new ArrayList<>(List.of(new DoctorFindingData("hub.settings", "WARNING",
                "hub prod-hub", "1 of 2 fleet settings isn't applied.", "r-1: failed (invalid)", null, null)));
    }

    @Test
    void aReadShowsEachNodeAsOneJvmWouldShowIt() {
        twoNodes();
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "status"), err());
        // as on one JVM, storm detection included (doc/specs/hub-more-commands.md M11)
        String expectedA = direct(Commands.status(false), hub.agents.get("id-a"));
        String expectedB = direct(Commands.status(false), hub.agents.get("id-b"));
        assertEquals("=== orders-a ===\n" + expectedA + "\n=== orders-b ===\n" + expectedB + "\n2 of 2 nodes done.\n",
                out());
        assertTrue(expectedA.contains("com.acme"), expectedA);
        assertTrue(expectedA.contains("Storm detection: enabled"), expectedA);
    }

    @Test
    void stormsThroughTheHubSayWhereInTheCodeAndThatTheTextIsLeftOut() {
        twoNodes();
        // as a node answers through the hub (HubEngine.withoutText): no message, no sample
        hub.agents.get("id-a").stormReport = new org.logaperture.control.jmx.StormReportData(List.of(
                new org.logaperture.control.jmx.StormData("com.acme.Svc", "ERROR", "java.io.IOException", null,
                        List.of("com.acme.Svc.save(Svc.java:42)", "com.acme.Svc.run(Svc.java:17)"), "ONGOING",
                        java.time.Instant.now().minusSeconds(120).toString(), java.time.Instant.now().toString(), null,
                        5_000, null, 0, "system")), 1, 1, null, 0, true, null);

        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "storms"), err());

        assertTrue(out().contains("[ONGOING]  com.acme.Svc  java.io.IOException  ERROR\n"
                + "           at com.acme.Svc.save(Svc.java:42)\n"
                + "           at com.acme.Svc.run(Svc.java:17)\n"), out());
        assertFalse(out().contains("null"), out());
        assertTrue(out().contains("Message text and samples are left out: they don't go through the hub."), out());
        assertTrue(out().contains("=== orders-b ===\nNo log storms detected.\n"), out());

        out.reset();
        hub.agents.get("id-b").stormReport = new org.logaperture.control.jmx.StormReportData(new ArrayList<>(), 0, 0,
                null, 0, false, null);
        run("", false, "--fleet", "KeywordService", "--node", "orders-b", "storms");
        assertTrue(out().contains("Storm detection is disabled. Enable it with 'logctl --fleet KeywordService enable "
                + "storms'.\n"), out());
    }

    @Test
    void stormDetectionIsAFleetSettingForFourHoursUnlessSaidOtherwise() {
        FleetChange enable = parsed("--fleet", "k", "enable", "storms", "--reason", "incident 7");
        assertEquals(FleetChange.Kind.ENABLE_STORMS, enable.kind());
        assertEquals(Setting.Tier.FOR, enable.tier());
        assertEquals(14_400_000L, enable.forMillis());
        assertEquals("incident 7", enable.reason());
        FleetChange disable = parsed("--fleet", "k", "disable", "storms", "sticky");
        assertEquals(FleetChange.Kind.DISABLE_STORMS, disable.kind());
        assertEquals(Setting.Tier.STICKY, disable.tier());
        assertThrows(CliError.class, () -> parsed("--fleet", "k", "enable", "storms", "session"));
    }

    @Test
    void anExportComesFromOneNodeNamedOrPicked() {
        twoNodes();
        hub.agents.get("id-a").exportVendorDefaultsResult = "schemaVersion: 1\nloggers:\n  - name: com.acme\n";

        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "export", "vendor-defaults"));
        assertTrue(err().contains("name it with --node. Fleet KeywordService has orders-a, orders-b."), err());

        out.reset();
        err.reset();
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "--node", "orders-a", "export",
                "vendor-defaults"), err());
        assertEquals("schemaVersion: 1\nloggers:\n  - name: com.acme\n", out(), "the file, as on one JVM");
        assertTrue(err().contains("The fleet's sticky settings are in it"), err());
        assertEquals(0, hub.agents.get("id-b").exportVendorDefaultsCalls);
    }

    @Test
    void readsTakeTheirOptionsAndJsonIsOneDocument() {
        twoNodes();
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "top", "--limit", "5", "--json"));
        assertEquals(List.of(5), hub.agents.get("id-a").topLoggersLimits);
        Map<String, Object> document = Json.parseObject(out().strip());
        assertEquals("KeywordService", document.get("fleet"));
        List<Object> instances = Json.list(document, "instances");
        assertEquals(2, instances.size());
        Map<String, Object> first = Json.asObject(instances.get(0), "instance");
        assertEquals("orders-a", first.get("instance"));
        assertEquals("id-a", first.get("node"));
        assertEquals(0L, first.get("exitCode"));
        assertTrue(first.get("result") instanceof Map<?, ?>, String.valueOf(first));
        assertEquals(2L, document.get("succeeded"));

        out.reset();
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "list", "loggers", "com.acme*"));
        assertEquals(List.of("com.acme*"), hub.agents.get("id-a").listLoggersFilters);
    }

    @Test
    void doctorShowsTheNodesOwnFindings() {
        twoNodes();
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "doctor", "--node", "orders-b"));
        assertTrue(out().startsWith("=== orders-b ===\n"), out());
        assertTrue(out().contains("1 of 2 fleet settings isn't applied."), out());
        assertTrue(out().endsWith("1 of 1 node done.\n"), out());
        assertFalse(hub.reads.stream().anyMatch(read -> read.startsWith("id-a")), "--node reads one node");
    }

    @Test
    void nodeNamesOneNodeByNameOrId() {
        twoNodes();
        hub.connect("orders-a", "id-c");
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "env", "--node", "orders-a"));
        assertTrue(err().contains("Several nodes of fleet KeywordService are named orders-a. Give one's id with "
                + "--node: id-a, id-c."), err());
        err.reset();
        assertEquals(CliError.OK, run("", false, "--fleet", "KeywordService", "env", "--node", "id-c"));
        assertTrue(out().startsWith("=== orders-a (id-c) ===\n"), "a shared name is shown with its id:\n" + out());
        err.reset();
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "env", "--node", "nope"));
        assertTrue(err().contains("has no connected node named nope. Connected: orders-a, orders-b."), err());
    }

    @Test
    void aNodeThatDoesntAnswerIsShownAsFailedAndTheOthersStillAre() {
        twoNodes();
        hub.silent.add("id-b");
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "env"));
        assertTrue(out().contains("=== orders-b ===\nFAILED: The node didn't answer within 10s.\n"), out());
        assertTrue(out().endsWith("1 of 2 nodes done, 1 failed.\n"), out());
    }

    @Test
    void anOperationThatFailsOnTheNodeIsThatNodesFailure() {
        twoNodes();
        hub.agents.get("id-a").throwOnNextCall = new IllegalStateException("no logging context yet");
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "env"));
        assertTrue(out().contains("FAILED (exit 1): logctl: no logging context yet"), out());
    }

    @Test
    void anOlderNodeIsToldApartAndNoNodeIsExit3() {
        hub.nodes.add(new HubNodeData("orders-old", "id-old", "1.1.0-alpha.2", false));
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "status"),
                "a node that never answered has no exit code of its own (E9):\n" + out());
        assertTrue(out().contains("FAILED: this node runs LogAperture 1.1.0-alpha.2, which doesn't answer reads "
                + "through the hub."), out());
        hub.nodes.clear();
        err.reset();
        assertEquals(CliError.NO_JVM, run("", false, "--fleet", "KeywordService", "status"));
        assertEquals("No node of fleet KeywordService is connected to the hub.\n", err());
    }

    @Test
    void aNodesFailureExitsAsItWouldOnOneJvm() {
        twoNodes();
        hub.agents.get("id-a").invalidFilters.add("com.[bad");
        hub.agents.get("id-b").invalidFilters.add("com.[bad");
        assertEquals(CliError.USAGE, run("", false, "--fleet", "KeywordService", "list", "loggers", "com.[bad"),
                "a bad filter is a usage error on every node, so exit 2 (E9):\n" + out());
        assertTrue(out().contains("FAILED (exit 2): logctl: invalid filter 'com.[bad'"), out());

        out.reset();
        hub.agents.get("id-a").throwOnNextCall = new org.logaperture.core.CapabilityDeniedException(
                org.logaperture.core.Capability.values()[0]);
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "env"));
        assertTrue(out().contains("FAILED (exit 6): Refused: this JVM's policy does not grant "), out());
    }

    @Test
    void aNodeThatStopsAnsweringPartwayIsFailedNotHalfShown() {
        twoNodes();
        hub.answersBeforeSilence.put("id-a", 1); // top's own call works; the handler census then gets no answer
        assertEquals(CliError.MIXED, run("", false, "--fleet", "KeywordService", "top"));
        assertTrue(out().startsWith("=== orders-a ===\nFAILED: The node didn't answer within 10s.\n"), out());
        assertEquals(1, hub.reads.stream().filter(read -> read.startsWith("id-a ")).count() - 1,
                "no second wait after the first unanswered call: " + hub.reads);
    }
}
