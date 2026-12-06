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

import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubProblemData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubRepairData;
import org.logaperture.hub.control.HubRepairItemData;
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;

import javax.management.RuntimeMBeanException;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code logctl hub status|setup|serve} (doc/specs/hub.md "Administration", C8): run on the hub's host, against the hub
 * found by {@link HubDiscovery}.
 */
final class HubCommand {

    private static final DateTimeFormatter STARTED = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")
            .withZone(ZoneId.systemDefault());

    private HubCommand() {
    }

    /** Whether the command line is a {@code hub} command: its first word, skipping options and their values. */
    static boolean isHub(String[] argv) {
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            if (Parser.VALUE_OPTIONS.contains(arg)) {
                i++;
            } else if (!arg.startsWith("-")) {
                return arg.equals("hub");
            }
        }
        return false;
    }

    /** The hub commands, in the order help names them. */
    static final List<String> ACTIONS = List.of("status", "setup", "serve", "backup", "compare", "restore",
            "rebuild-list", "start-empty", "delete-fleet");

    /**
     * @param operands the command's own words: a backup file, or a fleet's name
     * @param out      {@code backup --out}
     * @param fleet    {@code restore --fleet}, {@code start-empty --fleet}
     * @param missing  {@code rebuild-list --missing}, each
     */
    private record Request(String action, Long pid, String hub, boolean json, boolean yes, boolean debug,
            List<String> operands, String out, String fleet, List<String> missing, String reason) {
    }

    static int run(String[] argv, PrintStream out, PrintStream err, InputStream in, boolean interactive,
            HubConnection.Connector connector) {
        Request request;
        try {
            request = parse(argv);
        } catch (CliError e) {
            err.println(e.getMessage());
            err.println();
            err.print(HelpText.afterUsageError(List.of("hub")));
            return e.exitCode();
        }
        if (request == null) {
            out.print(HelpText.help(List.of("hub")).text());
            return CliError.OK;
        }
        boolean mayAsk = interactive && !request.json() && !request.yes();
        Prompter question = mayAsk ? new Prompter(in, err) : null;
        try (HubConnection connection = connector.connect(request.pid(), request.hub(), question)) {
            HubControlMXBean hub = connection.hub();
            Prompter confirm = mayAsk ? new Prompter(in, out) : null;
            String operator = FleetCommand.operator(System.getenv("SUDO_USER"), System.getProperty("user.name"));
            String reason = request.reason() == null ? "" : request.reason();
            return switch (request.action()) {
                case "status" -> status(hub.status(), request.json(), out);
                case "setup" -> setup(hub, request, confirm, out);
                case "backup" -> backup(hub, request, out);
                case "compare" -> {
                    String backup = readBackup(request.operands().get(0));
                    yield repair(request, confirm, out, null, () -> hub.compare(backup), null);
                }
                case "restore" -> {
                    String backup = readBackup(request.operands().get(0));
                    String fleet = request.fleet() == null ? "" : request.fleet();
                    RepairCall previewRestore = () -> hub.restore(backup, fleet, false, operator, reason);
                    RepairCall applyRestore = () -> hub.restore(backup, fleet, true, operator, reason);
                    yield repair(request, confirm, out, "Restore " + (fleet.isEmpty() ? "this backup" : "fleet "
                            + fleet + " from this backup") + "?", previewRestore, applyRestore);
                }
                case "rebuild-list" -> {
                    RepairCall previewList = () -> hub.rebuildList(request.missing(), false, operator);
                    RepairCall applyList = () -> hub.rebuildList(request.missing(), true, operator);
                    yield repair(request, confirm, out, "Write this fleet list?", previewList, applyList);
                }
                case "start-empty" -> {
                    String fleet = request.fleet();
                    RepairCall previewEmpty = () -> hub.startEmpty(fleet, false, operator, reason);
                    RepairCall applyEmpty = () -> hub.startEmpty(fleet, true, operator, reason);
                    yield repair(request, confirm, out, "Start fleet " + fleet + " empty?", previewEmpty, applyEmpty);
                }
                case "delete-fleet" -> {
                    String fleet = request.operands().get(0);
                    RepairCall previewDelete = () -> hub.deleteFleet(fleet, false, operator, reason);
                    RepairCall applyDelete = () -> hub.deleteFleet(fleet, true, operator, reason);
                    yield repair(request, confirm, out, "Delete fleet " + fleet + "?", previewDelete, applyDelete);
                }
                default -> serve(hub, request.json(), out);
            };
        } catch (CliError e) {
            err.println(e.getMessage());
            return e.exitCode();
        } catch (RuntimeException e) {
            Throwable t = e instanceof RuntimeMBeanException wrapped && wrapped.getTargetException() != null
                    ? wrapped.getTargetException() : e;
            if (t instanceof HubRefusedException refused) {
                err.println(refused.getMessage());
                return switch (refused.code()) {
                    case HubRefusedException.NOT_APPLICABLE -> CliError.USAGE;
                    case HubRefusedException.NOT_CONFIRMED -> CliError.NOT_CONFIRMED;
                    default -> CliError.UNAVAILABLE;
                };
            }
            if (request.debug()) {
                e.printStackTrace(err);
            }
            err.println("logctl: " + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            return CliError.UNEXPECTED;
        }
    }

    /** {@code null} for {@code --help}. */
    private static Request parse(String[] argv) {
        String action = null;
        Long pid = null;
        String hub = null;
        boolean json = false;
        boolean yes = false;
        boolean debug = false;
        boolean sawHub = false;
        List<String> operands = new ArrayList<>();
        String outFile = null;
        String fleet = null;
        List<String> missing = new ArrayList<>();
        String reason = null;
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            switch (arg) {
                case "--help", "-h" -> {
                    return null;
                }
                case "--json" -> json = true;
                case "--yes", "-y" -> yes = true;
                case "--debug" -> debug = true;
                case "--out", "--fleet", "--missing", "--reason" -> {
                    if (i + 1 >= argv.length) {
                        throw new CliError(CliError.USAGE, arg + " needs a value.");
                    }
                    String value = argv[++i];
                    switch (arg) {
                        case "--out" -> outFile = value;
                        case "--fleet" -> fleet = value;
                        case "--missing" -> missing.add(value);
                        default -> reason = value;
                    }
                }
                case "--pid", "--hub" -> {
                    if (i + 1 >= argv.length) {
                        throw new CliError(CliError.USAGE, arg + " needs a value.");
                    }
                    String value = argv[++i];
                    if (arg.equals("--hub")) {
                        hub = value;
                    } else {
                        try {
                            pid = Long.parseLong(value);
                        } catch (NumberFormatException e) {
                            throw new CliError(CliError.USAGE, "--pid needs a number, not '" + value + "'.");
                        }
                    }
                }
                default -> {
                    if (arg.startsWith("-")) {
                        throw new CliError(CliError.USAGE, "Unknown option for logctl hub: " + arg);
                    }
                    if (!sawHub) {
                        sawHub = true;
                    } else if (action == null) {
                        if (!ACTIONS.contains(arg)) {
                            throw new CliError(CliError.USAGE, "Unknown hub command: " + arg);
                        }
                        action = arg;
                    } else {
                        operands.add(arg);
                    }
                }
            }
        }
        if (action == null) {
            throw new CliError(CliError.USAGE, "Name a hub command: " + String.join(", ", ACTIONS) + ".");
        }
        int wantedOperands = switch (action) {
            case "compare", "restore", "delete-fleet" -> 1;
            default -> 0;
        };
        if (operands.size() > wantedOperands) {
            throw new CliError(CliError.USAGE, "Unexpected argument: " + operands.get(wantedOperands));
        }
        if (operands.size() < wantedOperands) {
            throw new CliError(CliError.USAGE, "logctl hub " + action + " needs "
                    + (action.equals("delete-fleet") ? "the fleet's name." : "a backup file."));
        }
        refuseUnless(outFile != null, action, "backup", "--out");
        refuseUnless(fleet != null, action, Set.of("restore", "start-empty"), "--fleet");
        refuseUnless(!missing.isEmpty(), action, "rebuild-list", "--missing");
        refuseUnless(reason != null, action, Set.of("restore", "start-empty", "delete-fleet"), "--reason");
        if (action.equals("backup") && outFile == null) {
            throw new CliError(CliError.USAGE, "logctl hub backup needs --out <file>.");
        }
        if (action.equals("start-empty") && fleet == null) {
            throw new CliError(CliError.USAGE, "logctl hub start-empty needs --fleet <name>.");
        }
        return new Request(action, pid, hub, json, yes, debug, List.copyOf(operands), outFile, fleet,
                List.copyOf(missing), reason);
    }

    private static void refuseUnless(boolean given, String action, String allowed, String option) {
        refuseUnless(given, action, Set.of(allowed), option);
    }

    private static void refuseUnless(boolean given, String action, Set<String> allowed, String option) {
        if (given && !allowed.contains(action)) {
            throw new CliError(CliError.USAGE, option + " doesn't apply to logctl hub " + action + ".");
        }
    }

    // --- backup and repair (doc/specs/hub.md "Administration", slice 6) ---------------------------------------------

    /** Writes the backup to {@code --out}, never over an existing file. */
    private static int backup(HubControlMXBean hub, Request request, PrintStream out) {
        Path file = Path.of(request.out());
        if (Files.exists(file)) {
            throw new CliError(CliError.USAGE, file + " exists. A backup never replaces a file: choose another name.");
        }
        String backup = hub.backup();
        try {
            Files.writeString(file, backup, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
        } catch (IOException e) {
            throw new CliError(CliError.UNEXPECTED, "logctl: the backup couldn't be written to " + file + ": "
                    + e.getMessage());
        }
        Map<String, Object> read = org.logaperture.hub.protocol.Json.asObject(
                org.logaperture.hub.protocol.Json.parse(backup, new org.logaperture.hub.protocol.Json.Limits(
                        Integer.MAX_VALUE, 32, 64 * 1024, Integer.MAX_VALUE)), "the backup");
        List<Object> fleets = org.logaperture.hub.protocol.Json.list(read, "fleets");
        int unavailable = 0;
        for (Object fleet : fleets) {
            if (org.logaperture.hub.protocol.Json.asObject(fleet, "a fleet").containsKey("unavailable")) {
                unavailable++;
            }
        }
        long bytes = backup.getBytes(StandardCharsets.UTF_8).length;
        if (request.json()) {
            Map<String, Object> object = new LinkedHashMap<>();
            object.put("file", file.toString());
            object.put("fleets", (long) fleets.size());
            object.put("unavailable", (long) unavailable);
            object.put("bytes", bytes);
            out.println(org.logaperture.hub.protocol.Json.write(object));
            return CliError.OK;
        }
        out.println("Backup of " + fleets.size() + " fleet" + (fleets.size() == 1 ? "" : "s") + " written to " + file
                + " (" + size(bytes) + ").");
        if (unavailable > 0) {
            out.println(unavailable + " of them " + (unavailable == 1 ? "is" : "are") + " unavailable, so the backup "
                    + "names " + (unavailable == 1 ? "it" : "them") + " without settings.");
        }
        out.println("It holds no join token or key: back up the hub's TLS key and token file apart from it.");
        return CliError.OK;
    }

    /** A backup's size: most are far under the megabyte that {@link Format#bytes} counts in. */
    static String size(long bytes) {
        if (bytes < 1024) {
            return bytes + " bytes";
        }
        if (bytes < 1024 * 1024) {
            return String.format(java.util.Locale.ROOT, "%.1f KB", bytes / 1024.0);
        }
        return Format.bytes(bytes);
    }

    private static String readBackup(String path) {
        try {
            return Files.readString(Path.of(path), StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            throw new CliError(CliError.USAGE, "Can't read the backup " + path + ": " + e.getMessage());
        }
    }

    /** A call that may report a lost connection: the hub went away mid-call, so a save may have happened (Q7.9). */
    private interface RepairCall {
        HubRepairData call();
    }

    /**
     * Shows what {@code preview} found; then, when {@code apply} is given, asks (or takes {@code --yes}) and applies it.
     * Nothing is asked when the preview would change nothing.
     *
     * @param apply {@code null} for {@code compare}, which only shows
     */
    private static int repair(Request request, Prompter question, PrintStream out, String ask, RepairCall preview,
            RepairCall apply) {
        HubRepairData shown = preview.call();
        if (apply == null) {
            printRepair(shown, request.json(), out);
            return CliError.OK;
        }
        if (!request.json()) {
            printRepair(shown, false, out);
        }
        if (!changes(shown)) {
            if (request.json()) {
                printRepair(shown, true, out);
            } else {
                out.println();
                out.println("Nothing to do: the hub already has this.");
            }
            return CliError.OK;
        }
        if (!request.yes()) {
            if (question == null) {
                throw new CliError(CliError.USAGE, "logctl hub " + request.action() + " needs --yes, or a terminal to "
                        + "confirm it.");
            }
            out.println();
            boolean confirmed;
            try {
                confirmed = question.askYesNo("", ask, false);
            } catch (Prompter.Cancelled endOfInput) {
                confirmed = false;
            }
            if (!confirmed) {
                out.println();
                out.println("Nothing changed.");
                return CliError.OK;
            }
        }
        HubRepairData done;
        try {
            done = apply.call();
        } catch (java.lang.reflect.UndeclaredThrowableException lost) {
            throw new CliError(CliError.NOT_CONFIRMED, "Not confirmed: the connection to the hub was lost during "
                    + "logctl hub " + request.action() + ". Run 'logctl hub status' once it is back to see what was "
                    + "saved.");
        }
        if (request.json()) {
            printRepair(done, true, out);
            return CliError.OK;
        }
        out.println();
        for (HubRepairItemData item : done.getItems()) {
            if (item.getAction().equals("kept-copy")) {
                out.println((item.getFleet().isEmpty() ? "The old fleet list" : "Fleet " + item.getFleet()
                        + "'s old file") + " is kept as " + item.getDetail());
            } else if (item.getAction().equals("saved")) {
                out.println("Fleet " + item.getFleet() + " saved as " + item.getDetail() + (done.isServing()
                        ? "; its connected nodes take it now." : "."));
            }
        }
        out.println("Done." + (done.isWaitingForServe()
                ? " The hub answers nodes again once you run: logctl hub serve"
                : done.isServing() ? "" : " The hub is still in maintenance: see logctl hub status"));
        return CliError.OK;
    }

    /** Whether a preview would change anything. */
    private static boolean changes(HubRepairData data) {
        for (HubRepairItemData item : data.getItems()) {
            switch (item.getAction()) {
                case "unchanged", "only-on-hub", "unavailable-in-backup" -> {
                }
                default -> {
                    return true;
                }
            }
        }
        return false;
    }

    static void printRepair(HubRepairData data, boolean json, PrintStream out) {
        if (json) {
            Map<String, Object> object = new LinkedHashMap<>();
            object.put("done", data.isDone());
            object.put("waitingForServe", data.isWaitingForServe());
            object.put("serving", data.isServing());
            List<Object> items = new ArrayList<>();
            for (HubRepairItemData item : data.getItems()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("fleet", item.getFleet());
                row.put("action", item.getAction());
                row.put("detail", item.getDetail());
                items.add(row);
            }
            object.put("items", items);
            object.put("warnings", new ArrayList<Object>(data.getWarnings()));
            out.println(org.logaperture.hub.protocol.Json.write(object));
            return;
        }
        out.print(repairText(data));
    }

    static String repairText(HubRepairData data) {
        StringBuilder sb = new StringBuilder();
        String fleet = null;
        for (HubRepairItemData item : data.getItems()) {
            if (item.getAction().equals("kept-copy") || item.getAction().equals("saved")) {
                continue; // said once it is done
            }
            if (!item.getFleet().equals(fleet)) {
                fleet = item.getFleet();
                sb.append(fleet.isEmpty() ? "The fleet list:" : "Fleet " + fleet + ":").append('\n');
            }
            String mark = switch (item.getAction()) {
                case "add-setting" -> "+ ";
                case "remove-setting" -> "- ";
                default -> "";
            };
            sb.append("  ").append(mark).append(item.getDetail()).append('\n');
        }
        if (data.getItems().isEmpty()) {
            sb.append("No fleets.\n");
        }
        for (String warning : data.getWarnings()) {
            sb.append('\n').append(HelpText.wrap("Warning: " + warning, 80, "", "  "));
        }
        return sb.toString();
    }

    private static int status(HubStatusData status, boolean json, PrintStream out) {
        if (json) {
            out.println(org.logaperture.hub.protocol.Json.write(statusObject(status)));
            return CliError.OK;
        }
        out.print(statusText(status));
        return CliError.OK;
    }

    static String statusText(HubStatusData status) {
        StringBuilder sb = new StringBuilder();
        boolean serving = HubStatusData.SERVING.equals(status.getState());
        sb.append("Hub ").append(status.getName()).append(' ').append(status.getVersion()).append(": ")
                .append(serving ? "serving" : status.isWaitingForServe() ? "maintenance, waiting for 'logctl hub serve'"
                        : "maintenance, not answering nodes")
                .append('\n');
        sb.append("Started ").append(STARTED.format(Instant.ofEpochMilli(status.getStartedAt())))
                .append(", listening on ").append(status.getListen()).append('\n');
        for (String pin : status.getKeyPins()) {
            sb.append("Key pin: ").append(pin).append('\n');
        }
        sb.append("Storage: ").append(status.getStoragePath());
        if (!status.getStorageDevice().isEmpty()) {
            sb.append(" on ").append(status.getStorageDevice()).append(" (").append(status.getFileSystemType())
                    .append(")");
        }
        if (status.getFreeBytes() >= 0 && !status.getStorageDevice().isEmpty()) {
            sb.append(", ").append(Format.bytes(status.getFreeBytes())).append(" free");
        }
        sb.append('\n');
        if (!status.getProblems().isEmpty()) {
            sb.append("\n").append(serving ? "Problems:" : "Why it isn't serving:").append('\n');
            for (HubProblemData problem : status.getProblems()) {
                sb.append(HelpText.wrap(problem.getMessage(), 80, "  ", "  "));
                sb.append(HelpText.wrap(problem.getRepair(), 80, "    ", "    "));
            }
        }
        for (String warning : status.getWarnings()) {
            sb.append("\nWarning: ").append(warning).append('\n');
        }
        sb.append('\n');
        if (status.getFleets().isEmpty()) {
            sb.append("No fleets yet.\n");
        } else {
            List<List<String>> rows = new ArrayList<>();
            for (HubFleetData fleet : status.getFleets()) {
                rows.add(fleet.isAvailable()
                        ? List.of(fleet.getName(), Integer.toString(fleet.getNodes()),
                                Long.toString(fleet.getRevision()), Integer.toString(fleet.getSettings()), "available")
                        : List.of(fleet.getName(), Integer.toString(fleet.getNodes()), "-", "-",
                                "UNAVAILABLE: " + fleet.getReason()));
            }
            sb.append(Format.table(List.of("FLEET", "NODES", "REVISION", "SETTINGS", "STATE"), rows).stripTrailing())
                    .append('\n');
        }
        return sb.toString();
    }

    static Map<String, Object> statusObject(HubStatusData status) {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("name", status.getName());
        object.put("version", status.getVersion());
        object.put("state", status.getState());
        object.put("waitingForServe", status.isWaitingForServe());
        List<Object> problems = new ArrayList<>();
        for (HubProblemData problem : status.getProblems()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", problem.getCode());
            row.put("message", problem.getMessage());
            row.put("repair", problem.getRepair());
            problems.add(row);
        }
        object.put("problems", problems);
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("path", status.getStoragePath());
        storage.put("device", status.getStorageDevice());
        storage.put("fileSystemType", status.getFileSystemType());
        storage.put("freeBytes", status.getFreeBytes());
        storage.put("totalBytes", status.getTotalBytes());
        object.put("storage", storage);
        object.put("listen", status.getListen());
        object.put("keyPins", new ArrayList<Object>(status.getKeyPins()));
        object.put("startedAt", Instant.ofEpochMilli(status.getStartedAt()).toString());
        List<Object> fleets = new ArrayList<>();
        for (HubFleetData fleet : status.getFleets()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("name", fleet.getName());
            row.put("available", fleet.isAvailable());
            row.put("revision", fleet.getRevision());
            row.put("settings", fleet.getSettings());
            row.put("nodes", (long) fleet.getNodes());
            row.put("reason", fleet.getReason());
            fleets.add(row);
        }
        object.put("fleets", fleets);
        object.put("warnings", new ArrayList<Object>(status.getWarnings()));
        return object;
    }

    private static int setup(HubControlMXBean hub, Request request, Prompter question, PrintStream out) {
        HubSetupData preview = hub.setup(false);
        if (!request.json()) {
            out.println("Set up empty storage in " + preview.getPath());
            out.println("  on " + (preview.getDevice().isEmpty() ? "?" : preview.getDevice()) + " ("
                    + preview.getFileSystemType() + "), "
                    + (preview.getFreeBytes() >= 0 ? Format.bytes(preview.getFreeBytes()) + " free" : "free space ?"));
            out.println();
            out.print(HelpText.wrap(preview.getWarning(), 80, "", ""));
        }
        if (!request.yes()) {
            if (question == null) {
                throw new CliError(CliError.USAGE, "Setting up storage needs --yes, or a terminal to confirm it.");
            }
            out.println();
            boolean confirmed;
            try {
                confirmed = question.askYesNo("", "Set up this storage?", false);
            } catch (Prompter.Cancelled endOfInput) {
                confirmed = false;
            }
            if (!confirmed) {
                out.println();
                out.println("Not set up.");
                return CliError.OK;
            }
        }
        HubSetupData done;
        try {
            done = hub.setup(true);
        } catch (java.lang.reflect.UndeclaredThrowableException lost) {
            // The proxy's wrapping of an IOException: the hub went away mid-call (Q7.9: it may have saved).
            throw new CliError(CliError.NOT_CONFIRMED, "Not confirmed: the connection to the hub was lost during "
                    + "setup. Run 'logctl hub status' once it is back to see whether storage was set up.");
        }
        if (request.json()) {
            Map<String, Object> object = new LinkedHashMap<>();
            object.put("done", done.isDone());
            object.put("path", done.getPath());
            object.put("device", done.getDevice());
            object.put("fileSystemType", done.getFileSystemType());
            out.println(org.logaperture.hub.protocol.Json.write(object));
        } else {
            out.println();
            out.println("Storage set up. The hub answers nodes once you run: logctl hub serve");
        }
        return CliError.OK;
    }

    private static int serve(HubControlMXBean hub, boolean json, PrintStream out) {
        HubStatusData status = hub.serve();
        if (json) {
            out.println(org.logaperture.hub.protocol.Json.write(statusObject(status)));
        } else {
            int fleets = status.getFleets().size();
            out.println("Hub " + status.getName() + " is serving " + fleets + " fleet" + (fleets == 1 ? "" : "s")
                    + ".");
        }
        return CliError.OK;
    }
}
