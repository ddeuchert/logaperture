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

import org.logaperture.api.DescendantLevel;
import org.logaperture.api.Level;
import org.logaperture.api.RuleExpression;
import org.logaperture.control.jmx.DescendantLevelData;
import org.logaperture.control.jmx.FollowedHandlerData;
import org.logaperture.control.jmx.HandlerFloorData;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LevelFloorData;
import org.logaperture.control.jmx.LevelOverrideData;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.SetLevelResultData;

import java.io.InputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@code logctl set logger}. {@code target} is an exact logger name or a leading-star pattern (doc/specs/
 * pattern-selection-semantics.md): on a terminal a pattern's matches are listed to pick from, as guided
 * {@code add rule} does (doc/specs/guided-commands.md #10); without one it needs {@code --yes}. With the
 * level left out on a terminal, it asks for the logger, level, lifetime and reason, prints the equivalent
 * command and confirms (#7).
 */
final class SetLoggerCommand implements EveryMode {

    private static final String INDENT = "  ";

    private final String target;
    private final String level;
    private final String reason;
    private final Parser.TierChoice tier;
    private final boolean yes;
    private final boolean json;
    private final boolean force;
    private final boolean keepHandlers;

    /**
     * @param target {@code null} in guided mode when not given: it is asked for
     * @param level  {@code null} for guided mode, which then also asks for the lifetime ({@code tier} is ignored)
     * @param force  {@code --force}: also set the loggers under each target that keep a level of their own
     *               (doc/specs/set-logger-force.md); in guided mode, given means the question isn't asked
     * @param keepHandlers {@code --keep-handlers}: only the logger changes; the default handlers don't follow
     *               (doc/specs/default-handlers-follow.md)
     */
    SetLoggerCommand(String target, String level, String reason, Parser.TierChoice tier, boolean yes, boolean json,
            boolean force, boolean keepHandlers) {
        this.target = target;
        this.level = level;
        this.reason = reason;
        this.tier = tier;
        this.yes = yes;
        this.json = json;
        this.force = force;
        this.keepHandlers = keepHandlers;
    }

    @Override
    public int run(LevelControlMXBean mbean, PrintStream out, InputStream in, boolean interactive) {
        return run(mbean, out, out, in, interactive);
    }

    @Override
    public int run(LevelControlMXBean mbean, PrintStream out, PrintStream err, InputStream in, boolean interactive) {
        Prompter prompter = new Prompter(in, out);
        try {
            return level != null ? runComplete(mbean, prompter, err, interactive)
                    : runGuided(Mode.oneJvm(mbean), prompter, err);
        } catch (Prompter.Cancelled cancelled) {
            out.println("Not applied.");
            return CliError.OK;
        }
    }

    /** Without a level, or with a pattern to pick from (P7). */
    @Override
    public boolean asks() {
        return level == null || (Commands.isPattern(target) && !yes && !Commands.isTrailingWildcard(target));
    }

    @Override
    public int run(Mode mode, PrintStream out, PrintStream err, InputStream in) {
        try {
            return runGuided(mode, new Prompter(in, out), err);
        } catch (Prompter.Cancelled cancelled) {
            out.println("Not applied.");
            return CliError.OK;
        }
    }

    private int runComplete(LevelControlMXBean mbean, Prompter prompter, PrintStream err, boolean interactive) {
        PrintStream out = prompter.out();
        if (!Commands.isPattern(target) || yes || Commands.isTrailingWildcard(target)) {
            // An exact name, --yes, or a trailing-star target the server rejects on its own: one call,
            // already confirmed.
            SetLevelResultData result = setLogger(mbean, target, level, reason, tier, force, keepHandlers);
            RecentLoggers.record(target);
            return render(out, level, result, target, tier, reason);
        }
        List<String> matches = Picker.matchingNames(mbean, target);
        if (!interactive) {
            // pattern-selection-semantics.md Decision #4: fail fast rather than block forever on a read
            // from a stdin nothing will ever write to.
            throw new CliError(CliError.USAGE, matches.isEmpty()
                    ? "'" + target + "' matches no currently-known logger. Pass --yes to apply " + level
                            + " anyway (this affects only loggers that exist right now)."
                    : "'" + target + "' matches " + matches.size() + " currently-known logger"
                            + (matches.size() == 1 ? "" : "s") + ". Pass --yes to apply " + level
                            + " to all of them non-interactively (this affects only loggers that exist right now).");
        }
        List<String> names = Picker.loggers(mbean, prompter, target, "set it anyway?", SetLoggerCommand::currently);
        if (names == null) {
            throw new Prompter.Cancelled();
        }
        return apply(mbean, out, err, names, level, tier, reason, force);
    }

    /**
     * Asks for what is missing. With a pattern and a level (P7, not on one JVM) that is only which of the loggers it
     * matches.
     */
    private int runGuided(Mode mode, Prompter prompter, PrintStream err) {
        PrintStream out = prompter.out();
        // guided-commands.md #7: 'set logger Deployer' with no level has no meaning of its own to keep, so
        // a short name given here is looked up as the short name a log line shows, as a typed one is.
        String lookup = target == null || level != null ? target : Picker.shortNameShorthand(target);
        mode.readAhead();
        List<String> names = Picker.loggers(mode, prompter, lookup, target, "set it anyway?",
                SetLoggerCommand::currently);
        if (names == null) {
            throw new Prompter.Cancelled();
        }
        String chosenLevel = level;
        Parser.TierChoice chosenTier = tier;
        String chosenReason = reason;
        boolean chosenForce = force;
        if (level == null) {
            chosenLevel = Questions.askLevel(prompter, "Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF)",
                    false);
            chosenTier = Questions.askTier(prompter, "How long?", !mode.isFleet());
            chosenReason = reason != null ? reason : Questions.askOptional(prompter, "Reason (optional)");
            chosenForce = force || askForce(mode, prompter, names, chosenLevel);
        }

        List<Mode.Line> lines = new ArrayList<>();
        for (String name : names) {
            lines.add(Mode.Line.of(args(name, chosenLevel, chosenTier, chosenReason, chosenForce, keepHandlers)));
        }
        String setTo = chosenLevel;
        Runnable willFollow = () -> {
            if (!keepHandlers) {
                printWillFollow(out, mode, setTo);
            }
        };
        mode.confirm(prompter, lines, willFollow);
        return mode.isOneJvm()
                ? apply(mode.agent(), out, err, names, chosenLevel, chosenTier, chosenReason, chosenForce)
                : mode.run(lines, out, err);
    }

    /**
     * set-logger-force.md "Guided set logger" (F7): lists the loggers under the chosen ones that keep a
     * level of their own, or an earlier force's, and asks whether to set them too -- default Yes. Asks
     * nothing when there are none.
     */
    private static boolean askForce(Mode mode, Prompter prompter, List<String> names, String chosenLevel) {
        Map<String, List<String>> perInstance = new java.util.TreeMap<>();
        for (Map<String, String> one : mode.each(mbean -> behind(mbean, names, chosenLevel))) {
            one.forEach((name, keeps) -> perInstance.computeIfAbsent(name, n -> new ArrayList<>()).add(keeps));
        }
        Map<String, String> behind = new java.util.TreeMap<>();
        perInstance.forEach((name, keeps) -> behind.put(name, Instances.summary(keeps)));
        if (behind.isEmpty()) {
            return false;
        }
        PrintStream out = prompter.out();
        String under = names.size() == 1 ? names.get(0) : "them";
        out.println(behind.size() + " logger" + (behind.size() == 1 ? "" : "s") + " under " + under + " ha"
                + (behind.size() == 1 ? "s its" : "ve their") + " own level and won't follow " + chosenLevel
                + (behind.size() > Picker.MAX_LISTED ? "." : ":"));
        if (behind.size() <= Picker.MAX_LISTED) {
            int width = behind.keySet().stream().mapToInt(String::length).max().orElse(0);
            for (Map.Entry<String, String> entry : behind.entrySet()) {
                out.println(INDENT + String.format("%-" + width + "s", entry.getKey()) + "  " + entry.getValue());
            }
        }
        if (mode.isFleet()) {
            out.println("Set " + (behind.size() == 1 ? "it" : "them") + " separately if you need to: --force isn't "
                    + "available with --fleet.");
            return false;
        }
        return prompter.askYesNo("", "Set " + (behind.size() == 1 ? "it" : "them") + " to " + chosenLevel
                + " too?", true);
    }

    /** The loggers under {@code names} on one JVM that keep a level other than {@code chosenLevel}, and that level. */
    private static Map<String, String> behind(LevelControlMXBean mbean, List<String> names, String chosenLevel) {
        Map<String, String> behind = new java.util.TreeMap<>();
        for (String name : names) {
            for (LoggerInfoData row : mbean.listLoggers(DescendantLevel.ROOT.equals(name) ? null : name)) {
                if (!DescendantLevel.isUnder(name, row.getName())) {
                    continue;
                }
                String forcedBy = row.getOverrideForcedBy();
                boolean tiedHere = forcedBy != null && (forcedBy.equals(name) || DescendantLevel.isUnder(forcedBy, name));
                // A row's configured level is the native one; the vendor level, where it applies, is its own.
                String own = row.getVendorDefaultLevel() != null && !row.isResetToNative()
                        ? row.getVendorDefaultLevel()
                        : row.getConfiguredLevel();
                String keeps = row.isOverrideActive() ? (tiedHere ? row.getEffectiveLevel() : null) : own;
                if (keeps != null && !keeps.equals(chosenLevel)) {
                    behind.putIfAbsent(row.getName(), keeps);
                }
            }
        }
        return behind;
    }

    /**
     * The 6-argument operation unless {@code force} or {@code keepHandlers} is asked for, so a plain {@code
     * set logger} still works against an agent from before doc/specs/set-logger-force.md, as {@code reset
     * --to-native} does; and the 7-argument one unless {@code keepHandlers}, from before doc/specs/
     * default-handlers-follow.md -- such an agent never makes the default handlers follow anyway.
     */
    private static SetLevelResultData setLogger(LevelControlMXBean mbean, String name, String chosenLevel,
            String chosenReason, Parser.TierChoice chosenTier, boolean chosenForce, boolean keepHandlers) {
        if (keepHandlers) {
            return mbean.setLogger(name, chosenLevel, chosenReason, chosenTier.tierName(), chosenTier.forSeconds(),
                    true, chosenForce, true);
        }
        return chosenForce
                ? mbean.setLogger(name, chosenLevel, chosenReason, chosenTier.tierName(), chosenTier.forSeconds(),
                        true, true)
                : mbean.setLogger(name, chosenLevel, chosenReason, chosenTier.tierName(), chosenTier.forSeconds(),
                        true);
    }

    /** #7: a matching logger's current level and where it comes from. */
    private static String currently(LoggerInfoData row) {
        String source = row.isOverrideActive() ? "override" : row.getVendorDefaultLevel() != null ? "vendor" : "native";
        return (row.getEffectiveLevel() == null ? "no level" : row.getEffectiveLevel()) + ", " + source;
    }

    /** The one-line command that sets {@code level} on {@code loggerName} (guided-commands.md #1). */
    static String commandLine(String loggerName, String level, Parser.TierChoice tier, String reason) {
        StringBuilder line = new StringBuilder("logctl");
        for (String word : args(loggerName, level, tier, reason, false, false)) {
            line.append(' ').append(RuleExpression.quote(word));
        }
        return line.toString();
    }

    private static List<String> args(String loggerName, String level, Parser.TierChoice tier, String reason,
            boolean force, boolean keepHandlers) {
        List<String> args = new ArrayList<>(List.of("set", "logger", loggerName, level));
        Questions.addTier(args, tier);
        if (reason != null) {
            args.add("--reason");
            args.add(reason);
        }
        if (force) {
            args.add("--force");
        }
        if (keepHandlers) {
            args.add("--keep-handlers");
        }
        return args;
    }

    /**
     * Sets {@code level} on each chosen exact name in turn. With several, a refused one doesn't stop the
     * others: refusals are printed after the successes and the exit code is the first failure's
     * (guided-add-rule.md G10). With one, a failure is the command's, reported by {@code Main}.
     */
    private int apply(LevelControlMXBean mbean, PrintStream out, PrintStream err, List<String> names,
            String chosenLevel, Parser.TierChoice chosenTier, String chosenReason, boolean chosenForce) {
        if (names.size() == 1) {
            SetLevelResultData result = setLogger(mbean, names.get(0), chosenLevel, chosenReason, chosenTier,
                    chosenForce, keepHandlers);
            RecentLoggers.record(names.get(0));
            return render(out, chosenLevel, result, names.get(0), chosenTier, chosenReason);
        }
        List<LevelOverrideData> overrides = new ArrayList<>();
        // One warning per handler, however many of the loggers it would block.
        Map<String, HandlerFloorData> blocking = new LinkedHashMap<>();
        Map<String, DescendantLevelData> descendants = new LinkedHashMap<>();
        Map<String, LevelFloorData> belowFloor = new LinkedHashMap<>();
        Map<String, FollowedHandlerData> following = new LinkedHashMap<>();
        String followDenied = null;
        List<String> refusals = new ArrayList<>();
        List<String> succeeded = new ArrayList<>();
        int exitCode = CliError.OK;
        for (String name : names) {
            try {
                SetLevelResultData result = setLogger(mbean, name, chosenLevel, chosenReason, chosenTier,
                        chosenForce, keepHandlers);
                succeeded.add(name);
                overrides.addAll(result.getOverrides());
                for (DescendantLevelData descendant : result.getDescendants()) {
                    descendants.putIfAbsent(descendant.getLoggerName(), descendant);
                }
                for (HandlerFloorData floor : result.getBlockingHandlers()) {
                    blocking.putIfAbsent(floor.getHandlerRef(), floor);
                }
                for (LevelFloorData notice : result.getBelowFloor()) {
                    belowFloor.putIfAbsent(notice.getLoggerName(), notice);
                }
                for (FollowedHandlerData followed : result.getFollowing()) {
                    following.putIfAbsent(followed.getHandlerRef(), followed);
                }
                if (followDenied == null) {
                    followDenied = result.getFollowDenied();
                }
            } catch (RuntimeException e) {
                Main.Failure failure = Main.failureOf(e);
                refusals.add(name + ": " + failure.message());
                if (exitCode == CliError.OK) {
                    exitCode = failure.exitCode();
                }
            }
        }
        RecentLoggers.recordAll(succeeded);
        render(out, chosenLevel, new SetLevelResultData(overrides, new ArrayList<>(blocking.values()),
                new ArrayList<>(descendants.values()), new ArrayList<>(following.values()), followDenied,
                new ArrayList<>(belowFloor.values())), null, chosenTier, chosenReason);
        for (String refusal : refusals) {
            err.println(refusal);
        }
        return exitCode;
    }

    /**
     * @param target named in the "nothing to set" line when nothing was set, and in the note's {@code --force}
     *               command; {@code null} for several targets, which get neither
     */
    private int render(PrintStream out, String appliedLevel, SetLevelResultData result, String target,
            Parser.TierChoice appliedTier, String appliedReason) {
        if (json) {
            out.println(Json.setLevelResult(result));
            return CliError.OK;
        }
        List<LevelOverrideData> overrides = result.getOverrides();
        if (overrides.isEmpty()) {
            if (target != null) {
                // A pattern currently matching no logger -- a one-time selection over nothing does
                // nothing, and nothing will happen later either (pattern-selection-semantics.md).
                out.println("'" + target + "' matches no currently-known logger; nothing to set.");
            }
            return CliError.OK;
        }
        for (LevelOverrideData override : overrides) {
            out.println(override.getLoggerName() + " → " + override.getLevel() + "   ("
                    + Commands.tierDetail(override.getTier(), override.getExpiresAt())
                    + (override.getForcedBy() != null ? ", forced" : "") + ")");
        }
        printFollowing(out, result.getFollowing());
        printDescendants(out, appliedLevel, result.getDescendants(), target, appliedTier, appliedReason);
        Commands.printBlockingHandlersWarning(out, appliedLevel, result.getBlockingHandlers());
        Commands.printBelowFloorWarning(out, result.getBelowFloor());
        if (result.getFollowDenied() != null) {
            String denied = result.getFollowDenied();
            String why = denied.startsWith("-D") ? "following is turned off on the agent (" + denied + ")."
                    : capabilityName(denied) + " isn't granted.";
            out.println("NOTE: the default handlers didn't follow this change: " + why);
        }
        return CliError.OK;
    }

    /**
     * doc/specs/default-handlers-follow.md H10: one line per default handler this change let through --
     * following it now, or carrying on following it once the operator's own change on it ends (H5).
     */
    private static void printFollowing(PrintStream out, List<FollowedHandlerData> following) {
        for (FollowedHandlerData followed : following) {
            String follows = String.join(", ", followed.getFollows());
            if (followed.isCarriesOn()) {
                out.println("handler " + followed.getHandlerRef() + " keeps your change on it ("
                        + Commands.tierDetail(followed.getOwnTier(), followed.getOwnExpiresAt())
                        + "), then follows " + follows);
            } else {
                out.println("handler " + followed.getHandlerRef() + " → AUTO, currently " + followed.getLevel()
                        + "   (follows " + follows + ")");
            }
        }
    }

    /** A capability as the agent's policy names it: {@code HANDLER_LOWER} is {@code handler.lower}. */
    static String capabilityName(String capability) {
        return capability.toLowerCase(java.util.Locale.ROOT).replace('_', '.');
    }

    /**
     * H8: the guided confirmation says which default handlers will follow -- each member with no change of
     * its own whose level would drop {@code chosenLevel}. The agent decides for certain when it applies
     * (only a handler on the logger's path follows); this is what the catalog shows before then.
     */
    private static void printWillFollow(PrintStream out, Mode mode, String chosenLevel) {
        Set<String> willFollow = new LinkedHashSet<>();
        try {
            mode.each(mbean -> willFollow(mbean.listHandlers(), chosenLevel)).forEach(willFollow::addAll);
        } catch (RuntimeException e) {
            return; // only a preview -- never in the way of the change itself
        }
        if (!willFollow.isEmpty()) {
            out.println(String.join(" and ", willFollow) + " will follow it (AUTO) until the change ends.");
        }
    }

    private static List<String> willFollow(List<HandlerInfoData> catalog, String chosenLevel) {
        List<String> members = List.of();
        for (HandlerInfoData row : catalog) {
            if ("DEFAULT_HANDLERS".equals(row.getRef()) && row.getMembersSummary() != null) {
                members = Commands.defaultHandlerNames(row.getMembersSummary());
            }
        }
        Level requested = Level.valueOf(chosenLevel);
        List<String> willFollow = new ArrayList<>();
        for (HandlerInfoData row : catalog) {
            if (members.contains(row.getRef()) && !row.isOverrideActive() && row.getLevel() != null
                    && requested.isMoreVerboseThan(Level.valueOf(row.getLevel()))) {
                willFollow.add(row.getRef());
            }
        }
        return willFollow;
    }

    /** At most this many names in the note after a plain {@code set logger} (F6). */
    private static final int NOTE_NAMES = 5;

    /**
     * set-logger-force.md: with {@code --force}, the loggers left alone because the operator set them
     * ("Kept: ..."); without, a note naming the ones that didn't follow and the command that sets them too.
     */
    private static void printDescendants(PrintStream out, String appliedLevel, List<DescendantLevelData> descendants,
            String target, Parser.TierChoice appliedTier, String appliedReason) {
        List<String> kept = new ArrayList<>();
        List<String> behind = new ArrayList<>();
        for (DescendantLevelData descendant : descendants) {
            switch (descendant.getKind()) {
                case "OPERATOR_OVERRIDE" -> kept.add(descendant.getLoggerName() + " (" + descendant.getLevel()
                        + ", set by you)");
                case "FORCED_EARLIER" -> behind.add(descendant.getLoggerName() + " (" + descendant.getLevel()
                        + ", forced earlier)");
                default -> behind.add(descendant.getLoggerName() + " (" + descendant.getLevel() + ")");
            }
        }
        if (!kept.isEmpty()) {
            out.println("Kept: " + String.join(", ", kept));
        }
        if (behind.isEmpty()) {
            return;
        }
        String names = String.join(", ", behind.subList(0, Math.min(NOTE_NAMES, behind.size())))
                + (behind.size() > NOTE_NAMES ? ", … and " + (behind.size() - NOTE_NAMES) + " more" : "");
        String under = target != null ? " under " + target : "";
        out.println("NOTE: " + behind.size() + " logger" + (behind.size() == 1 ? "" : "s") + under
                + (behind.size() == 1 ? " keeps its" : " keep their") + " own level and won't follow " + appliedLevel
                + ": " + names + ".");
        out.println(target != null && appliedTier != null
                ? INDENT + "To set " + (behind.size() == 1 ? "it" : "them") + " too: "
                        + commandLine(target, appliedLevel, appliedTier, appliedReason) + " --force"
                : INDENT + "Add --force to set them too.");
    }
}
