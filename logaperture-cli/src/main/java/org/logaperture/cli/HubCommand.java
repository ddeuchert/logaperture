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
import org.logaperture.hub.control.HubSetupData;
import org.logaperture.hub.control.HubStatusData;

import javax.management.RuntimeMBeanException;
import java.io.InputStream;
import java.io.PrintStream;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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

    private record Request(String action, Long pid, String hub, boolean json, boolean yes, boolean debug) {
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
            return switch (request.action()) {
                case "status" -> status(hub.status(), request.json(), out);
                case "setup" -> setup(hub, request, mayAsk ? new Prompter(in, out) : null, out);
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
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            switch (arg) {
                case "--help", "-h" -> {
                    return null;
                }
                case "--json" -> json = true;
                case "--yes", "-y" -> yes = true;
                case "--debug" -> debug = true;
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
                        if (!List.of("status", "setup", "serve").contains(arg)) {
                            throw new CliError(CliError.USAGE, "Unknown hub command: " + arg);
                        }
                        action = arg;
                    } else {
                        throw new CliError(CliError.USAGE, "Unexpected argument: " + arg);
                    }
                }
            }
        }
        if (action == null) {
            throw new CliError(CliError.USAGE, "Name a hub command: status, setup or serve.");
        }
        return new Request(action, pid, hub, json, yes, debug);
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
                sb.append("  ").append(problem.getMessage()).append('\n');
                sb.append("    ").append(problem.getRepair()).append('\n');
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
            sb.append(Format.table(List.of("FLEET", "NODES", "REVISION", "SETTINGS", "STATE"), rows));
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
