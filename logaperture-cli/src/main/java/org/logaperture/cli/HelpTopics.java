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

import java.util.List;

import org.logaperture.cli.HelpTopic.Option;

/**
 * The text of {@code logctl}'s help: every topic, the options every command takes, and the notes
 * that apply to all commands. {@link HelpText} prints it on the terminal and
 * {@link HelpReference} writes it as guide/reference/logctl.md (doc/specs/user-documentation.md,
 * slice 2). Edit here, then regenerate the reference page (see {@code HelpReferenceTest}).
 *
 * <p>Paragraphs and option descriptions are written unwrapped, with Markdown code spans for
 * commands and names. Synopses stay punctuation-free for the phone test
 * (doc/specs/cli-transport.md §6.2).
 */
final class HelpTopics {

    private HelpTopics() {
    }

    static final List<Option> GLOBAL_OPTIONS = List.of(
            new Option("--pid <n>", "Target this JVM instead of finding one. Without it, `logctl` uses the one "
                    + "JVM running the agent, or on a terminal lists several to pick from."),
            new Option("--target <platform>:<address>", "Run the command on every instance of a cluster instead "
                    + "of a JVM here. See `logctl help target`."),
            new Option("--reason <text>", "Why you made the change. Shown in `status` and kept in the audit trail."),
            new Option("--json", "Machine-readable output. Nothing is asked."),
            new Option("--yes", "Never ask. A pattern target takes every match."),
            new Option("--version", "Print the version and exit."),
            new Option("-h, --help", "This overview. After a command, that command's help."));

    /** Notes that apply to every command: in the overview, and on the reference page's introduction. */
    static final List<String> NOTES = List.of(
            "A tier says how long a change lasts: `session` until the JVM stops, `for <duration>` and then "
                    + "it reverts by itself, or `sticky` across restarts. A duration is a number and s, m, h or d, "
                    + "for example `for 30m`. `set` without a tier means `for 4h`: a working session, gone by "
                    + "morning.",
            "On a terminal, `list`, `set`, `reset`, `add rule` and `alter rule` ask for anything left out, "
                    + "picking loggers, handlers and rules from numbered lists, and show the full command before "
                    + "applying it.",
            "`logctl` finds the JVM on its own when exactly one is running with the agent. It works only for a "
                    + "JVM you could attach a debugger to: authorization is the operating system's. It needs a JDK, "
                    + "not just a JRE.");

    // Options shared by more than one topic.

    private static final Option INCLUDE_STICKY = new Option("--include-sticky",
            "Also revert a `sticky` change. Without it, a sticky change is skipped.");
    private static final Option TO_NATIVE = new Option("--to-native",
            "Go back to the application's own logging configuration, ignoring the vendor defaults file until "
                    + "restart. A plain `reset` undoes it.");
    private static final List<Option> RULE_MATCHERS = List.of(
            new Option("--message-contains <text>", "Match events whose message contains the text."),
            new Option("--message-contains-ignore-case <text>", "The same, ignoring case."),
            new Option("--throwable <class>", "Match events carrying an exception of exactly this type."),
            new Option("--throwable-message-contains <text>",
                    "Match events whose exception message contains the text."),
            new Option("--any-cause", "Let the exception matchers match any cause in the chain, not just the "
                    + "top exception."),
            new Option("--below <level>", "Only act on events strictly below this level. Default `ERROR`; "
                    + "`FATAL` means every level."));
    private static final List<Option> RULE_ACTION_OPTIONS = List.of(
            new Option("--sample-full <duration>", "For `drop`: let one full event through every so often, so the "
                    + "log never goes completely dark."),
            new Option("--no-sample-full", "For `drop`: never let a full event through."),
            new Option("--frames <n>", "For `trim`: stack frames to keep. Default 0."),
            new Option("--collapse-causes", "For `trim`: fold the cause chain into one summary line."));

    static final List<HelpTopic> ALL = List.of(
            new HelpTopic("list loggers", "Show loggers and their levels.",
                    List.of("logctl list loggers [filter] [--show-all]"),
                    List.of("Without `--show-all`, only loggers with an active override are shown. `--show-all` "
                                    + "shows every logger the JVM knows. With a vendor defaults file, a VENDOR column "
                                    + "shows the level it sets.",
                            "A filter is a logger-name prefix, or a pattern with a leading and/or trailing `*` "
                                    + "segment. `logctl list loggers '*.infinispan' --show-all` finds a logger when "
                                    + "the log line shows only the short category name."),
                    List.of(new Option("--show-all", "Every known logger, not just overridden ones.")),
                    List.of("logctl list loggers",
                            "logctl list loggers org.jboss --show-all",
                            "logctl list loggers '*.infinispan' --show-all")),

            new HelpTopic("list handlers", "Show handlers and their levels.",
                    List.of("logctl list handlers [--show-all]"),
                    List.of("Shows every handler you can name, its level, and any active override. Without "
                                    + "`--show-all`, only handlers with an active override are shown.",
                            "On WildFly the individual names (`CONSOLE`, `FILE`, …) appear a few seconds after "
                                    + "the server starts, whatever the application takes to deploy. Before that, and always, "
                                    + "`ALL_HANDLERS` means every handler at once."),
                    List.of(new Option("--show-all", "Every known handler, not just overridden ones.")),
                    List.of("logctl list handlers --show-all")),

            new HelpTopic("status", "Show what LogAperture has changed.",
                    List.of("logctl status"),
                    List.of("Shows the loggers and handlers with an override, and the rules, plus a line naming "
                            + "the vendor defaults file when there is one. A vendor rule is shown only once it is "
                            + "altered or switched off. Read-only.",
                            "In a clustered application, the first line names the instance it applies to: the "
                            + "Azure App Service instance, the Kubernetes pod, or `-Dlogaperture.instanceId`."),
                    List.of(),
                    List.of("logctl status", "logctl status --json")),

            new HelpTopic("set logger", "Change a logger's level.",
                    List.of("logctl set logger <target> <level> [session | for <duration> | sticky] [--force] "
                            + "[--keep-handlers]"),
                    List.of("Changes the level until the tier says otherwise: `for 4h` unless you give one. Nothing "
                                    + "in the application's own configuration files is touched.",
                            "A target is an exact logger name, or a leading-`*` pattern like `'*.Worker'`. A pattern "
                                    + "is a one-time selection of every logger matching it now: on a terminal it "
                                    + "lists them to pick from, and `--yes` takes all of them. A logger created "
                                    + "later that would also match is not touched.",
                            "A trailing-`*` target (`'org.apache.*'`) is refused. Every descendant already inherits "
                                    + "a set ancestor's level from the logging framework, so `logctl set logger "
                                    + "org.apache DEBUG` covers `org.apache` and everything under it, present and "
                                    + "future. The exception is a descendant with a level of its own, which keeps "
                                    + "it: add `--force` to set those too. `reset logger org.apache` puts them back "
                                    + "with it.",
                            "A handler has a level of its own, and one set stricter than the new level would drop "
                                    + "the extra output. The default handlers (usually the console) follow the change "
                                    + "instead: each one that would drop it goes to `AUTO` for as long as the change "
                                    + "lasts, then back to its own level. A handler you set yourself is left as you set "
                                    + "it. For any other handler that would drop it, `set logger` names the handler "
                                    + "and the command that lowers it: see `logctl help set handler`."),
                    List.of(new Option("--force", "Also set the loggers under the target that have a level of "
                                    + "their own."),
                            new Option("--keep-handlers", "Change only the logger: the default handlers keep their "
                                    + "own level."),
                            new Option("--yes", "For a pattern target: take every match without asking.")),
                    List.of("logctl set logger com.example.demo DEBUG for 30m",
                            "logctl set logger '*.Worker' TRACE session --yes",
                            "logctl set logger com.acme TRACE --force",
                            "logctl set logger com.example.other DEBUG sticky --reason INC-42")),

            new HelpTopic("set handler", "Change a handler's own level.",
                    List.of("logctl set handler <name> <level> [session | for <duration> | sticky]",
                            "logctl set handler <name> AUTO [session | for <duration> | sticky]"),
                    List.of("Sets a handler's own level directly. It is the fix when raising a logger still shows "
                                    + "nothing because a handler is set stricter. `reset handler <name>` reverts it.",
                            "`logctl list handlers` lists the names you can use. `ALL_HANDLERS` means every handler "
                                    + "at once.",
                            "`AUTO` puts a handler into a self-adjusting mode instead of a fixed level. It follows "
                                    + "the lowest active `DEBUG` or `TRACE` logger override by itself, and goes back "
                                    + "to its native level the moment none are left. Setting a fixed level, or "
                                    + "resetting it, takes it out of `AUTO`."),
                    List.of(),
                    List.of("logctl set handler CONSOLE DEBUG for 30m",
                            "logctl set handler ALL_HANDLERS TRACE",
                            "logctl set handler CONSOLE AUTO")),

            new HelpTopic("default-handler", "Choose which handlers `DEFAULT_HANDLERS` means.",
                    List.of("logctl set default-handler <name> ...",
                            "logctl reset default-handler [--to-native]"),
                    List.of("`DEFAULT_HANDLERS` is a handler name usable anywhere `ALL_HANDLERS` is, but it means "
                                    + "a chosen set of handlers rather than every one. Until it is set, a fixed rule "
                                    + "picks the one obvious handler, usually the console.",
                            "`set default-handler FILE CONSOLE` sets an explicit membership, kept across restarts "
                                    + "like a sticky change. `reset default-handler` clears it, going back to the "
                                    + "rule."),
                    List.of(TO_NATIVE),
                    List.of("logctl set default-handler FILE CONSOLE",
                            "logctl reset default-handler")),

            new HelpTopic("reset", "Undo changes to loggers, handlers and rules.",
                    List.of("logctl reset logger <target> [--include-sticky] [--to-native]",
                            "logctl reset loggers [--include-sticky] [--to-native]",
                            "logctl reset handler <name> [--include-sticky] [--to-native]",
                            "logctl reset handlers [--include-sticky] [--to-native]",
                            "logctl reset rule <id> [--include-sticky] [--to-native]",
                            "logctl reset rules [--include-sticky] [--to-native]"),
                    List.of("`reset logger <target>` reverts whatever is overridden under that target, which may "
                                    + "be an exact name or a pattern with either wildcard shape. `reset loggers` and "
                                    + "`reset handlers` revert every overridden logger, or handler, at once. "
                                    + "`reset rule <id>` removes one rule; `reset rules` removes them all.",
                            "Every form skips a `sticky` change unless you add `--include-sticky`. Naming one sticky "
                                    + "target by its exact name is refused outright rather than doing nothing; a "
                                    + "pattern or a bulk reset leaves it in place and says so.",
                            "A reset goes back to the baseline: the vendor defaults file, when the agent was started "
                                    + "with one, otherwise the application's own logging configuration. "
                                    + "`--to-native` goes back to the application's own configuration even when "
                                    + "there is a vendor defaults file, until restart.",
                            "Rules from the vendor defaults file have `vendor:` ids. `reset rule` puts the vendor's "
                                    + "definition back after an `alter rule`, and `reset rule ... --to-native` "
                                    + "switches it off until the application restarts."),
                    List.of(INCLUDE_STICKY, TO_NATIVE),
                    List.of("logctl reset logger com.example.demo",
                            "logctl reset loggers",
                            "logctl reset loggers --include-sticky",
                            "logctl reset handler CONSOLE",
                            "logctl reset rule r3",
                            "logctl reset logger com.acme --to-native")),

            new HelpTopic("add rule", "Drop or trim a logger's events.",
                    List.of("logctl add rule drop <target> [matchers] [--below level] "
                                    + "[--sample-full duration | --no-sample-full] [session | for <duration> | sticky] "
                                    + "[--yes]",
                            "logctl add rule trim <target> [matchers] [--below level] [--frames n] "
                                    + "[--collapse-causes] [session | for <duration> | sticky] [--yes]"),
                    List.of("Attaches a rule that acts on a logger's events before they are written, instead of "
                                    + "changing its level. `drop` discards a matching event; `trim` keeps it but "
                                    + "shortens its stack trace. The rule also covers the logger's descendants.",
                            "The matchers say which events: a message substring, an exception type, an exception "
                                    + "message. `--below` bounds the levels the rule acts on. `drop` needs at least "
                                    + "one matcher; `trim` doesn't, since a level-bounded trim is a normal case.",
                            "The target takes the same shapes as for `set logger`. Rules last `for 4h` unless you "
                                    + "give a tier. `logctl list rules` shows them with their ids; `alter rule` "
                                    + "changes one and `reset rule` removes one.",
                            "Rules aren't available on Logback yet, and `trim` doesn't work on Log4j 2.25.0 to "
                                    + "2.25.3: a rule nothing in the JVM can apply is refused (exit 2). Where only some "
                                    + "applications can apply it, the rule is added and `add rule` names the others.",
                            "On a terminal, `logctl add rule` alone walks through every part, starting from a "
                                    + "logger name such as `Deployer`."),
                    concat(RULE_MATCHERS, RULE_ACTION_OPTIONS,
                            List.of(new Option("--yes", "For a pattern target: add the rule to every logger it "
                                    + "matches without asking."))),
                    List.of("logctl add rule drop com.acme.batch.Worker --message-contains \"This happens a lot\" "
                                    + "--below ERROR",
                            "logctl add rule trim com.acme.batch.Worker --below WARN",
                            "logctl add rule trim '*.AutoUpdateHelper' --throwable java.net.ConnectException "
                                    + "--frames 3 sticky")),

            new HelpTopic("alter rule", "Change a rule in place.",
                    List.of("logctl alter rule <id> [changes] [session | for <duration> | sticky]"),
                    List.of("Changes a rule and keeps its id. Give only what changes: `alter rule r3 --below WARN`. "
                                    + "The `--no-` options remove an optional part.",
                            "The rule keeps its lifetime unless you give a tier (`alter rule r3 sticky`). The action "
                                    + "and the logger can't change. `list rules --verbose` shows each rule's current "
                                    + "options.",
                            "A vendor rule (a `vendor:` id) can be altered too; it then lasts `for 4h` unless you "
                                    + "give a tier, and `reset rule` puts the vendor's definition back.",
                            "On a terminal, `logctl alter rule r3` alone shows the rule's parts to pick what to "
                                    + "change."),
                    concat(RULE_MATCHERS, RULE_ACTION_OPTIONS, List.of(
                            new Option("--no-message-contains", "Remove the message matcher."),
                            new Option("--no-throwable", "Remove the exception type matcher."),
                            new Option("--no-throwable-message-contains", "Remove the exception message matcher."),
                            new Option("--no-any-cause", "Match the top exception only."),
                            new Option("--no-collapse-causes", "Show the cause chain again."))),
                    List.of("logctl alter rule r3 --below WARN",
                            "logctl alter rule r3 --message-contains green",
                            "logctl alter rule r7 --no-throwable --throwable-message-contains \"timed out\"",
                            "logctl alter rule r3 sticky")),

            new HelpTopic("list rules", "Show the drop and trim rules.",
                    List.of("logctl list rules [--verbose]"),
                    List.of("Lists every attached rule and its id. Rules from the vendor defaults file have "
                            + "`vendor:` ids."),
                    List.of(new Option("--verbose", "Add each rule's defining options, in an EXPRESSION column.")),
                    List.of("logctl list rules", "logctl list rules --verbose")),

            new HelpTopic("recipes", "Find and apply ready-made sets of logger levels.",
                    List.of("logctl list recipes [--verbose]",
                            "logctl show recipe <id> [--from <source>]",
                            "logctl apply recipe <id> [session | for <duration> | sticky] [--from <source>] [--yes]",
                            "logctl reset recipe <id> [--include-sticky]"),
                    List.of("A recipe is a named, documented set of logger levels for watching one thing. It comes "
                                    + "from a library (`META-INF/logaperture/recipes.yaml` on its class path), from "
                                    + "the vendor defaults file, or from a file in the recipes folder "
                                    + "(`~/.logaperture/recipes`, or `-Dlogaperture.recipes=<dir>`).",
                            "`list recipes` shows what's on offer; a library's recipes appear once it has loaded. "
                                    + "`show recipe` prints what one would change.",
                            "`apply recipe` shows the changes, asks, then makes them, `for 4h` unless you give a "
                                    + "tier. Each change remembers the recipe. `reset recipe` puts back the ones you "
                                    + "haven't changed by hand since. A library's recipe only ever raises levels."),
                    List.of(new Option("--verbose", "For `list recipes`: full source paths, shadowed recipes and "
                                    + "file errors."),
                            new Option("--from <source>", "Pick among recipes that share an id."),
                            new Option("--yes", "For `apply recipe`: apply without asking."),
                            INCLUDE_STICKY),
                    List.of("logctl list recipes",
                            "logctl show recipe io.undertow:sessions",
                            "logctl apply recipe io.undertow:sessions for 30m",
                            "logctl reset recipe io.undertow:sessions")),

            new HelpTopic("doctor", "Check the logging configuration for common problems.",
                    List.of("logctl doctor"),
                    List.of("Flags common misconfigurations: unbounded file handlers, `DEBUG` or `TRACE` left on, "
                            + "the same output written twice, autoflush on a busy handler, low disk headroom. Each "
                            + "comes with a severity and, where there is an unambiguous one, the exact fix. Read-only: "
                            + "it never changes anything."),
                    List.of(),
                    List.of("logctl doctor")),

            new HelpTopic("top", "Show which loggers write the most.",
                    List.of("logctl top [--limit n]"),
                    List.of("Shows which loggers have written the most bytes since the agent started, worst first, "
                            + "with a rate, a projected daily total, and what share of that volume is stack traces. "
                            + "Read-only."),
                    List.of(new Option("--limit <n>", "Show the worst n loggers; 0 for every one tracked. "
                            + "Default 10.")),
                    List.of("logctl top", "logctl top --limit 5")),

            new HelpTopic("storms", "Detect log storms, and switch detection on and off.",
                    List.of("logctl storms [--limit n]",
                            "logctl enable storms [session | for <duration> | sticky]",
                            "logctl disable storms [session | for <duration> | sticky]"),
                    List.of("A log storm is a burst of near-identical events from one logger. `storms` lists the "
                                    + "ones storm detection has seen, each with a sample: the event that made it a "
                                    + "storm, kept in full. It only reports: nothing is suppressed.",
                            "Storm detection starts disabled. `enable storms` turns it on and `disable storms` "
                                    + "turns it off, in every context. With no tier that lasts until the JVM stops, "
                                    + "not `for 4h` as for `set`. `for 30m` switches it back after 30 minutes, and "
                                    + "`sticky` keeps it across restarts.",
                            "To have it on from the start, start the agent with "
                                    + "`-javaagent:logaperture-agent.jar=--storm-detection=on`."),
                    List.of(new Option("--limit <n>", "Show the worst n storms. Default: every one.")),
                    List.of("logctl enable storms for 30m", "logctl storms", "logctl disable storms")),

            new HelpTopic("attach", "Load the agent into a JVM that is already running.",
                    List.of("logctl attach [<pid>] [--vendor-defaults <file>] [--storm-detection on|off] "
                            + "[--agent-jar <file>]"),
                    List.of("Loads the LogAperture agent into a JVM that was started without `-javaagent`, so you "
                                    + "can use `logctl` on it without a restart. Without a PID, on a terminal, it lists "
                                    + "the JVMs it can attach to and asks which; otherwise it needs the PID.",
                            "The agent starts when the application first logs through Logback, "
                                    + "`java.util.logging` or Log4j 2, which is usually already. `attach` waits up to ten "
                                    + "seconds and says whether it is active. A JVM that already runs LogAperture is "
                                    + "left alone, and that is not an error.",
                            "An attach lasts until the JVM stops. To keep LogAperture, add `-javaagent` to its launch "
                                    + "line. A JVM started with `-XX:-EnableDynamicAgentLoading` refuses, and Java 21 "
                                    + "and later print a warning on the JVM's own standard error.",
                            "The agent jar is the one carried inside `logctl`, unless a newer one of the same major "
                                    + "version sits next to it. Loading code into another process is a bigger step than "
                                    + "the other commands: you can only do it to a JVM you could attach a debugger to."),
                    List.of(new Option("--vendor-defaults <file>", "Start the agent with this vendor defaults file."),
                            new Option("--storm-detection on|off", "Start the agent with storm detection on or off."),
                            new Option("--agent-jar <file>", "Load this agent jar instead. It must be readable by "
                                    + "the JVM you attach to, so use a path that exists inside a container.")),
                    List.of("logctl attach", "logctl attach 12345",
                            "logctl attach 12345 --vendor-defaults vendor-defaults.yaml")),

            new HelpTopic("target", "Run a command on every instance of a cluster.",
                    List.of("logctl <command> --target <where> [--instance <names>]"),
                    List.of("Runs the command on each instance and shows one result per instance, named as the "
                                    + "platform names it, using your own `az` or `kubectl` sign-in. `logctl` stores "
                                    + "no credential, and nothing else is installed on the instances.",
                            "`appservice:<resource-group>/<app>[/<slot>]` is an Azure App Service app on Linux. "
                                    + "Each instance is reached over SSH, through `az webapp create-remote-connection` "
                                    + "and the system `ssh` (OpenSSH 8.4 or later), and needs `logctl` at "
                                    + "`/home/logaperture/bin/logctl` or `/mnt/logaperture/bin/logctl`.",
                            "`k8s:[<namespace>/]<kind>/<name>` is a Kubernetes deployment, statefulset or "
                                    + "daemonset (`deploy`, `sts`, `ds`), for example `k8s:shop/deploy/orders`. Each "
                                    + "pod is reached with `kubectl exec`, and needs `logctl` on its container's "
                                    + "`PATH`. The namespace defaults to the current context's.",
                            "A command that changes something lists the instances and asks first. Without a "
                                    + "terminal, or with `--json`, it needs `--yes`. `--json` gives one document "
                                    + "with each instance's own `--json` reply inside it. The exit code is 0 when "
                                    + "every instance succeeded, the instances' code when they all failed the same "
                                    + "way, 8 for mixed results, and 9 when the instances couldn't be listed.",
                            "On a terminal, commands ask for anything left out, as on one JVM. The lists to "
                                    + "pick from cover every instance and say where they differ; one question at "
                                    + "the end applies the command shown.",
                            "`attach` and `export vendor-defaults` can't be used with `--target`, and the "
                                    + "recipe commands must be given in full. Each instance numbers its own rules, so `r1` "
                                    + "can be another rule on another one: `reset` and `alter rule` without an id list each "
                                    + "rule once and name the instances in the commands. A pod that isn't `Running` is "
                                    + "skipped and listed as such."),
                    List.of(new Option("--instance <names>", "Only these instances, comma-separated. "
                                    + "On App Service, the first characters of an instance's id are enough."),
                            new Option("--parallel <n>", "How many instances run at once. Default 8."),
                            new Option("--instance-timeout <duration>", "How long each instance has to answer. "
                                    + "Default `2m`."),
                            new Option("--container <name>", "The container `logctl` runs in. Default: the pod's "
                                    + "default container."),
                            new Option("--remote-logctl <path>", "Where `logctl` is on each instance, instead of "
                                    + "the usual places above.")),
                    // No examples: each would be another command's (status, set logger), and lead back to its topic.
                    // The guide's how-to page has them.
                    List.of()),
            new HelpTopic("hub", "Look after the LogAperture Hub on this host.",
                    List.of("logctl hub status|setup|serve [--hub <name>]",
                            "logctl hub backup|compare|restore|rebuild-list|start-empty|delete-fleet ..."),
                    List.of("Run on the hub's host, as the hub's account (for example with `sudo -u`), or with "
                                    + "`kubectl exec` in the hub's pod. `logctl` finds the hub as it finds a JVM; "
                                    + "with several hubs on one host, name one with `--hub <name>`, its `name` in "
                                    + "the hub's config file.",
                            "`status` shows whether the hub is serving or in maintenance and why, its storage, "
                                    + "its key pin for the nodes' options, and its fleets.",
                            "`setup` sets up empty storage for a new hub. It shows the disk first and asks; "
                                    + "without a terminal, or with `--json`, it needs `--yes`. It is refused once the "
                                    + "storage is set up or the folder isn't empty, and never creates the folder.",
                            "`serve` starts answering nodes after a setup or repair, or after starting the hub "
                                    + "with `--maintenance`. A hub whose storage problem goes away by itself, such "
                                    + "as a disk mounted again, serves without it.",
                            "The repairs: `backup --out <file>`, `compare <file>`, `restore <file> [--fleet "
                                    + "<name>]`, `rebuild-list [--missing <fleet>]...`, `start-empty --fleet <name>` "
                                    + "and `delete-fleet <name>`; `restore`, `start-empty` and `delete-fleet` also take "
                                    + "`--reason <text>`.",
                            "`backup` writes every fleet's settings and the fleet list to one file, taken at "
                                    + "one moment, and never over an existing file. It holds no join token or key: "
                                    + "back those up apart from it, and more strictly. `compare` shows how a backup "
                                    + "differs from the hub's settings, and changes nothing.",
                            "`restore` shows what a backup would change, asks, then makes its settings each "
                                    + "fleet's next revision, so connected nodes follow at once. A `for` setting "
                                    + "that has ended since the backup stays ended. `--fleet` restores one fleet. "
                                    + "Fleets the backup doesn't name are left as they are. Restoring the whole "
                                    + "backup also mends a missing or damaged fleet list.",
                            "`rebuild-list` writes the fleet list again from the fleet files, when it is missing, "
                                    + "damaged, or doesn't name every file. A fleet that lost its file too can't be "
                                    + "found that way: name it with `--missing` so it stays unavailable, and its "
                                    + "nodes keep their settings, rather than coming back as a new, empty fleet. "
                                    + "`start-empty` gives an unavailable fleet no settings, and its nodes remove "
                                    + "theirs. `delete-fleet` deletes a fleet with no node connected; its audit file "
                                    + "is kept.",
                            "Each repair shows what it will do and asks; without a terminal, or with `--json`, "
                                    + "it needs `--yes`. A damaged file is copied aside before it is replaced. A "
                                    + "repair made in maintenance waits for `serve`.",
                            "Exit codes: 2 for a request that doesn't apply (such as `start-empty` on an "
                                    + "available fleet), 9 when the hub is in maintenance or can't do it now, 10 "
                                    + "when a save may have happened but couldn't be confirmed (check with "
                                    + "`status`)."),
                    List.of(new Option("--hub <name>", "The hub to use, when several run on this host."),
                            new Option("--yes", "Set up or repair without asking."),
                            new Option("--out <file>", "`backup`: the file to write."),
                            new Option("--fleet <name>", "`restore`: only this fleet. `start-empty`: the fleet."),
                            new Option("--missing <fleet>", "`rebuild-list`: a fleet whose file is lost too. "
                                    + "Repeat it for each."),
                            new Option("--reason <text>", "`restore`, `start-empty` and `delete-fleet`: why, for the "
                                    + "audit records.")),
                    List.of("logctl hub status", "logctl hub setup", "logctl hub serve --hub prod-hub",
                            "logctl hub backup --out /var/backups/hub-2026-12-05.json",
                            "logctl hub restore /var/backups/hub-2026-12-05.json --fleet orders")),
            new HelpTopic("fleet", "Change or read the settings of a fleet of managed nodes.",
                    List.of("logctl --fleet <name> <change> [--wait <duration>] [--hub <name>]",
                            "logctl --fleet <name> <read> [--node <name or id>] [--hub <name>]",
                            "logctl list fleets"),
                    List.of("Run on the hub's host, as the hub's account, like `logctl hub`. The hub saves the "
                                    + "change as the fleet's next revision and sends it to every node of the fleet; "
                                    + "`logctl` then waits for the connected nodes and shows one row per node: "
                                    + "`applied`, `partly` (with what didn't apply), or `out of date`. For "
                                    + "example: `logctl --fleet orders set logger com.acme DEBUG for 30m`.",
                            "The changes: `set logger <logger> <level>`, `reset logger <logger>`, `reset "
                                    + "loggers`, `set handler <name> <level>|AUTO`, `reset handler <name>`, `reset "
                                    + "handlers`, `set default-handler <name>...`, `reset default-handler`, `add rule "
                                    + "drop|trim <logger>`, `alter rule <id>`, `reset rule <id>`, `reset rules`, "
                                    + "`enable storms` and `disable storms`, with the options they take on one JVM, "
                                    + "`--force` and `--keep-handlers` included. A tier is `for <duration>` or `sticky`, never `session`; without one "
                                    + "it is `for 4h`. A reset leaves `sticky` settings unless `--include-sticky` is "
                                    + "given; the default handlers are kept until `reset default-handler`.",
                            "A logger pattern in `set logger` is matched against the loggers of every connected "
                                    + "node, and each match is saved by its exact name, all in one revision. On a "
                                    + "terminal you pick from the matches; in a script it needs `--yes`, as on one "
                                    + "JVM, and when a node doesn't answer nothing is changed (exit 8). At most 100 "
                                    + "loggers match. A pattern in `reset logger` is matched against the fleet's own "
                                    + "settings. A rule names its logger exactly.",
                            "A handler is named as `list handlers` names it. A name no connected node has is "
                                    + "exit 2, listing the names they have; one only some have is saved, and the "
                                    + "nodes without it say so. A node that starts within a minute waits for a "
                                    + "handler that is set up late. As on one JVM, the default handlers follow a "
                                    + "raised logger unless `--keep-handlers` is given, and follow again when the "
                                    + "fleet's handler setting ends.",
                            "On a terminal, every change and `list` ask for anything left out, as on one JVM, "
                                    + "and a pattern lists the loggers it matches to pick from. The lists cover "
                                    + "every connected node and say where they differ.",
                            "Storm detection set on a fleet replaces each node's own position until the setting "
                                    + "ends, then each node goes back to the position it started with. `storms` shows "
                                    + "each node's storms by logger, level, exception and top frames, without the "
                                    + "message text or the sample: no message text goes through the hub. Open the "
                                    + "log, or use `--target`, to read them.",
                            "`export vendor-defaults` writes one node's file, as on one JVM: the node `--node` "
                                    + "names, or on a terminal the one you pick. It holds the fleet's `sticky` "
                                    + "settings; once the file ships with the application, reset them on the fleet.",
                            "The reads: `status`, `list loggers`, `list handlers`, `list rules`, `doctor`, `top`, "
                                    + "`env` and `storms`, with the options they take on one JVM. A read runs on every "
                                    + "connected node, or the one `--node` names, and shows one section per node; "
                                    + "`doctor` adds the `hub.*` checks of each node's link to the hub. With `--json` "
                                    + "it gives one document: the fleet, and each node's own `--json` output under "
                                    + "`instances`.",
                            "Without `--fleet`, on a terminal, `logctl` lists the fleets and asks; otherwise it is "
                                    + "exit 2. A name the hub doesn't know is exit 2, naming fleets with similar "
                                    + "names. `list fleets` warns about fleets whose names look alike: a node "
                                    + "with a mistyped fleet in its `--hub` address makes a fleet of its own.",
                            "The hub and every node audit the change with a request id and the operator: "
                                    + "`SUDO_USER` when run through `sudo`, otherwise your account. Put a name in "
                                    + "`--reason` where that is a shared account, as in `kubectl exec`.",
                            "Exit codes: 0 when every connected node applied the change, 8 when some didn't "
                                    + "(the change is still saved), 9 when the hub is in maintenance or the fleet is "
                                    + "unavailable (nothing changed), 10 when the hub may have saved it but couldn't "
                                    + "confirm it. A read is 0 when it worked on every node; when every node failed "
                                    + "with the same exit code, that code; otherwise 8 (a node that didn't answer "
                                    + "has no code of its own). It is 3 when no node is connected."),
                    List.of(new Option("--fleet <name>", "The fleet to change, as `list fleets` names it, in any case."),
                            new Option("--wait <duration>", "How long to wait for the nodes. Default `10s`."),
                            new Option("--node <name or id>", "Read one node: its name, or its id when two share "
                                    + "a name. Not for a change, which is for the whole fleet."),
                            new Option("--hub <name>", "The hub to use, when several run on this host."),
                            new Option("--include-sticky", "A reset removes `sticky` settings too.")),
                    // The changes' examples would lead to their own topics (set logger, add rule): see the paragraphs.
                    List.of("logctl list fleets")),
            new HelpTopic("env", "Print facts for a bug report.",
                    List.of("logctl env"),
                    List.of("Prints one block to paste into a bug report: agent and `logctl` versions, Java, the "
                            + "operating system, the detected logging backend, the detected application "
                            + "framework or container, and the instance in a clustered application. Read-only."),
                    List.of(),
                    List.of("logctl env")),

            new HelpTopic("export vendor-defaults", "Write a vendor defaults file from the current settings.",
                    List.of("logctl export vendor-defaults [--out <file>] [--force]"),
                    List.of("Writes the next vendor defaults file: the one this JVM started with, plus every "
                                    + "`sticky` change made on top of it. `session` and `for` changes are left out, "
                                    + "and so is anything reset `--to-native`.",
                            "Tune in a sandbox with `sticky`, export, then start the agent with "
                                    + "`-javaagent:logaperture-agent.jar=--vendor-defaults=<file>`."),
                    List.of(new Option("--out <file>", "Write the file there instead of to standard output."),
                            new Option("--force", "Overwrite the file if it exists.")),
                    List.of("logctl export vendor-defaults --out vendor-defaults.yaml")));

    @SafeVarargs
    private static List<Option> concat(List<Option>... parts) {
        return java.util.Arrays.stream(parts).flatMap(List::stream).toList();
    }
}
