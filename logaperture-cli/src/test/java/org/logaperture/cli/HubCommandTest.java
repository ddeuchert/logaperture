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
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubProblemData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubRepairData;
import org.logaperture.hub.control.HubRepairItemData;
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;
import org.logaperture.hub.protocol.Json;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code logctl hub status|setup|serve} against a fake hub (doc/specs/hub.md "Administration", C7, C8, C15). */
class HubCommandTest {

    /** A hub that records calls and answers from fields a test sets. */
    private static final class FakeHub implements HubControlMXBean {
        @Override
        public List<org.logaperture.hub.control.HubNodeData> nodes(String fleet) {
            throw new UnsupportedOperationException();
        }

        @Override
        public String read(String fleet, String node, String read) {
            throw new UnsupportedOperationException();
        }

        final List<String> calls = new ArrayList<>();
        String state = HubStatusData.MAINTENANCE;
        RuntimeException setupFailure;
        RuntimeException serveFailure;

        @Override
        public HubStatusData status() {
            calls.add("status");
            return new HubStatusData("prod-hub", "1.1.0", state, false,
                    state.equals(HubStatusData.SERVING) ? List.of()
                            : List.of(new HubProblemData("not-set-up", "The storage folder /d/state is not set up.",
                                    "Check that the right disk is mounted, then run: logctl hub setup")),
                    "/d/state", "/dev/sdc1", "ext4", 4L << 30, 8L << 30, "0.0.0.0:8443", List.of("sha256/AAAA"),
                    0L, List.of(new HubFleetData("KeywordService", 42, true, "", 3, 5),
                            new HubFleetData("SMTPService", 0, false, "its file is missing", 0)),
                    List.of());
        }

        @Override
        public HubSetupData setup(boolean confirm) {
            calls.add("setup " + confirm);
            if (confirm && setupFailure != null) {
                throw setupFailure;
            }
            return new HubSetupData(confirm, "/d/state", "/dev/sdc1", "ext4", 4L << 30, "Setting up gives this hub "
                    + "empty storage. If this folder should already hold the hub's state, the right disk is "
                    + "probably not mounted.");
        }

        @Override
        public HubStatusData serve() {
            calls.add("serve");
            if (serveFailure != null) {
                throw serveFailure;
            }
            state = HubStatusData.SERVING;
            return status();
        }

        @Override
        public org.logaperture.hub.control.HubChangeData change(String fleet, String change) {
            throw new UnsupportedOperationException("not a hub command");
        }

        @Override
        public String settings(String fleet) {
            throw new UnsupportedOperationException("not a hub command");
        }

        @Override
        public org.logaperture.hub.control.HubResultsData results(String fleet, long revision) {
            throw new UnsupportedOperationException("not a hub command");
        }

        /** What a repair's preview and its result hold. */
        List<HubRepairItemData> items = List.of(new HubRepairItemData("Orders", "add-setting",
                "level DEBUG on com.acme (sticky)"), new HubRepairItemData("Billing", "unchanged",
                        "the same 1 setting as the backup"));
        boolean waiting = true;
        /** Whether a repair leaves the hub in maintenance with a problem still to mend. */
        boolean maintenance;

        private HubRepairData repair(String call, boolean confirm) {
            calls.add(call + " " + confirm);
            List<HubRepairItemData> shown = new ArrayList<>(items);
            if (confirm) {
                shown.add(new HubRepairItemData("Orders", "kept-copy", "/d/state/fleets/orders.json.damaged-1"));
                shown.add(new HubRepairItemData("Orders", "saved", "revision 7"));
            }
            return new HubRepairData(confirm, confirm && waiting, confirm && !waiting && !maintenance, shown, List.of("The backup was made by hub old."));
        }

        @Override
        public String backup() {
            calls.add("backup");
            return "{\"format\":1,\"kind\":\"logaperture-hub-backup\",\"fleets\":[{\"fleet\":\"Orders\"},"
                    + "{\"fleet\":\"Billing\",\"unavailable\":\"its file is missing\"}]}\n";
        }

        @Override
        public HubRepairData compare(String backup) {
            return repair("compare " + backup.strip(), false);
        }

        @Override
        public HubRepairData restore(String backup, String fleet, boolean confirm, String operator, String reason) {
            return repair("restore " + fleet + " " + reason, confirm);
        }

        @Override
        public HubRepairData rebuildList(List<String> missing, boolean confirm, String operator) {
            return repair("rebuild-list " + missing, confirm);
        }

        @Override
        public HubRepairData startEmpty(String fleet, boolean confirm, String operator, String reason) {
            return repair("start-empty " + fleet, confirm);
        }

        @Override
        public HubRepairData deleteFleet(String fleet, boolean confirm, String operator, String reason) {
            return repair("delete-fleet " + fleet, confirm);
        }
    }

    private final FakeHub hub = new FakeHub();
    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final ByteArrayOutputStream err = new ByteArrayOutputStream();
    private final List<String> connections = new ArrayList<>();

    private int run(String input, boolean interactive, String... argv) {
        HubConnection.Connector connector = (pid, name, question) -> {
            connections.add(pid + " " + name);
            return new HubConnection(null, null, hub);
        };
        return HubCommand.run(argv, new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8),
                new ByteArrayInputStream(input.getBytes(StandardCharsets.UTF_8)), interactive, connector);
    }

    private String out() {
        return out.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return err.toString(StandardCharsets.UTF_8);
    }

    @Test
    void recognisesHubCommandsOnly() {
        assertTrue(HubCommand.isHub(new String[] {"hub", "status"}));
        assertTrue(HubCommand.isHub(new String[] {"--pid", "12", "hub", "status"}));
        assertTrue(HubCommand.isHub(new String[] {"--hub", "x", "hub", "serve"}));
        assertFalse(HubCommand.isHub(new String[] {"status"}));
        assertFalse(HubCommand.isHub(new String[] {"set", "logger", "hub", "DEBUG"}));
        assertFalse(HubCommand.isHub(new String[] {"--reason", "hub", "status"}));
    }

    @Test
    void statusShowsWhyItIsntServingAndTheFleets() {
        assertEquals(0, run("", false, "hub", "status", "--hub", "prod-hub"));
        String text = out();
        assertTrue(text.startsWith("Hub prod-hub 1.1.0: maintenance, not answering nodes\n"), text);
        assertTrue(text.contains("Key pin: sha256/AAAA"), text);
        assertTrue(text.contains("Storage: /d/state on /dev/sdc1 (ext4)"), text);
        assertTrue(text.contains("Why it isn't serving:\n  The storage folder /d/state is not set up.\n"), text);
        assertTrue(text.matches("(?s).*KeywordService\\s+5\\s+42\\s+3\\s+available.*"), text);
        assertTrue(text.contains("UNAVAILABLE: its file is missing"), text);
        assertEquals(List.of("null prod-hub"), connections);
    }

    @Test
    void statusAsJson() {
        assertEquals(0, run("", false, "hub", "status", "--json"));
        Map<String, Object> status = Json.parseObject(out().strip());
        assertEquals("maintenance", status.get("state"));
        assertEquals("not-set-up", Json.asObject(Json.list(status, "problems").get(0), "problem").get("code"));
        assertEquals("/dev/sdc1", Json.object(status, "storage").get("device"));
        assertEquals(2, Json.list(status, "fleets").size());
    }

    @Test
    void setupWithoutATerminalNeedsYes() {
        assertEquals(CliError.USAGE, run("", false, "hub", "setup"));
        assertEquals(List.of("setup false"), hub.calls);
        assertTrue(err().contains("needs --yes"), err());
        assertTrue(out().contains("on /dev/sdc1 (ext4)"), "the disk is shown before anything is asked");
    }

    @Test
    void setupAsksOnATerminal() {
        assertEquals(0, run("n\n", true, "hub", "setup"));
        assertEquals(List.of("setup false"), hub.calls);
        assertTrue(out().contains("Not set up."));

        hub.calls.clear();
        assertEquals(0, run("y\n", true, "hub", "setup"));
        assertEquals(List.of("setup false", "setup true"), hub.calls);
        assertTrue(out().contains("logctl hub serve"), out());
    }

    @Test
    void endOfInputAtTheQuestionIsNotAnError() {
        assertEquals(0, run("", true, "hub", "setup"));
        assertEquals(List.of("setup false"), hub.calls);
        assertTrue(out().contains("Not set up."), out());
        assertEquals("", err());
    }

    @Test
    void setupWithYesDoesNotAsk() {
        assertEquals(0, run("", true, "hub", "setup", "--yes"));
        assertEquals(List.of("setup false", "setup true"), hub.calls);
    }

    @Test
    void refusalsMapToExitCodes() {
        hub.serveFailure = new HubRefusedException(HubRefusedException.UNAVAILABLE, "The hub can't serve yet:\nx");
        assertEquals(CliError.UNAVAILABLE, run("", false, "hub", "serve"));
        assertTrue(err().contains("can't serve yet"));

        hub.serveFailure = new HubRefusedException(HubRefusedException.NOT_APPLICABLE, "already serving");
        assertEquals(CliError.USAGE, run("", false, "hub", "serve"));

        hub.setupFailure = new HubRefusedException(HubRefusedException.NOT_CONFIRMED, "Not confirmed: restarting");
        assertEquals(CliError.NOT_CONFIRMED, run("", false, "hub", "setup", "--yes"));

        hub.setupFailure = new java.lang.reflect.UndeclaredThrowableException(new java.io.IOException("closed"));
        assertEquals(CliError.NOT_CONFIRMED, run("", false, "hub", "setup", "--yes"));
        assertTrue(err().contains("connection to the hub was lost"), err());
    }

    @Test
    void serveReportsTheFleets() {
        assertEquals(0, run("", false, "hub", "serve"));
        assertTrue(out().contains("Hub prod-hub is serving 2 fleets."), out());
    }

    @Test
    void usageErrors() {
        assertEquals(CliError.USAGE, run("", false, "hub"));
        assertEquals(CliError.USAGE, run("", false, "hub", "restart"));
        assertEquals(CliError.USAGE, run("", false, "hub", "status", "--pid", "x"));
        assertEquals(CliError.USAGE, run("", false, "hub", "status", "--frobnicate"));
        assertTrue(err().contains("logctl hub status|setup|serve"), err());
        assertTrue(err().contains("logctl hub backup|compare|restore"), err());
        assertEquals(List.of(), connections);
        assertEquals(0, run("", false, "hub", "--help"));
        assertTrue(out().contains("logctl hub — Look after the LogAperture Hub"), out());
    }

    @Test
    void discoveryPicksByNameAndAsksOnlyWhenItMay() {
        HubDiscovery.Hubs two = () -> List.of(new HubDiscovery.Found(100, "blue", "1.1.0"),
                new HubDiscovery.Found(200, "Green", "1.1.0"));
        assertEquals(200, HubDiscovery.resolve(null, "green", null, two));
        assertEquals(7, HubDiscovery.resolve(7L, "green", null, two));
        CliError several = org.junit.jupiter.api.Assertions.assertThrows(CliError.class,
                () -> HubDiscovery.resolve(null, null, null, two));
        assertEquals(CliError.AMBIGUOUS, several.exitCode());
        assertTrue(several.getMessage().contains("--hub <name>"));
        CliError unknown = org.junit.jupiter.api.Assertions.assertThrows(CliError.class,
                () -> HubDiscovery.resolve(null, "red", null, two));
        assertEquals(CliError.NO_JVM, unknown.exitCode());
        assertTrue(unknown.getMessage().contains("running: blue, Green"), unknown.getMessage());
        assertEquals(CliError.NO_JVM, org.junit.jupiter.api.Assertions.assertThrows(CliError.class,
                () -> HubDiscovery.resolve(null, null, null, List::of)).exitCode());

        ByteArrayOutputStream asked = new ByteArrayOutputStream();
        Prompter question = new Prompter(new ByteArrayInputStream("9\ngreen\n".getBytes(StandardCharsets.UTF_8)),
                new PrintStream(asked, true, StandardCharsets.UTF_8));
        assertEquals(200, HubDiscovery.resolve(null, null, question, two));
        assertTrue(asked.toString(StandardCharsets.UTF_8).contains("'9' isn't in the list."));
    }

    // --- backup and repair (doc/specs/hub.md "Administration", slice 6) ---------------------------------------------

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path temp;

    @Test
    void backupWritesItsFile_andNeverReplacesOne() throws Exception {
        java.nio.file.Path file = temp.resolve("hub.backup");
        assertEquals(0, run("", false, "hub", "backup", "--out", file.toString()));
        assertTrue(java.nio.file.Files.readString(file).contains("logaperture-hub-backup"));
        assertTrue(out().startsWith("Backup of 2 fleets written to " + file), out());
        assertTrue(out().contains("1 of them is unavailable"), out());
        assertTrue(out().contains("(131 bytes)"), out());
        assertEquals("1.5 KB", HubCommand.size(1536));

        assertEquals(CliError.USAGE, run("", false, "hub", "backup", "--out", file.toString()));
        assertTrue(err().contains("never replaces a file"), err());
        assertEquals(CliError.USAGE, run("", false, "hub", "backup"));
    }

    @Test
    void compareOnlyShows() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.writeString(temp.resolve("b"), "BACKUP");
        assertEquals(0, run("", true, "hub", "compare", file.toString()));
        assertEquals(List.of("compare BACKUP false"), hub.calls);
        assertTrue(out().startsWith("""
                Fleet Orders:
                  + level DEBUG on com.acme (sticky)
                Fleet Billing:
                  the same 1 setting as the backup
                """), out());
        assertTrue(out().contains("Warning: The backup was made by hub old."), out());
    }

    @Test
    void restoreShowsAsksAndApplies() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.writeString(temp.resolve("b"), "BACKUP");
        assertEquals(0, run("n\n", true, "hub", "restore", file.toString()));
        assertEquals(List.of("restore   false"), hub.calls);
        assertTrue(out().contains("Nothing changed."), out());

        hub.calls.clear();
        assertEquals(0, run("y\n", true, "hub", "restore", file.toString(), "--fleet", "Orders", "--reason", "r"));
        assertEquals(List.of("restore Orders r false", "restore Orders r true"), hub.calls);
        assertTrue(out().contains("Fleet Orders's old file is kept as /d/state/fleets/orders.json.damaged-1"), out());
        assertTrue(out().contains("Fleet Orders saved as revision 7.\n"), out());
        assertTrue(out().endsWith("Done. The hub answers nodes again once you run: logctl hub serve\n"), out());

        assertEquals(CliError.USAGE, run("", false, "hub", "restore", file.toString()));
        assertTrue(err().contains("needs --yes, or a terminal"), err());
        assertEquals(CliError.USAGE, run("", false, "hub", "restore", temp.resolve("none").toString(), "--yes"));
        assertTrue(err().contains("Can't read the backup"), err());
    }

    @Test
    void onlyAServingHubSendsARepairToItsNodes() throws Exception {
        java.nio.file.Path file = java.nio.file.Files.writeString(temp.resolve("b"), "BACKUP");
        hub.waiting = false;
        assertEquals(0, run("", false, "hub", "restore", file.toString(), "--yes"));
        assertTrue(out().contains("Fleet Orders saved as revision 7; its connected nodes take it now.\n"), out());
        assertTrue(out().endsWith("Done.\n"), out());

        hub.maintenance = true;
        out.reset();
        assertEquals(0, run("", false, "hub", "restore", file.toString(), "--yes"));
        assertTrue(out().contains("Fleet Orders saved as revision 7.\n"), out());
        assertTrue(out().endsWith("Done. The hub is still in maintenance: see logctl hub status\n"), out());
    }

    @Test
    void nothingToDoIsNotAsked() throws Exception {
        hub.items = List.of(new HubRepairItemData("Billing", "unchanged", "the same 1 setting as the backup"));
        java.nio.file.Path file = java.nio.file.Files.writeString(temp.resolve("b"), "BACKUP");
        assertEquals(0, run("", true, "hub", "restore", file.toString()));
        assertEquals(List.of("restore   false"), hub.calls);
        assertTrue(out().endsWith("Nothing to do: the hub already has this.\n"), out());
    }

    @Test
    void writingTheListAloneIsSomethingToDo() throws Exception {
        hub.items = List.of(new HubRepairItemData("Billing", "unchanged", "the same 1 setting as the backup"),
                new HubRepairItemData("", "list", "written again, with 1 fleet: Billing"));
        java.nio.file.Path file = java.nio.file.Files.writeString(temp.resolve("b"), "BACKUP");
        assertEquals(0, run("", false, "hub", "restore", file.toString(), "--yes"));
        assertEquals(List.of("restore   false", "restore   true"), hub.calls);
        assertTrue(out().contains("The fleet list:\n  written again, with 1 fleet: Billing\n"), out());
    }

    @Test
    void theRepairsTakeTheirOwnArguments() {
        assertEquals(0, run("", false, "hub", "rebuild-list", "--missing", "Lost", "--missing", "Gone", "--yes"));
        assertEquals(0, run("", false, "hub", "start-empty", "--fleet", "Billing", "--yes"));
        assertEquals(0, run("", false, "--json", "hub", "delete-fleet", "Billing", "--yes"));
        assertEquals(List.of("rebuild-list [Lost, Gone] false", "rebuild-list [Lost, Gone] true",
                "start-empty Billing false", "start-empty Billing true", "delete-fleet Billing false",
                "delete-fleet Billing true"), hub.calls);
        assertTrue(out().contains("{\"done\":true,\"waitingForServe\":true,\"serving\":false,\"items\":[{\"fleet\":\"Orders\","
                + "\"action\":\"add-setting\""), out());

        assertEquals(CliError.USAGE, run("", false, "hub", "start-empty", "Billing"));
        assertEquals(CliError.USAGE, run("", false, "hub", "delete-fleet"));
        assertEquals(CliError.USAGE, run("", false, "hub", "status", "--out", "x"));
        assertTrue(err().contains("--out doesn't apply to logctl hub status."), err());
        assertEquals(CliError.USAGE, run("", false, "hub", "serve", "--missing", "x"));
    }
}
