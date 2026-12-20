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

import org.logaperture.api.HandlerRef;
import org.logaperture.api.SampleFullPolicy;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.hub.control.HubChangeData;
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubFleetData;
import org.logaperture.hub.control.HubNodeResultData;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.control.HubResultsData;
import org.logaperture.hub.control.HubStatusData;
import org.logaperture.hub.protocol.FleetChange;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Names;
import org.logaperture.hub.protocol.Setting;

import javax.management.RuntimeMBeanException;
import java.io.InputStream;
import java.io.PrintStream;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * {@code logctl --fleet <name> …} and {@code logctl list fleets}: changes to a fleet's settings, made through the hub on
 * this host (doc/specs/hub.md "{@code logctl} on the hub host", C5, C7, C17), and reads of its nodes. A change is saved
 * as the fleet's next revision; {@code logctl} then waits up to {@code --wait} for the connected nodes and prints a row
 * per node. A read runs on every connected node, or {@code --node}, through {@link FleetReads}.
 */
final class FleetCommand {

    static final Duration DEFAULT_WAIT = Duration.ofSeconds(10);

    /** The changes a fleet takes in this release (#10), as the message refusing anything else lists them. */
    static final String AVAILABLE = "'set logger', 'reset logger', 'reset loggers', 'set handler', 'reset handler', "
            + "'reset handlers', 'set default-handler', 'reset default-handler', 'add rule drop', 'add rule trim', "
            + "'alter rule', 'reset rule', 'reset rules', 'enable storms', 'disable storms', and 'list fleets'";

    /** The reads a fleet's nodes answer (#10): the first word, and for {@code list} what it lists. */
    private static final Set<String> READS = Set.of("status", "doctor", "top", "env", "list", "storms", "export");
    private static final Set<String> LISTS = Set.of("loggers", "handlers", "rules");
    static final String READS_AVAILABLE = "'status', 'list loggers', 'list handlers', 'list rules', 'doctor', 'top', "
            + "'env', 'storms' and 'export vendor-defaults --node <name>'";

    private static final long POLL_MILLIS = 200;

    private FleetCommand() {
    }

    /**
     * Whether the command line is for fleets: it has {@code --fleet} or {@code --hub}, or it is {@code list fleets}.
     * ({@code logctl hub …} is checked first.)
     */
    static boolean isFleet(String[] argv) {
        List<String> words = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            if (argv[i].equals("--fleet") || argv[i].equals("--hub")) {
                return true;
            }
            if (Parser.VALUE_OPTIONS.contains(argv[i])) {
                i++;
            } else if (!argv[i].startsWith("-")) {
                words.add(argv[i]);
            }
        }
        return words.size() >= 2 && words.get(0).equals("list") && words.get(1).equals("fleets");
    }

    /**
     * What the command line asks for: a {@code change}, a {@code read} (on {@code node}, or every connected node when
     * that is {@code null}), or, with neither, {@code list fleets}.
     */
    record Request(String fleet, FleetChange change, Duration waitFor, boolean json, boolean yes, boolean debug, Long pid,
            String hub, Command read, String node, EveryMode guided, List<String> options) {

        Request(String fleet, FleetChange change, Duration waitFor, boolean json, boolean yes, boolean debug, Long pid,
                String hub) {
            this(fleet, change, waitFor, json, yes, debug, pid, hub, null, null, null, List.of());
        }
    }

    static int run(String[] argv, PrintStream out, PrintStream err, InputStream in, boolean interactive,
            HubConnection.Connector connector) {
        Request request;
        try {
            request = parse(argv, operator(System.getenv("SUDO_USER"), System.getProperty("user.name")),
                    UUID.randomUUID().toString(), interactive);
        } catch (CliError e) {
            err.println(e.getMessage());
            if (e.exitCode() == CliError.USAGE) {
                err.println();
                err.print(HelpText.afterUsageError(List.of("fleet")));
            }
            return e.exitCode();
        }
        if (request == null) {
            out.print(HelpText.help(List.of("fleet")).text());
            return CliError.OK;
        }
        boolean mayAsk = interactive && !request.json() && !request.yes();
        Prompter question = mayAsk ? new Prompter(in, err) : null;
        try (HubConnection connection = connector.connect(request.pid(), request.hub(), question)) {
            HubControlMXBean hub = connection.hub();
            if (request.change() == null && request.read() == null && request.guided() == null) {
                return listFleets(hub.status(), request.json(), out);
            }
            HubStatusData status = hub.status();
            String fleet = request.fleet() != null ? knownFleet(status, request.fleet()) : askFleet(status, question);
            if (request.guided() != null) {
                return guided(hub, status, fleet, request, out, err, in);
            }
            if (request.read() instanceof FleetReads.OneNode one) {
                return FleetReads.export(hub, fleet, one.command(), request.node(), question, out, err);
            }
            if (request.read() != null) {
                return FleetReads.run(hub, fleet, request.read(), request.json(), request.node(),
                        HubNodeControl.READ_LIMIT, out);
            }
            int exitCode = change(hub, fleet, request, out);
            record(request.change(), exitCode);
            return exitCode;
        } catch (CliError e) {
            err.println(e.getMessage());
            return e.exitCode();
        } catch (RuntimeException e) {
            CliError refused = refusal(e);
            if (refused != null) {
                err.println(refused.getMessage());
                return refused.exitCode();
            }
            Throwable t = e instanceof RuntimeMBeanException wrapped && wrapped.getTargetException() != null
                    ? wrapped.getTargetException() : e;
            if (request.debug()) {
                e.printStackTrace(err);
            }
            Main.Failure failure = Main.failureOf(t);
            err.println(failure.message());
            return failure.exitCode();
        }
    }

    /**
     * Who asks (C17): {@code SUDO_USER} when {@code logctl} runs through {@code sudo -u} as the hub's account, else
     * this account. A claim the hub passes on, not a proof.
     */
    static String operator(String sudoUser, String userName) {
        if (sudoUser != null && !sudoUser.isBlank()) {
            return sudoUser.strip();
        }
        return userName == null || userName.isBlank() ? "unknown" : userName.strip();
    }

    // ---- parsing

    /** {@code null} for {@code --help}. */
    static Request parse(String[] argv, String operator, String requestId) {
        return parse(argv, operator, requestId, false);
    }

    /**
     * @param interactive whether {@code logctl} runs on a terminal: a command with parts missing is then {@link
     *                    Request#guided} unless {@code --yes} or {@code --json} is given
     *                    (doc/specs/guided-commands-every-mode.md)
     */
    static Request parse(String[] argv, String operator, String requestId, boolean interactive) {
        List<String> firstWords = words(argv);
        if (!firstWords.isEmpty() && READS.contains(firstWords.get(0))
                && !(firstWords.size() >= 2 && firstWords.get(0).equals("list") && firstWords.get(1).equals("fleets"))) {
            return parseRead(argv, firstWords, interactive);
        }
        String fleet = null;
        String node = null;
        Duration wait = DEFAULT_WAIT;
        boolean json = false;
        boolean yes = false;
        boolean debug = false;
        Long pid = null;
        String hub = null;
        Options options = new Options();
        List<String> words = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            switch (arg) {
                case "-h", "--help" -> {
                    return null;
                }
                case "--json" -> json = true;
                case "--yes", "-y" -> yes = true;
                case "--debug" -> debug = true;
                case "--include-sticky" -> options.includeSticky = true;
                case "--any-cause" -> options.anyCause = Boolean.TRUE;
                case "--no-any-cause" -> options.anyCause = Boolean.FALSE;
                case "--collapse-causes" -> options.collapseCauses = Boolean.TRUE;
                case "--no-collapse-causes" -> options.collapseCauses = Boolean.FALSE;
                case "--no-sample-full" -> options.sampleFull = Boolean.FALSE;
                case "--no-message-contains" -> options.clearMessage = true;
                case "--no-throwable" -> options.clearThrowable = true;
                case "--no-throwable-message-contains" -> options.clearThrowableMessage = true;
                case "--keep-handlers" -> options.keepHandlers = true;
                case "--force" -> options.force = true;
                // doc/specs/hub-more-commands.md M9
                case "--to-native" -> throw usage("--to-native isn't available with --fleet: it lasts until the JVM "
                        + "restarts, and a fleet's settings outlive restarts. To hold a logger at its configured "
                        + "level, set it to that level: 'set logger <logger> <level> sticky'.");
                case "--target", "--instance", "--parallel", "--instance-timeout", "--container", "--remote-logctl" ->
                        throw usage(arg + " can't be used with --fleet: the hub sends a change to every node of the "
                                + "fleet.");
                default -> {
                    if (!arg.startsWith("-")) {
                        words.add(arg);
                        continue;
                    }
                    if (i + 1 >= argv.length) {
                        throw usage(arg.startsWith("--") && VALUE_OPTIONS.contains(arg) ? arg + " needs a value."
                                : "Unknown option '" + arg + "'.");
                    }
                    String value = argv[++i];
                    switch (arg) {
                        case "--fleet" -> fleet = value;
                        case "--node" -> node = value;
                        // 0 is allowed here: save, and don't wait for the nodes
                        case "--wait" -> wait = value.matches("0[smhd]?") ? Duration.ZERO : Durations.parse(value);
                        case "--hub" -> hub = value;
                        case "--pid" -> {
                            try {
                                pid = Long.parseLong(value);
                            } catch (NumberFormatException e) {
                                throw usage("--pid value '" + value + "' is not a number.");
                            }
                        }
                        case "--reason" -> options.reason = value;
                        case "--message-contains", "--message-contains-ignore-case" -> {
                            if (options.message != null) {
                                throw usage("only one of --message-contains / --message-contains-ignore-case.");
                            }
                            options.message = value;
                            options.ignoreCase = arg.endsWith("ignore-case");
                        }
                        case "--throwable" -> options.throwable = value;
                        case "--throwable-message-contains" -> options.throwableMessage = value;
                        case "--below" -> options.below = Parser.parseBelowLevel(value);
                        case "--sample-full" -> {
                            options.sampleFull = Boolean.TRUE;
                            options.sampleEveryMillis = Durations.parse(value).toMillis();
                        }
                        case "--frames" -> {
                            try {
                                options.frames = Integer.parseInt(value);
                            } catch (NumberFormatException e) {
                                throw usage("--frames value '" + value + "' is not a number.");
                            }
                            if (options.frames < 0) {
                                throw usage("--frames must be >= 0.");
                            }
                        }
                        default -> throw usage("Unknown option '" + arg + "'.");
                    }
                }
            }
        }
        if (words.size() >= 2 && words.get(0).equals("list") && words.get(1).equals("fleets")) {
            if (words.size() > 2) {
                throw usage("'list fleets' takes no arguments.");
            }
            if (fleet != null || node != null) {
                throw usage("'list fleets' lists every fleet: --fleet and --node don't apply.");
            }
            return new Request(null, null, wait, json, yes, debug, pid, hub);
        }
        String problem = fleet == null ? null : Names.problem(fleet, "fleet");
        if (problem != null) {
            throw usage(problem);
        }
        if (words.isEmpty()) {
            throw usage("No command given. With --fleet: " + AVAILABLE + "; and the reads " + READS_AVAILABLE
                    + ".");
        }
        if (wait.isNegative()) {
            throw usage("--wait can't be negative.");
        }
        FleetChange change;
        try {
            EveryMode guided = interactive && !json && !yes ? guidedChange(argv, words)
                    : null;
            if (guided != null) {
                if (node != null) {
                    throw usage("--node limits a read to one node; a change applies to the whole fleet (#3).");
                }
                return new Request(fleet, null, wait, false, false, debug, pid, hub, null, null, guided,
                        modeOptions(argv));
            }
            change = change(words, options, operator, requestId);
        } catch (JsonException e) {
            // what the hub would refuse too: a too-long id, a control character in a reason or a matcher
            throw usage(Character.toUpperCase(e.getMessage().charAt(0)) + e.getMessage().substring(1) + ".");
        }
        if (node != null) {
            throw usage("--node limits a read to one node; a change applies to the whole fleet (#3).");
        }
        return new Request(fleet, change, wait, json, yes, debug, pid, hub);
    }

    /** The fleet's own options: what a printed command repeats, and what one JVM's parser doesn't know. */
    private static final Set<String> MODE_OPTIONS = Set.of("--fleet", "--node", "--wait", "--hub", "--pid");

    private static List<String> modeOptions(String[] argv) {
        return split(argv, true);
    }

    /** The command line's mode options with their values, or everything but those. */
    private static List<String> split(String[] argv, boolean mode) {
        List<String> taken = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            boolean isMode = MODE_OPTIONS.contains(argv[i]);
            boolean hasValue = isMode || VALUE_OPTIONS.contains(argv[i]) || Parser.VALUE_OPTIONS.contains(argv[i]);
            if (isMode == mode) {
                taken.add(argv[i]);
            }
            if (hasValue && i + 1 < argv.length) {
                i++;
                if (isMode == mode) {
                    taken.add(argv[i]);
                }
            }
        }
        return taken;
    }

    /**
     * The command that asks for what this change is missing, or {@code null} when it is complete. One JVM's parser makes
     * it, so it asks the same questions; what a fleet doesn't have was refused before this.
     */
    private static EveryMode guidedChange(String[] argv, List<String> words) {
        boolean bareSet = words.equals(List.of("set"));
        boolean setLogger = words.size() >= 2 && words.get(0).equals("set") && words.get(1).equals("logger");
        boolean setHandler = words.size() >= 2 && words.get(0).equals("set") && words.get(1).equals("handler");
        boolean setDefaultHandler = words.equals(List.of("set", "default-handler")); // no names: the member picker
        boolean addRule = words.size() >= 2 && words.get(0).equals("add") && words.get(1).equals("rule");
        boolean alterRule = words.size() >= 2 && words.get(0).equals("alter") && words.get(1).equals("rule");
        boolean reset = words.equals(List.of("reset")) || words.equals(List.of("reset", "logger"))
                || words.equals(List.of("reset", "rule")) || words.equals(List.of("reset", "handler"));
        if (!bareSet && !setLogger && !setHandler && !setDefaultHandler && !addRule && !alterRule && !reset) {
            return null;
        }
        Command command = Parser.parse(split(argv, false).toArray(String[]::new), true).command();
        if (!(command instanceof EveryMode guided) || !guided.asks()) {
            return null;
        }
        boolean typed = addRule && words.size() > 2 && (words.get(2).equals("drop") || words.get(2).equals("trim"));
        int logger = addRule && typed ? 3 : 2;
        int tier = setLogger || setHandler ? 4 : logger + 1;
        if (words.size() > tier) {
            fleetTier(Parser.resolveTier(words.subList(tier, words.size()))); // no 'session', before any question
        }
        return guided;
    }

    /** Asks for the missing parts, then changes or reads the fleet as the complete commands would. */
    private static int guided(HubControlMXBean hub, HubStatusData status, String fleet, Request request,
            PrintStream out, PrintStream err, InputStream in) {
        boolean list = request.guided() instanceof GuidedListCommand;
        for (HubFleetData data : status.getFleets()) {
            if (!list && data.getName().equals(fleet) && !data.isAvailable()) {
                // said before the first question, not after the last
                throw new CliError(CliError.UNAVAILABLE, "Fleet " + fleet + " is unavailable (" + data.getReason()
                        + "), so nothing can be changed. 'logctl hub status' says more.");
            }
        }
        List<String> options = new ArrayList<>(request.options());
        int named = options.indexOf("--fleet");
        if (named >= 0) {
            options.set(named + 1, fleet);
        } else {
            options.addAll(0, List.of("--fleet", fleet));
        }
        try (FleetMode mode = new FleetMode(hub, fleet, options, out)) {
            if (!list) {
                mode.introduce(out);
            }
            return request.guided().run(mode, out, err, in);
        }
    }

    /**
     * Runs complete command lines a guided command has confirmed. Several changes are saved one after another, each as
     * its own revision; then the nodes are waited for once, at the last (P9). A refused one doesn't stop the others.
     * Any other failure (the hub went away, say) does, but what was saved before it is still shown.
     */
    static int runConfirmed(HubControlMXBean hub, String fleet, List<String[]> commands, PrintStream out,
            PrintStream err) {
        String operator = operator(System.getenv("SUDO_USER"), System.getProperty("user.name"));
        List<String> refusals = new ArrayList<>();
        List<FleetChange> saved = new ArrayList<>();
        int exitCode = CliError.OK;
        HubChangeData last = null;
        Request lastRequest = null;
        for (int i = 0; i < commands.size(); i++) {
            String[] argv = commands.get(i);
            try {
                Request request = parse(argv, operator, UUID.randomUUID().toString());
                if (request.read() instanceof FleetReads.OneNode one) {
                    return FleetReads.export(hub, fleet, one.command(), request.node(), null, out, err);
                }
                if (request.read() != null) {
                    return FleetReads.run(hub, fleet, request.read(), request.json(), request.node(),
                            HubNodeControl.READ_LIMIT, out);
                }
                if (commands.size() == 1) {
                    int code = change(hub, fleet, request, out);
                    record(request.change(), code);
                    return code;
                }
                HubChangeData done = save(hub, fleet, request);
                saved.add(request.change());
                if (!done.isSaved()) {
                    out.print(changeText(done, null, false));
                    continue;
                }
                if (last != null) {
                    out.print(changeText(last, null, false));
                }
                last = done;
                lastRequest = request;
            } catch (RuntimeException e) {
                CliError refused = e instanceof CliError known ? known : refusal(e);
                if (commands.size() == 1) {
                    throw e;
                }
                if (refused == null) {
                    refusals.add(String.join(" ", words(argv)) + ": failed (" + reason(e) + "), so it may or may not be "
                            + "saved. 'logctl --fleet " + fleet + " status' shows what the nodes have.");
                    commands.subList(i + 1, commands.size())
                            .forEach(rest -> refusals.add(String.join(" ", words(rest)) + ": not sent."));
                    exitCode = exitCode == CliError.OK ? CliError.UNEXPECTED : exitCode;
                    break;
                }
                refusals.add(String.join(" ", words(argv)) + ": " + refused.getMessage());
                if (exitCode == CliError.OK) {
                    exitCode = refused.exitCode();
                }
            }
        }
        saved.forEach(change -> record(change, CliError.OK));
        if (last != null) {
            int code = awaitAndShow(hub, last, lastRequest, out);
            exitCode = exitCode == CliError.OK ? code : exitCode;
        }
        refusals.forEach(err::println);
        return exitCode;
    }

    /** What went wrong, from inside the wrappers JMX puts around it. */
    private static String reason(Throwable failure) {
        Throwable t = failure;
        while ((t instanceof java.lang.reflect.UndeclaredThrowableException || t instanceof RuntimeMBeanException)
                && t.getCause() != null) {
            t = t.getCause();
        }
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    /** The hub's refusal of a change or read, with its exit code, or {@code null} for another failure. */
    private static CliError refusal(RuntimeException e) {
        Throwable t = e instanceof RuntimeMBeanException wrapped && wrapped.getTargetException() != null
                ? wrapped.getTargetException() : e;
        if (!(t instanceof HubRefusedException refused)) {
            return null;
        }
        return new CliError(switch (refused.code()) {
            case HubRefusedException.NOT_APPLICABLE -> CliError.USAGE;
            case HubRefusedException.NOT_CONFIRMED -> CliError.NOT_CONFIRMED;
            default -> CliError.UNAVAILABLE;
        }, refused.getMessage());
    }

    /** P11: a logger set or ruled on is a recent one, whichever way it was reached. */
    private static void record(FleetChange change, int exitCode) {
        boolean names = change.kind() == FleetChange.Kind.SET_LEVEL || change.kind() == FleetChange.Kind.ADD_RULE;
        if (names && (exitCode == CliError.OK || exitCode == CliError.MIXED)) {
            RecentLoggers.record(change.logger());
        }
        if (exitCode == CliError.OK || exitCode == CliError.MIXED) { // remember-last-level.md M3
            if (change.kind() == FleetChange.Kind.SET_LEVEL) {
                LastLevels.record(LastLevels.Kind.LOGGER, change.level());
            } else if (change.kind() == FleetChange.Kind.SET_HANDLER) {
                LastLevels.record(LastLevels.Kind.HANDLER, change.level());
            }
        }
    }

    /** The words of the command line, without options and their values. */
    private static List<String> words(String[] argv) {
        List<String> words = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            if (VALUE_OPTIONS.contains(argv[i]) || Parser.VALUE_OPTIONS.contains(argv[i])) {
                i++;
            } else if (!argv[i].startsWith("-")) {
                words.add(argv[i]);
            }
        }
        return words;
    }

    /**
     * A read: the fleet's own options ({@code --fleet}, {@code --node}, {@code --hub}, {@code --pid}) are taken off, and
     * the rest is parsed as {@code logctl} parses it for one JVM, so the read takes the same options. {@code null} for
     * {@code --help}.
     */
    private static Request parseRead(String[] argv, List<String> words, boolean interactive) {
        String fleet = null;
        String node = null;
        String hub = null;
        Long pid = null;
        boolean yes = false;
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            switch (arg) {
                case "-h", "--help" -> {
                    return null;
                }
                case "--yes", "-y" -> yes = true;
                case "--wait" -> throw usage("--wait applies to a change; a read waits up to "
                        + HubNodeControl.READ_LIMIT.toSeconds() + " s for each node.");
                case "--target", "--instance", "--parallel", "--instance-timeout", "--container", "--remote-logctl" ->
                        throw usage(arg + " can't be used with --fleet: the hub reaches the fleet's nodes.");
                case "--fleet", "--node", "--hub", "--pid" -> {
                    if (i + 1 >= argv.length) {
                        throw usage(arg + " needs a value.");
                    }
                    String value = argv[++i];
                    switch (arg) {
                        case "--fleet" -> fleet = value;
                        case "--node" -> node = value;
                        case "--hub" -> hub = value;
                        default -> {
                            try {
                                pid = Long.parseLong(value);
                            } catch (NumberFormatException e) {
                                throw usage("--pid value '" + value + "' is not a number.");
                            }
                        }
                    }
                }
                default -> rest.add(arg);
            }
        }
        String problem = fleet == null ? null : Names.problem(fleet, "fleet");
        if (problem != null) {
            throw usage(problem);
        }
        String command = words.get(0);
        boolean never = yes || rest.contains("--json");
        if (words.equals(List.of("list")) && interactive && !never
                && Parser.parse(rest.toArray(String[]::new), true).command() instanceof EveryMode guided) {
            return new Request(fleet, null, DEFAULT_WAIT, false, false, rest.contains("--debug"), pid, hub, null, node,
                    guided, modeOptions(argv));
        }
        if (command.equals("list") && (words.size() < 2 || !LISTS.contains(words.get(1)))) {
            throw usage(words.size() < 2 ? "'list' needs what to list. With --fleet: 'list loggers', 'list handlers' "
                    + "or 'list rules'.\n" + Parser.PROMPT_HINT : "'list " + words.get(1) + "' isn't available on managed nodes (#10). "
                    + "Reads with --fleet: " + READS_AVAILABLE + ".");
        }
        Invocation invocation = Parser.parse(rest.toArray(String[]::new), false);
        if (invocation.help()) {
            return null;
        }
        if (invocation.command() == null || invocation.command() instanceof Standalone) {
            throw usage("'" + String.join(" ", words) + "' isn't available with --fleet. Reads with --fleet: "
                    + READS_AVAILABLE + ".");
        }
        boolean json = rest.contains("--json");
        // M12: a vendor defaults file is one application's, so it comes from one node, shown as it is
        Command read = words.get(0).equals("export") ? new FleetReads.OneNode(invocation.command())
                : invocation.command();
        return new Request(fleet, null, DEFAULT_WAIT, json, yes, invocation.debug(), pid, hub, read, node, null,
                List.of());
    }

    private static final Set<String> VALUE_OPTIONS = Set.of("--fleet", "--node", "--wait", "--hub", "--pid",
            "--reason", "--message-contains", "--message-contains-ignore-case", "--throwable",
            "--throwable-message-contains", "--below", "--sample-full", "--frames");

    /** The options a change may carry, {@code null} (or {@code false}) when not given. */
    private static final class Options {
        String reason;
        String message;
        boolean ignoreCase;
        boolean clearMessage;
        String throwable;
        boolean clearThrowable;
        String throwableMessage;
        boolean clearThrowableMessage;
        Boolean anyCause;
        String below;
        Boolean sampleFull;
        Long sampleEveryMillis;
        Integer frames;
        Boolean collapseCauses;
        boolean includeSticky;
        boolean keepHandlers;
        boolean force;

        boolean anyRulePart() {
            return message != null || clearMessage || throwable != null || clearThrowable || throwableMessage != null
                    || clearThrowableMessage || anyCause != null || below != null || sampleFull != null
                    || frames != null || collapseCauses != null;
        }

        boolean anyClear() {
            return clearMessage || clearThrowable || clearThrowableMessage || Boolean.FALSE.equals(anyCause)
                    || Boolean.FALSE.equals(collapseCauses);
        }
    }

    private static FleetChange change(List<String> words, Options o, String operator, String requestId) {
        String command = words.get(0);
        String noun = words.size() > 1 ? words.get(1) : "";
        List<String> rest = words.subList(Math.min(2, words.size()), words.size());
        String key = command + " " + noun;
        if (words.size() < 2 && Set.of("set", "reset", "add", "alter").contains(command)) {
            throw usage("'" + command + "' needs what to change. With --fleet: " + AVAILABLE + "."
                    + (command.equals("set") || command.equals("reset") ? "\n" + Parser.PROMPT_HINT : ""));
        }
        if (!key.equals("set logger") && !key.equals("add rule") && !key.equals("alter rule") && o.anyRulePart()) {
            throw usage("the rule options apply only to 'add rule drop', 'add rule trim' or 'alter rule'.");
        }
        if (o.includeSticky && !command.equals("reset")) {
            throw usage("--include-sticky applies only to 'reset'.");
        }
        if (o.keepHandlers && !key.equals("set logger")) {
            throw usage("--keep-handlers applies only to 'set logger'.");
        }
        if (o.force && !key.equals("set logger")) {
            throw usage("--force applies only to 'set logger'.");
        }
        boolean storms = key.equals("enable storms") || key.equals("disable storms");
        if (o.reason != null && !(key.equals("set logger") || key.equals("set handler") || key.equals("add rule")
                || key.equals("alter rule") || storms)) {
            throw usage("--reason applies only to 'set logger', 'set handler', 'add rule', 'alter rule' or "
                    + "'enable|disable storms'.");
        }
        switch (key) {
            case "set logger" -> {
                if (o.anyRulePart()) {
                    throw usage("the rule options apply only to 'add rule drop', 'add rule trim' or 'alter rule'.");
                }
                if (rest.size() < 2) {
                    throw usage("'set logger' needs <logger> <level> [for <duration> | sticky].\n" + Parser.PROMPT_HINT);
                }
                String logger = rest.get(0);
                String level = Parser.parseLevel(rest.get(1));
                if (Commands.isTrailingWildcard(logger)) {
                    throw usage(trailingWildcard(logger, level));
                }
                Parser.TierChoice tier = fleetTier(Parser.resolveTier(rest.subList(2, rest.size())));
                // a pattern is matched against the nodes' loggers before saving (M7), in save()
                return FleetChange.setLevels(List.of(logger), level, tierOf(tier), forMillis(tier), o.keepHandlers,
                        o.force, o.reason, operator, requestId);
            }
            case "set handler" -> {
                if (rest.size() < 2) {
                    throw usage("'set handler' needs <name> <level>|AUTO [for <duration> | sticky].\n"
                            + Parser.PROMPT_HINT);
                }
                String level = rest.get(1).equalsIgnoreCase("AUTO") ? "AUTO" : Parser.parseLevel(rest.get(1));
                Parser.TierChoice tier = fleetTier(Parser.resolveTier(rest.subList(2, rest.size())));
                return FleetChange.setHandler(rest.get(0), level, tierOf(tier), forMillis(tier), o.reason, operator,
                        requestId);
            }
            case "reset handler" -> {
                if (rest.size() != 1) {
                    throw usage("'reset handler' needs exactly one handler."
                            + (rest.isEmpty() ? "\n" + Parser.PROMPT_HINT : ""));
                }
                return FleetChange.resetHandler(rest.get(0), o.includeSticky, operator, requestId);
            }
            case "reset logger" -> {
                if (rest.size() != 1) {
                    throw usage("'reset logger' needs exactly one logger."
                            + (rest.isEmpty() ? "\n" + Parser.PROMPT_HINT : ""));
                }
                // a pattern is matched against the fleet's own settings before saving (M7), in save()
                return FleetChange.resetLogger(rest.get(0), o.includeSticky, operator, requestId);
            }
            // M11: a fleet setting like any other, so 'for 4h' when no tier is given, not one JVM's 'session'
            case "enable storms", "disable storms" -> {
                Parser.TierChoice tier = fleetTier(Parser.resolveTier(rest));
                return FleetChange.storms(command.equals("enable"), tierOf(tier), forMillis(tier), o.reason, operator,
                        requestId);
            }
            case "set default-handler" -> {
                if (rest.isEmpty()) {
                    throw usage("'set default-handler' needs one or more handler names.\n" + Parser.PROMPT_HINT);
                }
                return FleetChange.setDefaultHandlers(List.copyOf(new java.util.LinkedHashSet<>(rest)), operator,
                        requestId);
            }
            case "reset default-handler" -> {
                if (!rest.isEmpty()) {
                    throw usage("'reset default-handler' takes no arguments.");
                }
                return FleetChange.resetDefaultHandlers(operator, requestId);
            }
            case "reset loggers", "reset rules", "reset handlers" -> {
                if (!rest.isEmpty()) {
                    throw usage("'" + key + "' takes no arguments.");
                }
                return FleetChange.resetAll(switch (noun) {
                    case "loggers" -> FleetChange.Kind.RESET_LOGGERS;
                    case "handlers" -> FleetChange.Kind.RESET_HANDLERS;
                    default -> FleetChange.Kind.RESET_RULES;
                }, o.includeSticky, operator, requestId);
            }
            case "reset rule" -> {
                if (rest.size() != 1) {
                    throw usage("'reset rule' needs exactly one id."
                            + (rest.isEmpty() ? "\n" + Parser.PROMPT_HINT : ""));
                }
                return FleetChange.resetRule(rest.get(0), o.includeSticky, operator, requestId);
            }
            case "add rule" -> {
                return addRule(rest, o, operator, requestId);
            }
            case "alter rule" -> {
                if (rest.isEmpty()) {
                    throw usage("'alter rule' needs the id of the rule to change.\n" + Parser.PROMPT_HINT);
                }
                Parser.TierChoice tier = rest.size() > 1 ? fleetTier(Parser.resolveTier(rest.subList(1, rest.size())))
                        : null;
                if (!o.anyRulePart() && tier == null && o.reason == null) {
                    throw usage("'alter rule' needs something to change: a matcher option, --below, an action "
                            + "option, a tier, or --reason.\n" + Parser.PROMPT_HINT);
                }
                bothForms(o);
                return new FleetChange(FleetChange.Kind.ALTER_RULE, null, null, rest.get(0), null, o.message,
                        o.ignoreCase, o.clearMessage, o.throwable, o.clearThrowable, o.throwableMessage,
                        o.clearThrowableMessage, o.anyCause, o.below, o.sampleFull, o.sampleEveryMillis, o.frames,
                        o.collapseCauses, tier == null ? null : tierOf(tier), tier == null ? null : forMillis(tier),
                        false, o.reason, operator, requestId);
            }
            default -> throw usage("'" + String.join(" ", words.subList(0, Math.min(2, words.size())))
                    + "' isn't available on managed nodes (#10). With --fleet: " + AVAILABLE + "; and the reads "
                    + READS_AVAILABLE + ".");
        }
    }

    private static FleetChange addRule(List<String> rest, Options o, String operator, String requestId) {
        if (rest.isEmpty() || !(rest.get(0).equals("drop") || rest.get(0).equals("trim"))) {
            throw usage("'add rule' needs 'drop' or 'trim': 'add rule drop <logger> ...' or 'add rule trim <logger> "
                    + "...'.\n" + Parser.PROMPT_HINT);
        }
        boolean drop = rest.get(0).equals("drop");
        if (rest.size() < 2) {
            throw usage("'add rule " + rest.get(0) + "' needs <logger>.\n" + Parser.PROMPT_HINT);
        }
        if (o.anyClear()) {
            throw usage("the --no- options apply only to 'alter rule'.");
        }
        String logger = exactLogger(rest.get(1));
        Parser.TierChoice tier = fleetTier(rest.size() > 2 ? Parser.resolveTier(rest.subList(2, rest.size()))
                : Questions.DEFAULT_TIER);
        if (drop && o.message == null && o.throwable == null && o.throwableMessage == null) {
            throw usage("'add rule drop' needs at least one content matcher (--message-contains, "
                    + "--message-contains-ignore-case, --throwable, or --throwable-message-contains) -- use 'set "
                    + "logger' to change a logger's level instead.\n" + Parser.PROMPT_HINT);
        }
        if (drop && (o.frames != null || o.collapseCauses != null)) {
            throw usage("--frames / --collapse-causes apply only to 'add rule trim' or 'alter rule'.");
        }
        if (!drop && o.sampleFull != null) {
            throw usage("--sample-full / --no-sample-full apply only to 'add rule drop' or 'alter rule'.");
        }
        // The defaults logctl applies on one JVM, filled in here so the hub stores what was meant.
        String below = o.below != null ? o.below : Parser.parseBelowLevel("ERROR");
        Boolean sampleFull = drop ? !Boolean.FALSE.equals(o.sampleFull) : null;
        Long sampleEvery = drop && sampleFull ? (o.sampleEveryMillis != null ? o.sampleEveryMillis
                : SampleFullPolicy.DEFAULT_INTERVAL.toMillis()) : null;
        Integer frames = drop ? null : o.frames != null ? o.frames : 0;
        Boolean collapse = drop ? null : Boolean.TRUE.equals(o.collapseCauses);
        return new FleetChange(FleetChange.Kind.ADD_RULE, logger, null, null,
                drop ? Setting.Kind.DROP : Setting.Kind.TRIM, o.message, o.ignoreCase, false, o.throwable, false,
                o.throwableMessage, false, o.anyCause, below, sampleFull, sampleEvery, frames, collapse, tierOf(tier),
                forMillis(tier), false, o.reason, operator, requestId);
    }

    private static void bothForms(Options o) {
        if ((o.message != null && o.clearMessage) || (o.throwable != null && o.clearThrowable)
                || (o.throwableMessage != null && o.clearThrowableMessage)) {
            throw usage("an option and its --no- form can't both be given.");
        }
    }

    /** A rule names its logger exactly, with --fleet as in this release's M7, which takes patterns for levels only. */
    private static String exactLogger(String logger) {
        if (Commands.isPattern(logger)) {
            throw usage("'" + logger + "' is a pattern, and a fleet's rule names one logger exactly.");
        }
        return logger;
    }

    /** One JVM's refusal of {@code com.acme.*} (pattern-selection-semantics.md Decision #5), in its words. */
    private static String trailingWildcard(String target, String level) {
        String ancestor = target.substring(0, target.length() - 2);
        String header = "'" + target + "': a trailing wildcard isn't accepted for a level-setting command.";
        if (Commands.isPattern(ancestor)) {
            return header + " '" + ancestor + "' still matches more than one logger with no common ancestor to set "
                    + "instead: set the ones you want by their own exact names.";
        }
        return header + " Every descendant of '" + ancestor + "' already inherits its level: set '" + ancestor + "' "
                + "instead, e.g. 'set logger " + ancestor + " " + level + "'.";
    }

    static Parser.TierChoice fleetTier(Parser.TierChoice tier) {
        if (tier.tierName().equals("SESSION")) {
            throw usage("A fleet setting is 'for <duration>' or 'sticky', never 'session' (#7): a node's session "
                    + "ends with its JVM, and the hub's settings outlive it.");
        }
        return tier;
    }

    private static Setting.Tier tierOf(Parser.TierChoice tier) {
        return tier.tierName().equals("STICKY") ? Setting.Tier.STICKY : Setting.Tier.FOR;
    }

    private static Long forMillis(Parser.TierChoice tier) {
        return tier.tierName().equals("FOR") ? Duration.ofSeconds(tier.forSeconds()).toMillis() : null;
    }

    private static CliError usage(String message) {
        return new CliError(CliError.USAGE, message);
    }

    // ---- running

    /** The fleet's name as the hub has it; exit 2, suggesting similar names, when it has no such fleet (#17). */
    static String knownFleet(HubStatusData status, String asked) {
        requireServing(status);
        List<String> similar = new ArrayList<>();
        for (HubFleetData fleet : status.getFleets()) {
            if (Names.key(fleet.getName()).equals(Names.key(asked))) {
                return fleet.getName();
            }
            if (Names.similar(fleet.getName(), asked)) {
                similar.add(fleet.getName());
            }
        }
        StringBuilder message = new StringBuilder("Hub " + status.getName() + " has no fleet " + asked + ".");
        if (!similar.isEmpty()) {
            message.append(" Did you mean ").append(String.join(" or ", similar)).append('?');
        } else if (!status.getFleets().isEmpty()) {
            message.append(" Its fleets: ").append(String.join(", ",
                    status.getFleets().stream().map(HubFleetData::getName).toList())).append('.');
        } else {
            message.append(" It has no fleets yet: a fleet is made when its first node connects.");
        }
        throw new CliError(CliError.USAGE, message.toString());
    }

    /**
     * Exit 9 when the hub isn't serving (C7): in maintenance it hasn't loaded its fleets, so "no such fleet" would be
     * wrong, and it would refuse the change or read anyway.
     */
    static void requireServing(HubStatusData status) {
        if (!status.getState().equals(HubStatusData.SERVING)) {
            throw new CliError(CliError.UNAVAILABLE, "Hub " + status.getName() + " is in maintenance, not answering "
                    + "nodes, so nothing was done. 'logctl hub status' says why.");
        }
    }

    /**
     * The fleet to change when {@code --fleet} wasn't given (#17): asked for on a terminal, otherwise exit 2 naming
     * the fleets.
     */
    static String askFleet(HubStatusData status, Prompter question) {
        requireServing(status);
        List<HubFleetData> fleets = status.getFleets();
        if (fleets.isEmpty()) {
            throw usage("Hub " + status.getName() + " has no fleets yet: a fleet is made when its first node connects.");
        }
        if (question == null) {
            throw usage("Name the fleet to change with --fleet <name>. Hub " + status.getName() + "'s fleets: "
                    + String.join(", ", fleets.stream().map(HubFleetData::getName).toList()) + ".");
        }
        PrintStream out = question.out();
        out.println("Hub " + status.getName() + " has " + fleets.size() + (fleets.size() == 1 ? " fleet:" : " fleets:"));
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < fleets.size(); i++) {
            HubFleetData fleet = fleets.get(i);
            rows.add(List.of(Integer.toString(i + 1), fleet.getName(), Integer.toString(fleet.getNodes())));
        }
        out.println(Format.table(List.of("#", "FLEET", "NODES"), rows).indent(2).stripTrailing());
        for (String warning : similarNames(fleets)) {
            out.println(warning);
        }
        while (true) {
            String answer;
            try {
                answer = question.ask("", "Which fleet? (a number or a name; Enter to cancel)");
            } catch (Prompter.Cancelled endOfInput) {
                answer = "";
            }
            if (answer.isEmpty()) {
                throw usage("No fleet chosen: nothing was changed.");
            }
            for (int i = 0; i < fleets.size(); i++) {
                HubFleetData fleet = fleets.get(i);
                if (answer.equals(Integer.toString(i + 1)) || Names.key(fleet.getName()).equals(Names.key(answer))) {
                    out.println("Using fleet " + fleet.getName() + " — pass --fleet " + fleet.getName()
                            + " to skip this question.");
                    out.println();
                    return fleet.getName();
                }
            }
            out.println("'" + answer + "' isn't in the list.");
        }
    }

    static int listFleets(HubStatusData status, boolean json, PrintStream out) {
        List<String> warnings = similarNames(status.getFleets());
        if (json) {
            Map<String, Object> doc = new LinkedHashMap<>();
            doc.put("hub", status.getName());
            List<Object> fleets = new ArrayList<>();
            for (HubFleetData fleet : status.getFleets()) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("name", fleet.getName());
                row.put("available", fleet.isAvailable());
                row.put("revision", fleet.getRevision());
                row.put("settings", (long) fleet.getSettings());
                row.put("nodes", (long) fleet.getNodes());
                if (!fleet.isAvailable()) {
                    row.put("reason", fleet.getReason());
                }
                fleets.add(row);
            }
            doc.put("fleets", fleets);
            doc.put("warnings", new ArrayList<Object>(warnings));
            out.println(Json.write(doc));
            return CliError.OK;
        }
        if (!status.getState().equals(HubStatusData.SERVING)) {
            out.println("Hub " + status.getName() + " is in maintenance, not answering nodes: 'logctl hub status' says "
                    + "why.");
            if (status.getFleets().isEmpty()) {
                return CliError.OK;
            }
        } else if (status.getFleets().isEmpty()) {
            out.println("Hub " + status.getName() + " has no fleets yet: a fleet is made when its first node "
                    + "connects.");
            return CliError.OK;
        }
        List<List<String>> rows = new ArrayList<>();
        for (HubFleetData fleet : status.getFleets()) {
            rows.add(List.of(fleet.getName(), fleet.isAvailable() ? Long.toString(fleet.getRevision()) : "-",
                    Integer.toString(fleet.getSettings()), Integer.toString(fleet.getNodes()),
                    fleet.isAvailable() ? "available" : "unavailable: " + fleet.getReason()));
        }
        out.println(Format.table(List.of("FLEET", "REVISION", "SETTINGS", "NODES", "STATE"), rows).stripTrailing());
        for (String warning : warnings) {
            out.println(warning);
        }
        return CliError.OK;
    }

    /** One line for each pair of fleets whose names look alike (#17). */
    static List<String> similarNames(List<HubFleetData> fleets) {
        List<String> warnings = new ArrayList<>();
        for (int i = 0; i < fleets.size(); i++) {
            for (int j = i + 1; j < fleets.size(); j++) {
                String a = fleets.get(i).getName();
                String b = fleets.get(j).getName();
                if (Names.similar(a, b)) {
                    warnings.add("Fleets " + a + " and " + b + " have similar names: if they were meant to be one "
                            + "fleet, a node's --hub address names the wrong one.");
                }
            }
        }
        return warnings;
    }

    private static String changeJson(Request request) {
        return changeJson(request.change());
    }

    private static String changeJson(FleetChange change) {
        try {
            return Json.write(change.toJson());
        } catch (JsonException e) {
            throw new CliError(CliError.USAGE, "logctl: " + e.getMessage());
        }
    }

    private static int change(HubControlMXBean hub, String fleet, Request request, PrintStream out) {
        return awaitAndShow(hub, save(hub, fleet, request), request, out);
    }

    /**
     * Saves one change on the hub, with what {@code logctl} adds around a handler's: the name checked first (M2), and
     * the quieting warning or the follow note among the change's notes, so that {@code --json} carries them too.
     */
    private static HubChangeData save(HubControlMXBean hub, String fleet, Request request) {
        List<String> notes = List.of();
        FleetChange change = request.change();
        switch (change.kind()) {
            case SET_HANDLER -> notes = checkHandlers(hub, fleet, List.of(change.handler()), change.level());
            case SET_DEFAULT_HANDLERS -> notes = checkHandlers(hub, fleet, change.handlers(), null);
            case SET_LEVEL -> change = matchOnNodes(hub, fleet, change, request.yes());
            case RESET_LOGGER -> change = matchInSettings(hub, fleet, change);
            default -> {
                // saved as given
            }
        }
        HubChangeData done = hub.change(fleet, changeJson(change));
        if (done.isSaved() && !notes.isEmpty()) {
            List<String> all = new ArrayList<>(done.getNotes());
            all.addAll(notes);
            done = new HubChangeData(done.getFleet(), done.getRevision(), true, done.getRequest(), done.getChanges(),
                    all, done.getRuleId());
        }
        if (!done.isSaved() && request.change().kind() == FleetChange.Kind.RESET_HANDLER) {
            done = withFollowNote(hub, fleet, done, request.change().handler());
        }
        return done;
    }

    /**
     * Refuses a handler no connected node has (doc/specs/hub-more-commands.md M2): a typing mistake never reaches the
     * fleet. With no node to ask, or none answering, the change is saved, and that is said.
     *
     * @return notes for the change: that the name wasn't checked, or the warning one JVM gives when a handler is
     *         quieted (#16), for the fleet as a whole: a managed node's logger levels are the fleet's, so they are
     *         read from the hub
     */
    static List<String> checkHandlers(HubControlMXBean hub, String fleet, List<String> handlers, String level) {
        List<List<HandlerInfoData>> answers;
        int connected;
        try (FleetMode mode = new FleetMode(hub, fleet, List.of(), new PrintStream(PrintStream.nullOutputStream()))) {
            connected = mode.connected();
            answers = connected == 0 ? List.of() : mode.each(LevelControlMXBean::listHandlers);
        }
        if (answers.isEmpty()) {
            return List.of((connected == 0 ? "No node of fleet " + fleet + " is connected"
                    : "No node of fleet " + fleet + " answered") + ", so " + (handlers.size() == 1 ? "the name "
                    + handlers.get(0) + " wasn't" : "the names " + String.join(", ", handlers) + " weren't")
                    + " checked.");
        }
        java.util.Map<String, Integer> names = new java.util.TreeMap<>();
        boolean levels = false;
        for (List<HandlerInfoData> rows : answers) {
            java.util.Set<String> here = new java.util.TreeSet<>();
            for (HandlerInfoData row : rows) {
                levels = true;
                here.add(row.getRef());
            }
            here.forEach(name -> names.merge(name, 1, Integer::sum));
        }
        if (!levels) {
            throw usage("The handlers of fleet " + fleet + " have no level of their own, so there is nothing to set. "
                    + "Nothing was changed.");
        }
        // ALL_HANDLERS and DEFAULT_HANDLERS can be set, but aren't members of the default handlers, as on one JVM
        boolean groups = level != null;
        List<String> unknown = new ArrayList<>();
        for (String handler : handlers) {
            boolean group = handler.equals(HandlerRef.ALL_HANDLERS.value())
                    || handler.equals(HandlerRef.DEFAULT_HANDLERS.value());
            if (!names.containsKey(handler) || group && !groups) {
                unknown.add(handler);
            }
        }
        if (unknown.isEmpty()) {
            return level == null ? List.of() : squelched(hub, fleet, handlers.get(0), level, answers);
        }
        List<String> listed = new ArrayList<>();
        names.forEach((name, count) -> {
            if (!name.equals(HandlerRef.ALL_HANDLERS.value()) && !name.equals(HandlerRef.DEFAULT_HANDLERS.value())) {
                listed.add(count == answers.size() ? name : name + " (" + count + " of " + answers.size() + " nodes)");
            }
        });
        throw usage("No node of fleet " + fleet + " has a handler named '" + String.join("', '", unknown)
                + "'. Its handlers: " + String.join(", ", listed) + ". Nothing was changed.");
    }

    /**
     * A pattern in {@code set logger}, matched against the loggers of every connected node and saved as their exact
     * names, in one revision (doc/specs/hub-more-commands.md M7): what a pattern means on one JVM. In a script it needs
     * {@code --yes}, as there; a node that doesn't answer leaves the match unknown, so nothing is changed.
     */
    private static FleetChange matchOnNodes(HubControlMXBean hub, String fleet, FleetChange change, boolean yes) {
        String pattern = change.logger();
        if (pattern == null || !Commands.isPattern(pattern)) {
            return change;
        }
        try {
            org.logaperture.core.NameFilter.compile(pattern); // the operator's mistake, not the nodes' (Instances)
        } catch (IllegalArgumentException e) {
            throw usage(e.getMessage());
        }
        List<String> matches;
        try (FleetMode mode = new FleetMode(hub, fleet, List.of(), new PrintStream(PrintStream.nullOutputStream()))) {
            int connected = mode.connected();
            if (connected == 0) {
                throw new CliError(CliError.NO_JVM, "No node of fleet " + fleet + " is connected, so '" + pattern
                        + "' matches nothing yet. Nothing was changed; name the loggers exactly to set them now.");
            }
            List<List<LoggerInfoData>> answers = mode.each(agent -> agent.listLoggers(pattern));
            if (answers.size() < connected) {
                throw new CliError(CliError.MIXED, (connected - answers.size()) + " of " + connected + " nodes of "
                        + "fleet " + fleet + " didn't answer, so what '" + pattern + "' matches isn't known. Nothing "
                        + "was changed; try again, or name the loggers exactly.");
            }
            java.util.Set<String> names = new java.util.TreeSet<>();
            answers.forEach(rows -> rows.forEach(row -> names.add(row.getName())));
            matches = List.copyOf(names);
        }
        if (matches.isEmpty()) {
            throw usage("'" + pattern + "' matches no logger on the nodes of fleet " + fleet + ". Nothing was changed.");
        }
        if (matches.size() > FleetChange.MAX_LOGGERS) {
            throw usage("'" + pattern + "' matches " + matches.size() + " loggers; one change sets at most "
                    + FleetChange.MAX_LOGGERS + ". Nothing was changed: narrow the pattern.");
        }
        if (!yes) {
            throw usage("'" + pattern + "' matches " + matches.size() + " currently-known logger"
                    + (matches.size() == 1 ? "" : "s") + ". Pass --yes to apply " + change.level() + " to all of them "
                    + "non-interactively (this affects only loggers that exist right now).");
        }
        return FleetChange.setLevels(matches, change.level(), change.tier(), change.forMillis(), change.keepHandlers(),
                change.force(), change.reason(), change.operator(), change.request());
    }

    /**
     * A pattern in {@code reset logger}, matched against the fleet's own settings on the hub (M7): no node is needed.
     * No match is the hub's "has no fleet settings", as for an exact name.
     */
    private static FleetChange matchInSettings(HubControlMXBean hub, String fleet, FleetChange change) {
        String pattern = change.logger();
        if (pattern == null || !Commands.isPattern(pattern)) {
            return change;
        }
        java.util.function.Predicate<String> matches;
        try {
            matches = org.logaperture.core.NameFilter.compile(pattern);
        } catch (IllegalArgumentException e) {
            throw usage(e.getMessage());
        }
        LevelControlMXBean settings = FleetSettings.agent(hub, fleet);
        java.util.Set<String> names = new java.util.TreeSet<>();
        settings.listLoggers(null).forEach(row -> names.add(row.getName()));
        settings.listRules().forEach(rule -> names.add(rule.getLoggerName()));
        names.removeIf(matches.negate());
        if (names.isEmpty()) {
            return change;
        }
        if (names.size() > FleetChange.MAX_LOGGERS) {
            throw usage("'" + pattern + "' matches " + names.size() + " loggers the fleet sets; one change resets at "
                    + "most " + FleetChange.MAX_LOGGERS + ". Nothing was changed: narrow the pattern.");
        }
        return FleetChange.resetLoggers(List.copyOf(names), change.includeSticky(), change.operator(),
                change.request());
    }

    /**
     * The fleet's logger levels that got through {@code handler} on some node before, and won't at {@code level}: the
     * strict "handler stricter than the record" test one JVM makes (handler-floor-control.md "Squelch warning").
     */
    private static List<String> squelched(HubControlMXBean hub, String fleet, String handler, String level,
            List<List<HandlerInfoData>> answers) {
        if (level.equals("AUTO")) {
            return List.of();
        }
        org.logaperture.api.Level next = org.logaperture.api.Level.valueOf(level);
        List<org.logaperture.api.Level> before = new ArrayList<>();
        for (List<HandlerInfoData> rows : answers) {
            for (HandlerInfoData row : rows) {
                if (row.getRef().equals(handler) && row.getLevel() != null) {
                    before.add(levelOf(row.getLevel()));
                }
            }
        }
        java.util.Map<String, String> dropped = new java.util.TreeMap<>();
        try {
            for (LoggerInfoData row : FleetSettings.agent(hub, fleet).listLoggers(null)) {
                org.logaperture.api.Level logger = org.logaperture.api.Level.valueOf(row.getEffectiveLevel());
                // a handler stricter than the record drops it; an equal one doesn't
                boolean gotThrough = before.stream().anyMatch(old -> old == null || !logger.isMoreVerboseThan(old));
                if (gotThrough && logger.isMoreVerboseThan(next)) {
                    dropped.put(row.getName(), logger.name());
                }
            }
        } catch (RuntimeException e) {
            return List.of(); // a warning is a help, never the reason a change fails
        }
        if (dropped.isEmpty()) {
            return List.of();
        }
        List<String> lines = new ArrayList<>();
        if (dropped.size() == 1) {
            java.util.Map.Entry<String, String> one = dropped.entrySet().iterator().next();
            lines.add("WARN: handler " + handler + " is now " + level + " and will drop " + one.getValue()
                    + " records from " + one.getKey() + ".");
            lines.add("      To keep seeing them: logctl --fleet " + fleet + " set handler " + handler + " "
                    + one.getValue());
        } else {
            lines.add("WARN: handler " + handler + " is now " + level + " and will drop records from " + dropped.size()
                    + " loggers:");
            dropped.forEach((name, its) -> lines.add("      " + name + "   (" + its + ")"));
            String most = dropped.values().stream().map(org.logaperture.api.Level::valueOf)
                    .min(java.util.Comparator.naturalOrder()).orElseThrow().name();
            lines.add("      To keep seeing all of them: logctl --fleet " + fleet + " set handler " + handler + " "
                    + most);
        }
        return lines;
    }

    /** A handler's level as {@code list handlers} gives it; {@code null} for one this version can't compare. */
    private static org.logaperture.api.Level levelOf(String level) {
        try {
            return org.logaperture.api.Level.valueOf(level);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * {@code reset handler} on a handler the fleet sets nothing on: one that follows a raised logger stops when that
     * logger's setting ends (doc/specs/hub-more-commands.md M5), and the note says how to stop it now.
     */
    private static HubChangeData withFollowNote(HubControlMXBean hub, String fleet, HubChangeData done,
            String handler) {
        List<String> raised = new ArrayList<>();
        try {
            for (LoggerInfoData row : FleetSettings.agent(hub, fleet).listLoggers(null)) {
                raised.add(row.getName());
            }
        } catch (RuntimeException e) {
            return done; // the note is a help, not the answer
        }
        if (raised.isEmpty()) {
            return done;
        }
        List<String> notes = new ArrayList<>(done.getNotes());
        notes.add("If " + handler + " follows a logger the fleet sets (" + String.join(", ", raised) + "), it "
                + "follows until that setting ends. To stop it now, set the logger again with --keep-handlers.");
        return new HubChangeData(done.getFleet(), done.getRevision(), false, done.getRequest(), done.getChanges(),
                notes, done.getRuleId());
    }

    /** Waits for the nodes to report {@code done}, if it was saved, and shows how they stand. */
    private static int awaitAndShow(HubControlMXBean hub, HubChangeData changed, Request request, PrintStream out) {
        HubChangeData done = changed;
        HubResultsData results;
        try {
            results = done.isSaved() ? awaitNodes(hub, done, request.waitFor())
                    : hub.results(done.getFleet(), done.getRevision());
        } catch (RuntimeException e) {
            if (!done.isSaved()) {
                throw e;
            }
            // Saved: never report it as if nothing changed (exit 9). How the nodes stand is unknown.
            Throwable t = e instanceof RuntimeMBeanException wrapped && wrapped.getTargetException() != null
                    ? wrapped.getTargetException() : e;
            List<String> notes = new ArrayList<>(done.getNotes());
            notes.add("The change is saved, but the hub couldn't say how the nodes stand: "
                    + (t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName()));
            done = new HubChangeData(done.getFleet(), done.getRevision(), true, done.getRequest(), done.getChanges(),
                    notes, done.getRuleId());
            results = new HubResultsData(done.getFleet(), done.getRevision(), List.of());
            if (request.json()) {
                out.println(Json.write(changeDocument(done, results)));
            } else {
                out.print(changeText(done, results, false));
            }
            return CliError.MIXED;
        }
        if (request.json()) {
            out.println(Json.write(changeDocument(done, results)));
        } else {
            out.print(changeText(done, results));
        }
        if (!done.isSaved()) {
            return CliError.OK;
        }
        return allApplied(results) ? CliError.OK : CliError.MIXED;
    }

    /** Asks the hub how its nodes stand until every connected one has reported the revision, or {@code wait} ends. */
    private static HubResultsData awaitNodes(HubControlMXBean hub, HubChangeData done, Duration wait) {
        long deadline = System.nanoTime() + wait.toNanos();
        while (true) {
            HubResultsData results = hub.results(done.getFleet(), done.getRevision());
            boolean waiting = results.getNodes().stream().anyMatch(node -> node.isConnected()
                    && node.getState().equals(HubNodeResultData.OUT_OF_DATE));
            if (!waiting || System.nanoTime() - deadline >= 0) {
                return results;
            }
            try {
                Thread.sleep(Math.min(POLL_MILLIS, Math.max(1, (deadline - System.nanoTime()) / 1_000_000)));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return results;
            }
        }
    }

    static boolean allApplied(HubResultsData results) {
        return results.getNodes().stream().filter(HubNodeResultData::isConnected)
                .allMatch(node -> node.getState().equals(HubNodeResultData.APPLIED));
    }

    static String changeText(HubChangeData done, HubResultsData results) {
        return changeText(done, results, true);
    }

    /** @param nodesKnown whether {@code results} says how the nodes stand; when not, only the change is shown */
    static String changeText(HubChangeData done, HubResultsData results, boolean nodesKnown) {
        StringBuilder sb = new StringBuilder();
        if (!done.isSaved()) {
            sb.append("Fleet ").append(done.getFleet()).append(", revision ").append(done.getRevision())
                    .append(": nothing to change.\n");
            for (String note : done.getNotes()) {
                sb.append(note).append('\n');
            }
            return sb.toString();
        }
        sb.append("Fleet ").append(done.getFleet()).append(", revision ").append(done.getRevision())
                .append(" (saved).\n");
        for (String change : done.getChanges()) {
            sb.append("  ").append(change).append('\n');
        }
        for (String note : done.getNotes()) {
            sb.append(note).append('\n');
        }
        if (!nodesKnown) {
            return sb.toString();
        }
        int connected = 0;
        int applied = 0;
        int disconnected = 0;
        List<List<String>> rows = new ArrayList<>();
        // A name shared by two rows (a restarted instance next to its replacement, say) is shown with its id,
        // so the rows can be told apart (#463). Unlike the reads (FleetReads), which count connected nodes
        // only, this counts every row shown, disconnected ones included: that is the case it is for.
        Map<String, Integer> names = new HashMap<>();
        for (HubNodeResultData node : results.getNodes()) {
            names.merge(node.getNode(), 1, Integer::sum);
        }
        for (HubNodeResultData node : results.getNodes()) {
            if (node.isConnected()) {
                connected++;
                if (node.getState().equals(HubNodeResultData.APPLIED)) {
                    applied++;
                }
            } else {
                disconnected++;
            }
            String label = names.get(node.getNode()) > 1 ? node.getNode() + " (" + node.getId() + ")"
                    : node.getNode();
            rows.add(List.of(label, node.getState().replace('-', ' '), node.getDetail()));
        }
        if (!rows.isEmpty()) {
            sb.append(Format.table(List.of("NODE", "STATE", "DETAIL"), rows).stripTrailing()).append('\n');
        }
        if (connected == 0) {
            sb.append("No node of the fleet is connected: each gets the change when it connects.");
        } else {
            sb.append(applied).append(" of ").append(connected).append(" connected node")
                    .append(connected == 1 ? "" : "s").append(" applied it.");
        }
        if (disconnected > 0) {
            sb.append(' ').append(disconnected).append(disconnected == 1 ? " node" : " nodes")
                    .append(" disconnected.");
        }
        sb.append('\n');
        if (applied < connected) {
            sb.append("The change is saved: the nodes that didn't apply it say why above.\n");
        }
        return sb.toString();
    }

    static Map<String, Object> changeDocument(HubChangeData done, HubResultsData results) {
        Map<String, Object> doc = new LinkedHashMap<>();
        doc.put("fleet", done.getFleet());
        doc.put("revision", done.getRevision());
        doc.put("saved", done.isSaved());
        doc.put("request", done.getRequest());
        doc.put("changes", new ArrayList<Object>(done.getChanges()));
        doc.put("notes", new ArrayList<Object>(done.getNotes()));
        if (!done.getRuleId().isEmpty()) {
            doc.put("ruleId", done.getRuleId());
        }
        List<Object> nodes = new ArrayList<>();
        for (HubNodeResultData node : results.getNodes()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("node", node.getNode());
            row.put("id", node.getId());
            row.put("state", node.getState());
            row.put("detail", node.getDetail());
            row.put("connected", node.isConnected());
            row.put("revision", node.getRevision());
            nodes.add(row);
        }
        doc.put("nodes", nodes);
        return doc;
    }
}
