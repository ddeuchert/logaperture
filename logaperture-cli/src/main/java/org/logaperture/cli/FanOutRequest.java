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

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * A command line with {@code --target}, split into the fan-out options and the command each instance runs
 * (doc/specs/exec-fan-out.md "The node-side command").
 *
 * @param target        where the command runs
 * @param instances     the {@code --instance} names, empty for every instance
 * @param parallel      how many instances run at once (E7)
 * @param timeout       each instance's time limit (E7)
 * @param timeoutText   the time limit as the operator gave it, for messages
 * @param container     the Kubernetes container, or {@code null} for the pod's default
 * @param remoteLogctl  the node-side {@code logctl} path, or {@code null} for the usual ones (E5)
 * @param yes           whether {@code --yes} was given
 * @param json          whether {@code --json} was given
 * @param reason        the {@code --reason} value, or {@code null}
 * @param commandArgs   the command and its own options, without {@code --yes}, {@code --reason} or any fan-out
 *                      option: what {@link Parser} checks and what each instance gets, before {@link #nodeArgs}
 * @param kind          whether the command changes something
 * @param takesYes      whether the node-side command accepts {@code --yes}
 * @param takesReason   whether the node-side command accepts {@code --reason}
 * @param reasonPatches whether {@code --reason} changes what the command acts on ({@code alter rule}'s rule
 *                      reason), rather than only describing the change
 */
record FanOutRequest(FanOutTarget target, Set<String> instances, int parallel, Duration timeout, String timeoutText,
        String container, String remoteLogctl, boolean yes, boolean json, String reason, List<String> commandArgs,
        Kind kind, boolean takesYes, boolean takesReason, boolean reasonPatches, List<String> modeOptions,
        EveryMode guided) {

    static final int DEFAULT_PARALLEL = 8;
    static final String DEFAULT_TIMEOUT = "2m";

    /** The options only fan-out understands; each takes a value. */
    static final Set<String> FAN_OUT_OPTIONS = Set.of("--target", "--instance", "--parallel", "--instance-timeout",
            "--container", "--remote-logctl");

    enum Kind { READS, CHANGES }

    /** Whether this command line runs on a target's instances rather than a local JVM. */
    static boolean isFanOut(String[] argv) {
        for (String arg : argv) {
            if (arg.equals("-h") || arg.equals("--help") || arg.equals("--version")) {
                return false; // help and the version are always local, whatever else is on the line
            }
        }
        for (int i = 0; i < argv.length; i++) {
            if (argv[i].equals("--target")) {
                return true;
            }
            if (Parser.VALUE_OPTIONS.contains(argv[i])) {
                i++;
            }
        }
        return false;
    }

    static FanOutRequest parse(String[] argv) {
        return parse(argv, false);
    }

    /**
     * @param interactive whether {@code logctl} runs on a terminal: a command with parts missing is then {@link #guided}
     *                    unless {@code --yes} or {@code --json} is given (doc/specs/guided-commands-every-mode.md)
     */
    static FanOutRequest parse(String[] argv, boolean interactive) {
        List<String> modeOptions = new ArrayList<>();
        FanOutTarget target = null;
        Set<String> instances = new LinkedHashSet<>();
        Integer parallel = null;
        String timeoutText = null;
        String container = null;
        String remoteLogctl = null;
        boolean yes = false;
        boolean json = false;
        String reason = null;
        List<String> commandArgs = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            if (FAN_OUT_OPTIONS.contains(arg) || arg.equals("--reason")) {
                if (i + 1 >= argv.length) {
                    throw usage(arg + " needs a value.");
                }
                String value = argv[++i];
                if (!arg.equals("--reason") && !arg.equals("--instance")) {
                    modeOptions.add(arg);
                    modeOptions.add(value);
                }
                switch (arg) {
                    case "--target" -> {
                        if (target != null) {
                            throw usage("only one --target.");
                        }
                        target = FanOutTarget.parse(value);
                    }
                    case "--instance" -> {
                        for (String name : value.split(",")) {
                            if (!name.isBlank()) {
                                instances.add(name.trim());
                            }
                        }
                    }
                    case "--parallel" -> parallel = positive(arg, value);
                    case "--instance-timeout" -> {
                        Durations.parse(value);
                        timeoutText = value;
                    }
                    case "--container" -> container = value;
                    case "--remote-logctl" -> remoteLogctl = value;
                    case "--reason" -> reason = value;
                    default -> throw new IllegalStateException(arg);
                }
                continue;
            }
            switch (arg) {
                case "--yes" -> yes = true;
                case "--pid" -> throw usage("--pid can't be used with --target: the command runs on the target's "
                        + "instances, each of which finds its own JVM.");
                case "--json" -> {
                    json = true;
                    commandArgs.add(arg);
                }
                default -> {
                    commandArgs.add(arg);
                    if (Parser.VALUE_OPTIONS.contains(arg) && i + 1 < argv.length) {
                        commandArgs.add(argv[++i]);
                    }
                }
            }
        }
        if (target == null) {
            throw usage("--target is missing.");
        }
        if (container != null && !target.platform().equals(FanOutTarget.KUBERNETES)) {
            throw usage("--container applies only to a k8s: target.");
        }
        if (timeoutText == null) {
            timeoutText = DEFAULT_TIMEOUT;
        }

        List<String> words = Parser.commandWords(commandArgs.toArray(String[]::new));
        String first = words.isEmpty() ? "" : words.get(0);
        String second = words.size() > 1 ? words.get(1) : "";
        Kind kind = switch (first) {
            case "list", "status", "env", "doctor", "top", "storms", "show" -> Kind.READS;
            case "set", "reset", "add", "alter", "apply", "enable", "disable" -> Kind.CHANGES;
            case "attach" -> throw usage("'attach' can't be used with --target: it starts the agent in a JVM on this "
                    + "machine.");
            case "export" -> throw usage("'export vendor-defaults' can't be used with --target: it writes a file on "
                    + "the instance.");
            case "" -> throw usage("No command given.");
            default -> null;
        };
        // Parsed first as on a terminal, for a command that asks here; any other is parsed as on a machine with no
        // terminal, so an incomplete one is a usage error rather than a question on each instance, and a wrong command
        // line fails before anything runs (exit 2).
        String[] toParse = validationArgs(commandArgs, first, second, yes, reason);
        EveryMode guided = interactive && !yes && !json
                && Parser.parse(toParse, true).command() instanceof EveryMode command && command.asks() ? command : null;
        if (guided == null) {
            Parser.parse(toParse, false);
        }
        if (kind == null) {
            throw usage("'" + first + "' can't be used with --target.");
        }
        boolean takesYes = (first.equals("set") && second.equals("logger")) || (first.equals("add")
                && second.equals("rule")) || first.equals("apply");
        boolean takesReason = (first.equals("set") && (second.equals("logger") || second.equals("handler")))
                || (first.equals("add") && second.equals("rule")) || (first.equals("alter") && second.equals("rule"))
                || first.equals("apply") || first.equals("enable") || first.equals("disable");
        if (yes && kind == Kind.READS) {
            throw usage("--yes applies only to a command that changes something.");
        }
        if (reason != null && !takesReason) {
            throw usage("--reason applies only to 'set logger', 'set handler', 'add rule', 'alter rule', "
                    + "'apply recipe', 'enable' or 'disable'.");
        }
        return new FanOutRequest(target, Set.copyOf(instances), parallel == null ? DEFAULT_PARALLEL : parallel,
                Durations.parse(timeoutText), timeoutText, container, remoteLogctl, yes, json, reason,
                List.copyOf(commandArgs), kind, takesYes, takesReason,
                first.equals("alter") && second.equals("rule"), List.copyOf(modeOptions), guided);
    }

    /** The command line {@link Parser} checks: {@code --yes} and {@code --reason} only where the command takes them. */
    private static String[] validationArgs(List<String> commandArgs, String first, String second, boolean yes,
            String reason) {
        List<String> args = new ArrayList<>(commandArgs);
        boolean parserTakesYes = (first.equals("set") && second.equals("logger")) || (first.equals("add")
                && second.equals("rule")) || first.equals("apply");
        if (yes && parserTakesYes) {
            args.add("--yes");
        }
        if (reason != null) {
            args.add("--reason");
            args.add(reason);
        }
        return args.toArray(String[]::new);
    }

    /**
     * What one instance runs, after the node-side {@code logctl}: the command, {@code --yes} when the operator gave
     * it or confirmed and the command takes it (E8), and the reason with the operator's identity added (E10).
     *
     * @param confirmed whether the operator gave {@code --yes} or answered yes
     * @param operator  the operator's platform identity, or {@code null} when the platform doesn't say
     */
    List<String> nodeArgs(boolean confirmed, String operator) {
        List<String> args = new ArrayList<>(commandArgs);
        if (confirmed && takesYes) {
            args.add("--yes");
        }
        // alter rule: --reason replaces the rule's own reason (doc/specs/alter-rule.md A2), so the operator's identity
        // is added only to a reason the operator gave, never in place of the rule's
        if (takesReason && !(reasonPatches && reason == null)) {
            String suffix = "via logctl --target" + (operator == null ? "" : ", by " + operator);
            args.add("--reason");
            args.add(reason == null ? suffix : reason + " (" + suffix + ")");
        }
        return args;
    }

    /** The logger a {@code set logger} or {@code add rule} names, for the recent loggers; {@code null} for others. */
    String setLogger() {
        List<String> words = Parser.commandWords(commandArgs.toArray(String[]::new));
        if (words.size() > 2 && words.get(0).equals("set") && words.get(1).equals("logger")) {
            return words.get(2);
        }
        return words.size() > 3 && words.get(0).equals("add") && words.get(1).equals("rule") ? words.get(3) : null;
    }

    /** remember-last-level.md M3: a {@code set logger} or {@code set handler} sent is the level used last. */
    void recordLastLevel() {
        List<String> words = Parser.commandWords(commandArgs.toArray(String[]::new));
        if (words.size() > 3 && words.get(0).equals("set")) {
            switch (words.get(1)) {
                case "logger" -> LastLevels.record(LastLevels.Kind.LOGGER, words.get(3));
                case "handler" -> LastLevels.record(LastLevels.Kind.HANDLER, words.get(3));
                default -> {
                }
            }
        }
    }

    /** The command as the confirmation names it: the command words and options, without {@code --json}. */
    String commandText() {
        StringBuilder text = new StringBuilder();
        for (String arg : commandArgs) {
            if (arg.equals("--json")) {
                continue;
            }
            if (!text.isEmpty()) {
                text.append(' ');
            }
            text.append(arg.isEmpty() || arg.chars().anyMatch(c -> Character.isWhitespace(c) || c == '\'')
                    ? "'" + arg.replace("'", "'\\''") + "'" : arg);
        }
        return text.toString();
    }

    private static int positive(String option, String value) {
        int n;
        try {
            n = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw usage(option + " value '" + value + "' is not a number.");
        }
        if (n < 1) {
            throw usage(option + " must be at least 1.");
        }
        return n;
    }

    private static CliError usage(String message) {
        return new CliError(CliError.USAGE, message);
    }
}
