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
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubNodeResultData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubResultsData;
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;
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
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code logctl --fleet} and {@code logctl list fleets} against a fake hub (doc/specs/hub.md, #3, #7, #17, C7, C17). */
class FleetCommandTest {

    /** A hub with three fleets that records changes and answers results from a queue. */
    private static final class FakeHub implements HubControlMXBean {
        final List<String> changes = new ArrayList<>();
        final Deque<List<HubNodeResultData>> results = new ArrayDeque<>();
        boolean saved = true;
        RuntimeException refusal;
        RuntimeException resultsFailure;
        int resultCalls;

        @Override
        public HubStatusData status() {
            return new HubStatusData("prod-hub", "1.1.0", HubStatusData.SERVING, false, List.of(), "/d/state",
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
            changes.add(fleet + " " + change);
            FleetChange read = FleetChange.read(Json.parseObject(change));
            return new HubChangeData(fleet, saved ? 42 : 41, saved, read.request(),
                    saved ? List.of("com.acme → DEBUG (for 30m)") : List.of(),
                    saved ? List.of() : List.of("com.acme has no fleet settings in " + fleet + "."), "");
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
            {"--fleet", "k", "set", "logger", "*.Worker", "DEBUG"},
            {"--fleet", "k", "set", "logger", "com.acme", "DEBUG", "--force"},
            {"--fleet", "k", "set", "handler", "CONSOLE", "DEBUG"},
            {"--fleet", "k", "apply", "recipe", "x"},
            {"--fleet", "k", "status"},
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
        run("", false, "--fleet", "k", "set", "handler", "CONSOLE", "DEBUG");
        assertTrue(err().contains("isn't available on managed nodes"), err());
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
    void listFleetsWarnsAboutSimilarNames() {
        assertEquals(CliError.OK, run("", false, "list", "fleets"));
        assertEquals("""
                FLEET            REVISION  SETTINGS  NODES  STATE
                KeywordService   41        3         4
                KeywordServices  0         0         1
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
}
