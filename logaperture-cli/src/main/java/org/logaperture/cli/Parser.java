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

import org.logaperture.api.Level;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Turns {@code argv} into an {@link Invocation}. The command grammar is
 * doc/specs/cli-transport.md "Command surface"; every rejection here is a
 * {@link CliError#USAGE} (exit 2).
 */
final class Parser {

    /**
     * A bare {@code debug}/{@code set} with no tier token defaults to this —
     * a working session, gone by morning (doc/specs/cli-transport.md, "The
     * omitted case defaults to FOR 4h").
     */
    static final Duration DEFAULT_FOR = Duration.ofHours(4);

    /** doc/specs/top.md Decision #9: worst-10 by default; {@code --limit 0} shows every tracked logger. */
    static final int DEFAULT_TOP_LIMIT = 10;

    private static final Set<String> RETIRED_LEVEL_VERBS = Set.of("debug", "trace", "info", "warn", "error");

    private Parser() {
    }

    /** As {@link #parse(String[], boolean)} with no terminal attached -- nothing is ever asked. */
    static Invocation parse(String[] argv) {
        return parse(argv, false);
    }

    /**
     * @param interactive whether a terminal is attached: an incomplete {@code add rule}, {@code list},
     *                    {@code set}, {@code reset} or {@code alter rule} is then a guided command rather than a usage error
     *                    (doc/specs/guided-add-rule.md G1, doc/specs/guided-commands.md)
     */
    static Invocation parse(String[] argv, boolean interactive) {
        List<String> positionals = new ArrayList<>();
        Long pid = null;
        boolean json = false;
        boolean yes = false;
        boolean help = false;
        boolean version = false;
        boolean debug = false;
        boolean includeSticky = false;
        boolean toNative = false;
        boolean verbose = false;
        boolean showAll = false;
        String reason = null;
        Integer limit = null;
        String messageContains = null;
        boolean messageIgnoreCase = false;
        String throwableType = null;
        String throwableMessageContains = null;
        boolean anyCause = false;
        String belowLevel = null;
        Long sampleFullEveryMillis = null;
        boolean noSampleFull = false;
        Integer frames = null;
        boolean collapseCauses = false;
        boolean noMessageContains = false;
        boolean noThrowable = false;
        boolean noThrowableMessageContains = false;
        boolean noAnyCause = false;
        boolean noCollapseCauses = false;
        String outPath = null;
        boolean force = false;
        boolean keepHandlers = false;
        String from = null;
        String vendorDefaultsFile = null;
        String stormDetection = null;
        String agentJarFile = null;
        String fanOutOption = null;

        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            switch (arg) {
                case "-h", "--help" -> help = true;
                case "--version" -> version = true;
                case "--json" -> json = true;
                case "--debug" -> debug = true;
                case "--yes" -> yes = true;
                case "--include-sticky" -> includeSticky = true;
                case "--to-native" -> toNative = true;
                case "--verbose" -> verbose = true;
                case "--show-all" -> showAll = true;
                case "--any-cause" -> anyCause = true;
                case "--no-sample-full" -> noSampleFull = true;
                case "--collapse-causes" -> collapseCauses = true;
                // doc/specs/alter-rule.md "Patch semantics" (A3): clear an optional part of a rule.
                case "--no-message-contains" -> noMessageContains = true;
                case "--no-throwable" -> noThrowable = true;
                case "--no-throwable-message-contains" -> noThrowableMessageContains = true;
                case "--no-any-cause" -> noAnyCause = true;
                case "--no-collapse-causes" -> noCollapseCauses = true;
                case "--force" -> force = true;
                case "--keep-handlers" -> keepHandlers = true;
                case "--out" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--out needs a file path.");
                    }
                    outPath = argv[i];
                }
                case "--frames" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--frames needs a value.");
                    }
                    try {
                        frames = Integer.parseInt(argv[i]);
                    } catch (NumberFormatException e) {
                        throw usage("--frames value '" + argv[i] + "' is not a number.");
                    }
                    if (frames < 0) {
                        throw usage("--frames must be >= 0.");
                    }
                }
                case "--message-contains" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--message-contains needs a value.");
                    }
                    if (messageContains != null) {
                        throw usage("only one of --message-contains / --message-contains-ignore-case.");
                    }
                    messageContains = argv[i];
                }
                case "--message-contains-ignore-case" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--message-contains-ignore-case needs a value.");
                    }
                    if (messageContains != null) {
                        throw usage("only one of --message-contains / --message-contains-ignore-case.");
                    }
                    messageContains = argv[i];
                    messageIgnoreCase = true;
                }
                case "--throwable" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--throwable needs a fully-qualified exception class name.");
                    }
                    throwableType = argv[i];
                }
                case "--throwable-message-contains" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--throwable-message-contains needs a value.");
                    }
                    throwableMessageContains = argv[i];
                }
                case "--below" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--below needs a level (or FATAL).");
                    }
                    belowLevel = parseBelowLevel(argv[i]);
                }
                case "--sample-full" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--sample-full needs a duration, e.g. --sample-full 5m.");
                    }
                    sampleFullEveryMillis = Durations.parse(argv[i]).toMillis();
                }
                case "--all" -> throw usage("'reset --all' no longer exists -- use 'reset loggers' and "
                        + "'reset handlers'.");
                case "--pid" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--pid needs a process id.");
                    }
                    try {
                        pid = Long.parseLong(argv[i]);
                    } catch (NumberFormatException e) {
                        throw usage("--pid value '" + argv[i] + "' is not a number.");
                    }
                    if (pid <= 0) {
                        throw usage("--pid must be a positive process id.");
                    }
                }
                case "--reason" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--reason needs a value.");
                    }
                    reason = argv[i];
                }
                case "--vendor-defaults" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--vendor-defaults needs a file.");
                    }
                    vendorDefaultsFile = argv[i];
                }
                case "--storm-detection" -> {
                    i++;
                    if (i >= argv.length || !(argv[i].equals("on") || argv[i].equals("off"))) {
                        throw usage("--storm-detection needs 'on' or 'off'.");
                    }
                    stormDetection = argv[i];
                }
                case "--agent-jar" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--agent-jar needs a file.");
                    }
                    agentJarFile = argv[i];
                }
                case "--from" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--from needs a source, as 'logctl list recipes' shows it.");
                    }
                    from = argv[i];
                }
                case "--limit" -> {
                    i++;
                    if (i >= argv.length) {
                        throw usage("--limit needs a value.");
                    }
                    try {
                        limit = Integer.parseInt(argv[i]);
                    } catch (NumberFormatException e) {
                        throw usage("--limit value '" + argv[i] + "' is not a number.");
                    }
                }
                case "--target", "--instance", "--parallel", "--instance-timeout", "--container",
                        "--remote-logctl" -> {
                    // Fan-out options (doc/specs/exec-fan-out.md): a line with --target is run by FanOut, so they
                    // reach here only alongside --help or --version (fine), or without --target (refused below,
                    // so a forgotten --target never changes the JVM on this machine instead).
                    fanOutOption = arg;
                    i++;
                }
                default -> {
                    if (arg.startsWith("--")) {
                        throw usage("Unknown option '" + arg + "'.");
                    }
                    positionals.add(arg);
                }
            }
        }

        if (help) {
            // --help wins over everything else on the line: 'set logger --help' explains, never runs or asks.
            return Invocation.forHelp(positionals);
        }
        if (version) {
            return Invocation.forVersion();
        }
        if (fanOutOption != null) {
            throw usage(fanOutOption + " applies only with --target, which runs the command on a cluster's "
                    + "instances: see 'logctl help target'.");
        }
        if (positionals.isEmpty()) {
            throw usage("No command given.");
        }

        String command = positionals.get(0);
        List<String> rest = positionals.subList(1, positionals.size());

        if (command.equals("help")) {
            return Invocation.forHelp(rest);
        }

        if (RETIRED_LEVEL_VERBS.contains(command)) {
            String target = rest.isEmpty() ? "<target>" : rest.get(0);
            throw usage("'" + command + "' no longer exists -- use 'set logger " + target + " "
                    + command.toUpperCase(Locale.ROOT) + "'.");
        }
        if (command.equals("handler")) {
            String handlerRef = rest.isEmpty() ? "<name>" : rest.get(0);
            if (rest.size() >= 2 && rest.get(1).equals("reset")) {
                throw usage("'handler <name> reset' no longer exists -- use 'reset handler " + handlerRef + "'.");
            }
            String levelToken = rest.size() > 1 ? rest.get(1) : "<level>";
            throw usage("'handler' no longer exists -- use 'set handler " + handlerRef + " " + levelToken + "'.");
        }
        if (command.equals("levels")) {
            String filter = rest.isEmpty() ? "" : " " + rest.get(0);
            throw usage("'levels' no longer exists -- use 'list loggers" + filter + "'.");
        }
        if (command.equals("handlers")) {
            throw usage("'handlers' no longer exists -- use 'list handlers'.");
        }

        boolean isSetLogger = command.equals("set") && !rest.isEmpty() && rest.get(0).equals("logger");
        boolean isSetHandler = command.equals("set") && !rest.isEmpty() && rest.get(0).equals("handler");
        boolean isAddRule = command.equals("add") && !rest.isEmpty() && rest.get(0).equals("rule");
        boolean isAddRuleDrop = isAddRule && rest.size() >= 2 && rest.get(1).equals(AddRuleRequest.DROP);
        boolean isAddRuleTrim = isAddRule && rest.size() >= 2 && rest.get(1).equals(AddRuleRequest.TRIM);
        boolean isAddRuleUntyped = isAddRule && !isAddRuleDrop && !isAddRuleTrim;
        boolean isAlterRule = command.equals("alter") && !rest.isEmpty() && rest.get(0).equals("rule");
        boolean isApply = command.equals("apply");
        boolean isEnableDisable = command.equals("enable") || command.equals("disable");

        boolean isAttach = command.equals("attach");
        if ((vendorDefaultsFile != null || stormDetection != null || agentJarFile != null) && !isAttach) {
            throw usage("--vendor-defaults, --storm-detection and --agent-jar apply only to 'attach'.");
        }
        if (yes && !isSetLogger && !isAddRule && !isApply) {
            throw usage("--yes applies only to 'set logger', 'add rule' or 'apply recipe'.");
        }
        if (reason != null && !isSetLogger && !isSetHandler && !isAddRule && !isAlterRule && !isApply
                && !isEnableDisable) {
            throw usage("--reason applies only to 'set logger', 'set handler', 'add rule', 'alter rule', "
                    + "'apply recipe', 'enable' or 'disable'.");
        }
        if (toNative && !(command.equals("reset") && (rest.isEmpty() || List.of("logger", "loggers", "handler",
                "handlers", "default-handler", "rule", "rules").contains(rest.get(0))))) {
            throw usage("--to-native applies only to 'reset logger', 'reset loggers', 'reset handler', "
                    + "'reset handlers', 'reset default-handler', 'reset rule' and 'reset rules'.");
        }
        boolean isExport = command.equals("export");
        if (outPath != null && !isExport) {
            throw usage("--out applies only to 'export vendor-defaults'.");
        }
        if (force && !isExport && !isSetLogger) {
            throw usage("--force applies only to 'set logger' or 'export vendor-defaults --out <file>'.");
        }
        if (keepHandlers && !isSetLogger) {
            throw usage("--keep-handlers applies only to 'set logger'.");
        }
        if (force && isExport && outPath == null) {
            throw usage("--force needs --out <file> -- it allows overwriting that file.");
        }
        if (json && isExport) {
            // doc/specs/vendor-defaults-export.md X7: the output is already a structured document.
            throw usage("--json does not apply to 'export vendor-defaults' -- its output is the file itself.");
        }
        if (includeSticky && !command.equals("reset")) {
            throw usage("--include-sticky applies only to 'reset'.");
        }
        if (limit != null && !command.equals("top") && !command.equals("storms")) {
            throw usage("--limit applies only to 'top' or 'storms'.");
        }
        if (verbose && !(command.equals("list") && !rest.isEmpty()
                && (rest.get(0).equals("rules") || rest.get(0).equals("recipes")))) {
            throw usage("--verbose applies only to 'list rules' or 'list recipes'.");
        }
        if (from != null && !isApply && !(command.equals("show") && !rest.isEmpty() && rest.get(0).equals("recipe"))) {
            throw usage("--from applies only to 'show recipe' or 'apply recipe'.");
        }
        if (showAll && !command.equals("list")) {
            throw usage("--show-all applies only to 'list loggers' or 'list handlers'.");
        }
        if (!isAddRule && !isAlterRule) {
            if (messageContains != null || throwableType != null || throwableMessageContains != null || anyCause
                    || belowLevel != null) {
                throw usage("the rule-matcher options apply only to 'add rule drop', 'add rule trim' or "
                        + "'alter rule'.");
            }
        }
        if (!isAlterRule && (noMessageContains || noThrowable || noThrowableMessageContains || noAnyCause
                || noCollapseCauses)) {
            throw usage("--no-message-contains, --no-throwable, --no-throwable-message-contains, --no-any-cause "
                    + "and --no-collapse-causes apply only to 'alter rule'.");
        }
        if (isAddRuleUntyped && (sampleFullEveryMillis != null || noSampleFull)) {
            throw usage("--sample-full / --no-sample-full apply to drop rules -- name the type: "
                    + "'add rule drop <target> ...'.");
        }
        if (isAddRuleUntyped && (frames != null || collapseCauses)) {
            throw usage("--frames / --collapse-causes apply to trim rules -- name the type: "
                    + "'add rule trim <target> ...'.");
        }
        if (!isAddRuleDrop && !isAlterRule && !isAddRuleUntyped && (sampleFullEveryMillis != null || noSampleFull)) {
            throw usage("--sample-full / --no-sample-full apply only to 'add rule drop' or 'alter rule'.");
        }
        if (!isAddRuleTrim && !isAlterRule && !isAddRuleUntyped && (frames != null || collapseCauses)) {
            throw usage("--frames / --collapse-causes apply only to 'add rule trim' or 'alter rule'.");
        }
        if ((messageContains != null && noMessageContains) || (throwableType != null && noThrowable)
                || (throwableMessageContains != null && noThrowableMessageContains) || (anyCause && noAnyCause)
                || (collapseCauses && noCollapseCauses)) {
            throw usage("an option and its --no- form can't both be given.");
        }
        if (sampleFullEveryMillis != null && noSampleFull) {
            throw usage("only one of --sample-full / --no-sample-full.");
        }

        // doc/specs/guided-commands.md: a command missing a part asks for it only on a terminal, and
        // never with --json (its questions and a JSON document can't share stdout) or --yes.
        boolean guided = interactive && !json;

        Command resolved = switch (command) {
            case "list" -> {
                if (rest.isEmpty()) {
                    if (guided) {
                        yield new GuidedListCommand(showAll);
                    }
                    throw usage("'list' needs 'loggers [filter]', 'handlers', 'rules', or 'recipes'.\n"
                            + PROMPT_HINT);
                }
                String noun = rest.get(0);
                List<String> nounRest = rest.subList(1, rest.size());
                yield switch (noun) {
                    case "loggers" -> {
                        if (nounRest.size() > 1) {
                            throw usage("'list loggers' takes at most one filter.");
                        }
                        yield Commands.listLoggers(nounRest.isEmpty() ? null : nounRest.get(0), showAll, json);
                    }
                    case "handlers" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'list handlers' takes no arguments.");
                        }
                        yield Commands.listHandlers(showAll, json);
                    }
                    case "rules" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'list rules' takes no arguments.");
                        }
                        if (showAll) {
                            // doc/specs/rule-pipeline-foundation.md Decision #4: no distinct
                            // "overrides-only vs. full catalog" split for rules in this slice --
                            // every attached rule already is the "overridden" state.
                            throw usage("--show-all does not apply to 'list rules'.");
                        }
                        yield Commands.listRules(verbose, json);
                    }
                    case "recipes" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'list recipes' takes no arguments.");
                        }
                        if (showAll) {
                            throw usage("--show-all does not apply to 'list recipes' -- '--verbose' also lists "
                                    + "shadowed recipes.");
                        }
                        yield Commands.listRecipes(verbose, json);
                    }
                    default -> throw usage("'list' needs 'loggers [filter]', 'handlers', 'rules', or 'recipes', got '"
                            + noun + "'.");
                };
            }
            case "apply" -> {
                // doc/specs/recipes.md "logctl apply recipe", #10, B10-B12.
                if (rest.isEmpty() || (rest.size() == 1 && rest.get(0).equals("recipe"))) {
                    if (guided && !yes) {
                        yield RecipeCommands.guidedApply(reason);
                    }
                    throw usage("'apply' needs 'recipe <id>' -- 'logctl list recipes' shows them.\n" + PROMPT_HINT);
                }
                if (!rest.get(0).equals("recipe")) {
                    throw usage("'apply' needs 'recipe <id>', got '" + rest.get(0) + "'.");
                }
                TierChoice tier = resolveTier(rest.subList(2, rest.size()));
                yield RecipeCommands.apply(rest.get(1), from, reason, tier, yes, json);
            }
            case "show" -> {
                if (rest.isEmpty() || !rest.get(0).equals("recipe")) {
                    throw usage("'show' needs 'recipe <id>'.");
                }
                if (rest.size() != 2) {
                    throw usage("'show recipe' needs exactly one recipe id -- 'logctl list recipes' shows them.");
                }
                yield Commands.showRecipe(rest.get(1), from, json);
            }
            case "status" -> {
                if (!rest.isEmpty()) {
                    throw usage("'status' takes no arguments.");
                }
                yield Commands.status(json);
            }
            case "top" -> {
                if (!rest.isEmpty()) {
                    throw usage("'top' takes no arguments.");
                }
                yield Commands.top(limit == null ? DEFAULT_TOP_LIMIT : limit, json);
            }
            case "doctor" -> {
                if (!rest.isEmpty()) {
                    throw usage("'doctor' takes no arguments.");
                }
                yield Commands.doctor(json);
            }
            case "storms" -> {
                if (!rest.isEmpty()) {
                    throw usage("'storms' takes no arguments -- to turn storm detection on or off, use "
                            + "'logctl enable storms' or 'logctl disable storms'.");
                }
                yield Commands.storms(limit == null ? 0 : limit, json);
            }
            case "enable", "disable" -> {
                boolean enable = command.equals("enable");
                if (rest.isEmpty() || !rest.get(0).equals("storms")) {
                    throw usage("'" + command + "' needs what to " + command + ": 'logctl " + command
                            + " storms'.");
                }
                TierChoice tier = resolveSwitchTier(rest.subList(1, rest.size()));
                yield Commands.setStormDetection(enable, reason, tier, json);
            }
            case "attach" -> {
                if (rest.size() > 1) {
                    throw usage("'attach' takes one process id: 'logctl attach [<pid>]'.");
                }
                Long attachPid = pid;
                if (!rest.isEmpty()) {
                    long positional;
                    try {
                        positional = Long.parseLong(rest.get(0));
                    } catch (NumberFormatException e) {
                        throw usage("'attach' needs a process id, and '" + rest.get(0) + "' is not a number.");
                    }
                    if (positional <= 0) {
                        throw usage("the process id must be positive.");
                    }
                    if (pid != null && pid != positional) {
                        throw usage("the process id is given twice, as " + positional + " and as --pid " + pid + ".");
                    }
                    attachPid = positional;
                }
                yield new AttachCommand(attachPid, vendorDefaultsFile, stormDetection, agentJarFile, json);
            }
            case "env" -> {
                if (!rest.isEmpty()) {
                    throw usage("'env' takes no arguments.");
                }
                yield Commands.env(json);
            }
            case "reset" -> {
                if (rest.isEmpty()) {
                    if (guided) {
                        yield new GuidedResetCommand(null, includeSticky, toNative);
                    }
                    throw usage("'reset' needs 'logger <target>', 'loggers', 'handler <name>', 'handlers', "
                            + "'rule <id>', or 'rules'.\n" + PROMPT_HINT);
                }
                String noun = rest.get(0);
                List<String> nounRest = rest.subList(1, rest.size());
                yield switch (noun) {
                    case "logger" -> {
                        if (nounRest.isEmpty() && guided) {
                            yield new GuidedResetCommand(GuidedResetCommand.LOGGER, includeSticky, toNative);
                        }
                        if (nounRest.size() != 1) {
                            throw usage("'reset logger' needs exactly one target." + (nounRest.isEmpty() ? "\n" + PROMPT_HINT : ""));
                        }
                        yield Commands.resetLogger(nounRest.get(0), includeSticky, toNative, json);
                    }
                    case "loggers" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'reset loggers' takes no arguments.");
                        }
                        yield Commands.resetAllLoggers(includeSticky, toNative, json);
                    }
                    case "handler" -> {
                        if (nounRest.isEmpty() && guided) {
                            yield new GuidedResetCommand(GuidedResetCommand.HANDLER, includeSticky, toNative);
                        }
                        if (nounRest.size() != 1) {
                            throw usage("'reset handler' needs exactly one handler name." + (nounRest.isEmpty() ? "\n" + PROMPT_HINT : ""));
                        }
                        yield Commands.resetHandler(nounRest.get(0), includeSticky, toNative, json);
                    }
                    case "handlers" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'reset handlers' takes no arguments.");
                        }
                        yield Commands.resetAllHandlers(includeSticky, toNative, json);
                    }
                    case "rule" -> {
                        if (nounRest.isEmpty() && guided) {
                            yield new GuidedResetCommand(GuidedResetCommand.RULE, includeSticky, toNative);
                        }
                        if (nounRest.size() != 1) {
                            throw usage("'reset rule' needs exactly one id." + (nounRest.isEmpty() ? "\n" + PROMPT_HINT : ""));
                        }
                        yield Commands.resetRule(nounRest.get(0), includeSticky, toNative, json);
                    }
                    case "rules" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'reset rules' takes no arguments.");
                        }
                        yield Commands.resetAllRules(includeSticky, toNative, json);
                    }
                    case "recipe" -> {
                        // doc/specs/recipes.md #9, B11; guided per #10/B12.
                        if (nounRest.isEmpty() && guided) {
                            yield RecipeCommands.guidedReset(includeSticky);
                        }
                        if (nounRest.size() != 1) {
                            throw usage("'reset recipe' needs exactly one recipe id." + (nounRest.isEmpty() ? "\n"
                                    + PROMPT_HINT : ""));
                        }
                        yield RecipeCommands.reset(nounRest.get(0), includeSticky, json);
                    }
                    case "default-handler" -> {
                        if (!nounRest.isEmpty()) {
                            throw usage("'reset default-handler' takes no arguments.");
                        }
                        yield Commands.resetDefaultHandler(toNative, json);
                    }
                    default -> throw usage("'reset' needs 'logger <target>', 'loggers', 'handler <name>', "
                            + "'handlers', 'rule <id>', 'rules', 'default-handler', or 'recipe <id>', got '" + noun
                            + "'.");
                };
            }
            case "set" -> {
                if (rest.isEmpty()) {
                    if (guided) {
                        yield new GuidedSetCommand(null, null, null);
                    }
                    throw usage("'set' needs 'logger <target> <level>', 'handler <name> <level>', "
                            + "or 'default-handler <name> ...'.\n" + PROMPT_HINT);
                }
                String noun = rest.get(0);
                List<String> nounRest = rest.subList(1, rest.size());
                yield switch (noun) {
                    case "logger" -> {
                        if (nounRest.size() < 2) {
                            if (guided && !yes) {
                                yield Commands.setLoggerGuided(nounRest.isEmpty() ? null : nounRest.get(0), reason,
                                        force, keepHandlers);
                            }
                            throw usage("'set logger' needs <target> <level> [session | for <duration> | sticky].\n"
                                    + PROMPT_HINT);
                        }
                        TierChoice tier = resolveTier(nounRest.subList(2, nounRest.size()));
                        yield Commands.setLogger(nounRest.get(0), parseLevel(nounRest.get(1)), reason,
                                tier.tierName(), tier.forSeconds(), yes, json, force, keepHandlers);
                    }
                    case "handler" -> {
                        if (nounRest.size() < 2) {
                            if (guided) {
                                yield new GuidedSetCommand(GuidedSetCommand.HANDLER,
                                        nounRest.isEmpty() ? null : nounRest.get(0), reason);
                            }
                            throw usage("'set handler' needs <name> <level> or <name> AUTO.\n" + PROMPT_HINT);
                        }
                        String handlerRef = nounRest.get(0);
                        TierChoice tier = resolveTier(nounRest.subList(2, nounRest.size()));
                        if (nounRest.get(1).equalsIgnoreCase("auto")) {
                            yield Commands.setHandlerAuto(handlerRef, reason, tier.tierName(), tier.forSeconds(),
                                    json);
                        }
                        yield Commands.setHandlerLevel(handlerRef, parseLevel(nounRest.get(1)), reason,
                                tier.tierName(), tier.forSeconds(), json);
                    }
                    case "default-handler" -> {
                        if (nounRest.isEmpty()) {
                            if (guided) {
                                yield new GuidedSetCommand(GuidedSetCommand.DEFAULT_HANDLER, null, null);
                            }
                            throw usage("'set default-handler' needs one or more handler names -- "
                                    + "use 'reset default-handler' to clear it.\n" + PROMPT_HINT);
                        }
                        // No tier token here (doc/specs/handler-floor-control.md "Default
                        // handler group": membership is a standing config value, always
                        // persisted, not a reverting override) -- everything after
                        // "default-handler" is a handler name.
                        yield Commands.setDefaultHandlerMembers(nounRest, json);
                    }
                    default -> throw usage("'set' needs 'logger <target> <level>', 'handler <name> <level>', "
                            + "or 'default-handler <name> ...', got '" + noun + "'.");
                };
            }
            case "add" -> {
                if (!isAddRule) {
                    throw usage("'add' needs 'rule drop <target> ...' or 'rule trim <target> ...'.");
                }
                List<String> ruleRest = rest.subList(1, rest.size());
                String action = isAddRuleUntyped ? null : ruleRest.get(0);
                List<String> afterAction = isAddRuleUntyped ? ruleRest : ruleRest.subList(1, ruleRest.size());
                String target = afterAction.isEmpty() ? null : afterAction.get(0);
                List<String> tierTokens = afterAction.isEmpty() ? List.of() : afterAction.subList(1, afterAction.size());
                if (action == null && !tierTokens.isEmpty() && !List.of("session", "sticky", "for")
                        .contains(tierTokens.get(0))) {
                    // "add rule foo bar": 'foo' was surely meant as the type, not the target.
                    throw usage("'add rule' needs 'drop' or 'trim', got '" + target + "'.");
                }
                Boolean sampleFullEnabled = noSampleFull ? Boolean.FALSE
                        : sampleFullEveryMillis != null ? Boolean.TRUE : null;
                AddRuleRequest request = new AddRuleRequest(action, target, messageContains, messageIgnoreCase,
                        throwableType, throwableMessageContains, anyCause, belowLevel, sampleFullEnabled,
                        sampleFullEveryMillis, frames, collapseCauses, resolveAlterTier(tierTokens), reason, yes,
                        json);
                if (target != null && target.endsWith(".*") && (request.complete() || !interactive || yes || json)) {
                    // A trailing '.*' attached as given would be a standing wildcard; on a guided command it
                    // only picks from a subtree (guided-add-rule.md "Picking the loggers", issue #139).
                    throw usage("'add rule' rejects a trailing '.*' -- a bare name already reaches every "
                            + "descendant.");
                }
                if (!request.complete() && (!interactive || yes || json)) {
                    throw usage(missingPart(request) + "\n" + PROMPT_HINT);
                }
                yield Commands.addRule(request);
            }
            case "export" -> {
                if (rest.size() != 1 || !rest.get(0).equals("vendor-defaults")) {
                    throw usage("'export' needs 'vendor-defaults [--out <file>] [--force]'.");
                }
                yield Commands.exportVendorDefaults(outPath, force);
            }
            case "alter" -> {
                if (!isAlterRule) {
                    throw usage("'alter' needs 'rule <id> [changes] [session | for <duration> | sticky]'.");
                }
                List<String> ruleRest = rest.subList(1, rest.size());
                TierChoice tier = ruleRest.isEmpty() ? null : resolveAlterTier(ruleRest.subList(1, ruleRest.size()));
                boolean anyPart = messageContains != null || noMessageContains || throwableType != null || noThrowable
                        || throwableMessageContains != null || noThrowableMessageContains || anyCause || noAnyCause
                        || belowLevel != null || sampleFullEveryMillis != null || noSampleFull || frames != null
                        || collapseCauses || noCollapseCauses || reason != null;
                Boolean sampleFullEnabled = noSampleFull ? Boolean.FALSE : sampleFullEveryMillis != null ? Boolean.TRUE
                        : null;
                Commands.RuleAlteration alteration = new Commands.RuleAlteration(messageContains, messageIgnoreCase,
                        noMessageContains, throwableType, noThrowable, throwableMessageContains,
                        noThrowableMessageContains, anyCause ? Boolean.TRUE : noAnyCause ? Boolean.FALSE : null,
                        belowLevel, sampleFullEnabled, sampleFullEveryMillis, frames,
                        collapseCauses ? Boolean.TRUE : noCollapseCauses ? Boolean.FALSE : null, reason,
                        tier == null ? null : tier.tierName(), tier == null ? 0L : tier.forSeconds());
                if (ruleRest.isEmpty()) {
                    if (guided) {
                        // doc/specs/guided-commands.md #16: pick the rule; changes given here are kept.
                        yield new GuidedAlterRuleCommand(null, anyPart ? alteration : null);
                    }
                    throw usage("'alter rule' needs the id of the rule to change -- see 'logctl list rules'.\n"
                            + PROMPT_HINT);
                }
                if (!anyPart && tier == null) {
                    if (guided) {
                        yield new GuidedAlterRuleCommand(ruleRest.get(0), null); // #17
                    }
                    throw usage("'alter rule' needs something to change: a matcher option, --below, an action "
                            + "option, a tier, or --reason.\n" + PROMPT_HINT);
                }
                yield Commands.alterRule(ruleRest.get(0), alteration, json);
            }
            default -> throw usage("Unknown command '" + command + "'.");
        };

        return new Invocation(false, false, debug, pid, json || yes, resolved, List.of());
    }

    static final String PROMPT_HINT = "Run this in a terminal to be prompted for the missing parts.";

    /** The usage error for an incomplete {@code add rule} with no terminal to ask on -- the first missing part. */
    private static String missingPart(AddRuleRequest request) {
        if (request.action() == null) {
            return request.target() == null
                    ? "'add' needs 'rule drop <target> ...' or 'rule trim <target> ...'."
                    : "'add rule " + request.target() + "' needs the rule type first: 'add rule drop "
                            + request.target() + " ...' or 'add rule trim " + request.target() + " ...'.";
        }
        if (request.target() == null) {
            return request.action().equals(AddRuleRequest.DROP)
                    ? "'add rule drop' needs <target>, e.g. 'add rule drop com.acme.Worker --message-contains \"...\"'."
                    : "'add rule trim' needs <target>, e.g. 'add rule trim com.acme.Worker --below WARN'.";
        }
        return "'add rule drop' needs at least one content matcher (--message-contains, "
                + "--message-contains-ignore-case, --throwable, or --throwable-message-contains) -- use 'set logger' "
                + "to change a logger's level instead.";
    }

    /** The trailing {@code [session | for <duration> | sticky]} token(s). Package-private for direct testing. */
    static TierChoice resolveTier(List<String> tokens) {
        if (tokens.isEmpty()) {
            return new TierChoice("FOR", DEFAULT_FOR.toSeconds());
        }
        if (tokens.size() == 1) {
            return switch (tokens.get(0)) {
                case "session" -> new TierChoice("SESSION", 0L);
                case "sticky" -> new TierChoice("STICKY", 0L);
                case "for" -> throw usage("'for' needs a duration, e.g. for 30m.");
                default -> throw usage("Expected 'session', 'sticky' or 'for <duration>', got '" + tokens.get(0) + "'.");
            };
        }
        if (tokens.size() == 2 && tokens.get(0).equals("for")) {
            return new TierChoice("FOR", Durations.parse(tokens.get(1)).toSeconds());
        }
        throw usage("Too many arguments after the level — expected 'session', 'sticky' or 'for <duration>'.");
    }

    /**
     * {@code enable|disable storms}' trailing tier token(s) -- doc/specs/storm-detection-toggle.md.
     * None given means {@code session}, unlike {@link #resolveTier}'s {@code for 4h}: a switch has no
     * default position to revert to.
     */
    static TierChoice resolveSwitchTier(List<String> tokens) {
        return tokens.isEmpty() ? new TierChoice("SESSION", 0L) : resolveTier(tokens);
    }

    /**
     * {@code alter rule}'s trailing tier token(s): unlike {@link #resolveTier}, none given means
     * "keep the rule's lifetime" ({@code null}), not {@code for 4h} (doc/specs/alter-rule.md A6/A7).
     */
    static TierChoice resolveAlterTier(List<String> tokens) {
        return tokens.isEmpty() ? null : resolveTier(tokens);
    }

    static String parseLevel(String token) {
        try {
            return Level.valueOf(token.toUpperCase(Locale.ROOT)).name();
        } catch (IllegalArgumentException e) {
            String known = java.util.Arrays.stream(Level.values()).map(Enum::name).collect(Collectors.joining(", "));
            throw usage("Unknown level '" + token + "' — expected one of " + known + ".");
        }
    }

    /**
     * {@code --below LEVEL}, resolved to the {@link
     * org.logaperture.api.CompiledMatchers#levelAtMost()} bound that
     * excludes {@code LEVEL} itself -- doc/specs/drop-rule.md "Data model":
     * "below ERROR" means ERROR and above are spared, so the compiled bound
     * is the level one step more verbose than the one named. {@code FATAL}
     * is accepted as a pseudo-token even though {@link Level} has no such
     * member (this codebase's {@code Level} model tops out at {@code
     * ERROR}; see that spec's "Divergence from prior specs") — it resolves
     * to {@code ERROR} itself, since nothing more severe exists to spare.
     */
    static String parseBelowLevel(String token) {
        if (token.equalsIgnoreCase("FATAL")) {
            return Level.ERROR.name();
        }
        Level level = Level.valueOf(parseLevel(token));
        if (level.ordinal() == 0) {
            throw usage("'--below " + token + "' leaves nothing more verbose to drop.");
        }
        return Level.values()[level.ordinal() - 1].name();
    }

    /** The options that take a value: the word after one is its value, not a command word. */
    static final Set<String> VALUE_OPTIONS = Set.of("--out", "--frames", "--message-contains",
            "--message-contains-ignore-case", "--throwable", "--throwable-message-contains", "--below",
            "--sample-full", "--pid", "--reason", "--from", "--limit", "--vendor-defaults", "--storm-detection",
            "--agent-jar", "--target", "--instance", "--parallel", "--instance-timeout", "--container",
            "--remote-logctl", "--hub", "--fleet", "--wait");

    /**
     * The command words of a command line: everything that isn't an option or an option's value.
     * Used to point a usage error at the right help topic (doc/specs/user-documentation.md H4).
     */
    static List<String> commandWords(String[] argv) {
        List<String> words = new ArrayList<>();
        for (int i = 0; i < argv.length; i++) {
            String arg = argv[i];
            if (VALUE_OPTIONS.contains(arg)) {
                i++;
            } else if (!arg.startsWith("-")) {
                words.add(arg);
            }
        }
        return words;
    }

    private static CliError usage(String message) {
        return new CliError(CliError.USAGE, message);
    }

    /** ({@code "SESSION"}/{@code "FOR"}/{@code "STICKY"}, seconds) — {@code forSeconds} is ignored unless {@code FOR}. */
    record TierChoice(String tierName, long forSeconds) {
    }
}
