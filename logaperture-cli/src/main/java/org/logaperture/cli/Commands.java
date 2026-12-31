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
import org.logaperture.api.Level;
import org.logaperture.control.jmx.DoctorFindingData;
import org.logaperture.control.jmx.EnvironmentReportData;
import org.logaperture.control.jmx.HandlerFloorData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LevelFloorData;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.HandlerLevelOverrideData;
import org.logaperture.control.jmx.LoggerByteCountData;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.RecipeData;
import org.logaperture.control.jmx.RecipeDetailData;
import org.logaperture.control.jmx.RecipeFileProblemData;
import org.logaperture.control.jmx.RecipeListData;
import org.logaperture.control.jmx.SquelchedLoggerData;
import org.logaperture.control.jmx.StormData;
import org.logaperture.control.jmx.StormDetectionData;
import org.logaperture.control.jmx.StormReportData;
import org.logaperture.control.jmx.TopReportData;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;

/**
 * The sub-commands, each a thin renderer over one (occasionally two)
 * {@link org.logaperture.control.jmx.LevelControlMXBean} calls — see
 * doc/specs/cli-transport.md "Command surface", doc/specs/
 * pattern-selection-semantics.md for {@code setLogger}/{@code reset}'s
 * pattern-target behavior, and doc/specs/handler-floor-control.md "The
 * operation" for {@code handler}/{@code resetHandler}. An exact-name
 * {@code reset} still reads {@code listLoggers} before and after -- {@code
 * resetLevel} on an exact name only reports the reverted logger's name, not
 * its resulting effective level -- but a pattern {@code reset} takes its
 * answer directly from {@code resetLevel}'s {@code ResetOutcomeData}, not
 * from diffing {@code listLoggers} reads around the call.
 */
final class Commands {

    private Commands() {
    }

    /** doc/specs/surface-on-bind-failure.md D4: an empty list can mean the agent controls nothing, and doctor says why. */
    static final String NO_LOGGERS_KNOWN = "No loggers known yet. LogAperture is running; if it controls no logging "
            + "context in this JVM, `logctl doctor` says why.";

    static Command listLoggers(String filter, boolean showAll, boolean json) {
        return (mbean, out, in, interactive) -> {
            List<LoggerInfoData> matched = mbean.listLoggers(filter);
            // doc/specs/vendor-defaults.md "Surfaces": the default view also shows loggers the
            // vendor defaults file sets -- settings the operator didn't make, and should see.
            List<LoggerInfoData> rows = showAll
                    ? matched
                    : matched.stream().filter(row -> row.isOverrideActive() || row.getVendorDefaultLevel() != null)
                            .toList();
            if (json) {
                out.println(Json.listLoggers(rows));
                return CliError.OK;
            }
            if (rows.isEmpty()) {
                if (matched.isEmpty()) {
                    out.println(filter != null ? "No loggers match '" + filter + "'." : NO_LOGGERS_KNOWN);
                } else if (filter != null) {
                    out.println("No loggers matching '" + filter + "' have an active override or vendor default.");
                } else {
                    out.println("No loggers have an active override or vendor default.");
                }
                return CliError.OK;
            }
            boolean showContext = spansMultipleContexts(rows, LoggerInfoData::getContext);
            boolean showVendor = rows.stream().anyMatch(row -> row.getVendorDefaultLevel() != null);
            // doc/specs/recipes.md #6: only when a recipe made one of the rows' overrides.
            boolean showRecipe = rows.stream().anyMatch(row -> row.getOverrideRecipe() != null);
            List<List<String>> table = new ArrayList<>();
            for (LoggerInfoData row : rows) {
                List<String> cells = new ArrayList<>();
                if (showContext) {
                    cells.add(orDash(row.getContext()));
                }
                cells.add(orDash(row.getName()));
                cells.add(orDash(row.getConfiguredLevel()));
                if (showVendor) {
                    cells.add(vendorCell(row.getVendorDefaultLevel(), row.isResetToNative()));
                }
                cells.add(orDash(row.getEffectiveLevel()));
                cells.add(overrideCell(row));
                if (showRecipe) {
                    cells.add(orDash(row.getOverrideRecipe()));
                }
                table.add(cells);
            }
            List<String> headers = new ArrayList<>();
            if (showContext) {
                headers.add("CONTEXT");
            }
            headers.addAll(List.of("LOGGER", "CONFIGURED"));
            if (showVendor) {
                headers.add("VENDOR");
            }
            headers.addAll(List.of("EFFECTIVE", "OVERRIDE"));
            if (showRecipe) {
                headers.add("RECIPE");
            }
            out.println(Format.table(headers, table));
            return CliError.OK;
        };
    }

    static Command status(boolean json) {
        return (mbean, out, in, interactive) -> {
            List<LoggerInfoData> all = mbean.listLoggers(null);
            List<LoggerInfoData> active = new ArrayList<>();
            for (LoggerInfoData row : all) {
                if (row.isOverrideActive()) {
                    active.add(row);
                }
            }
            active.sort(Comparator.comparing(Commands::revertSortKey).thenComparing(LoggerInfoData::getName));
            List<HandlerLevelOverrideData> handlerOverrides = mbean.listHandlerOverrides();
            EnvironmentReportData report = mbean.environmentReport();
            StormDetectionData stormDetection = stormDetectionOrNull(mbean);
            List<org.logaperture.control.jmx.RuleData> rules = rulesForStatus(mbean);
            if (json) {
                out.println(Json.status(active, handlerOverrides, rules, report, stormDetection));
                return CliError.OK;
            }
            // doc/specs/instance-identity.md: first, because it says what everything below applies to.
            if (report.getInstance() != null) {
                out.println("Instance: " + report.getInstance() + " (" + instanceSourceLabel(report) + ")");
                out.println();
            }
            // doc/specs/vendor-defaults.md "Surfaces" (Decision M5): one line, only when a file was configured.
            if (report.getVendorDefaultsPath() != null) {
                out.println("Vendor defaults: " + report.getVendorDefaultsPath() + " — "
                        + vendorDefaultsStatusForStatus(report.getVendorDefaultsStatus()));
            }
            // doc/specs/storm-detection-toggle.md "How it is reported": under the vendor-defaults line.
            if (stormDetection != null) {
                out.println("Storm detection: " + position(stormDetection.isEnabled())
                        + statusTierNote(stormDetection));
            }
            if (report.getVendorDefaultsPath() != null || stormDetection != null) {
                out.println();
            }
            if (active.isEmpty() && handlerOverrides.isEmpty() && rules.isEmpty()) {
                out.println("No active overrides.");
                return CliError.OK;
            }
            if (!active.isEmpty()) {
                boolean showContext = spansMultipleContexts(all, LoggerInfoData::getContext);
                List<List<String>> table = new ArrayList<>();
                for (LoggerInfoData row : active) {
                    List<String> cells = new ArrayList<>();
                    if (showContext) {
                        cells.add(orDash(row.getContext()));
                    }
                    cells.add(orDash(row.getName()));
                    cells.add(orDash(row.getEffectiveLevel()));
                    cells.add(orDash(row.getTier()));
                    cells.add(revertsCell(row));
                    cells.add(row.getOverrideReason() != null ? '"' + row.getOverrideReason() + '"'
                            : row.getOverrideForcedBy() != null ? "forced by " + row.getOverrideForcedBy() // F10
                            : Format.NONE);
                    table.add(cells);
                }
                List<String> headers = new ArrayList<>();
                if (showContext) {
                    headers.add("CONTEXT");
                }
                headers.addAll(List.of("LOGGER", "LEVEL", "TIER", "REVERTS", "REASON"));
                out.println(Format.table(headers, table));
            }
            if (!handlerOverrides.isEmpty()) {
                if (!active.isEmpty()) {
                    out.println();
                }
                List<List<String>> table = new ArrayList<>();
                for (HandlerLevelOverrideData row : handlerOverrides) {
                    table.add(List.of(
                            orDash(row.getHandlerRef()),
                            orDash(row.getLevel()),
                            orDash(row.getMode()),
                            orDash(row.getTier()),
                            handlerRevertsCell(row),
                            handlerReasonCell(row)));
                }
                out.println(Format.table(List.of("HANDLER", "LEVEL", "MODE", "TIER", "REVERTS", "REASON"), table));
                if (groupOverlapsAnother(handlerOverrides)) {
                    out.println();
                    out.println(OVERLAP_NOTE);
                }
            }
            if (!rules.isEmpty()) {
                if (!active.isEmpty() || !handlerOverrides.isEmpty()) {
                    out.println();
                }
                out.println(rulesTable(rules, false));
            }
            return CliError.OK;
        };
    }

    /** {@code status}'s rules; none from an agent older than 0.1.0-alpha.3, which has no {@code listRules}. */
    private static List<org.logaperture.control.jmx.RuleData> rulesForStatus(
            LevelControlMXBean mbean) {
        try {
            return mbean.listRules().stream().filter(Commands::isChangeForStatus).toList();
        } catch (RuntimeException e) {
            if (isMissingOperation(e)) {
                return List.of();
            }
            throw e;
        }
    }

    /**
     * Whether {@code status} lists a rule (doc/specs/rule-pipeline-foundation.md "{@code logctl status}",
     * issue #170): every operator rule, but a vendor rule only once altered or switched off.
     */
    private static boolean isChangeForStatus(org.logaperture.control.jmx.RuleData row) {
        return row.getOrigin() == null || row.isAltered() || row.isToNative();
    }

    /** {@code status}'s note under the handler table -- doc/specs/handler-floor-control.md "Overlapping overrides" (issue #135). */
    static final String OVERLAP_NOTE = "Where more than one of these covers a handler, the most specific wins: "
            + "its own override, then DEFAULT_HANDLERS, then ALL_HANDLERS.";

    /** Whether a group override is listed alongside another override that may cover some of the same handlers. */
    private static boolean groupOverlapsAnother(List<HandlerLevelOverrideData> handlerOverrides) {
        boolean group = handlerOverrides.stream().map(HandlerLevelOverrideData::getHandlerRef)
                .anyMatch(ref -> HandlerRef.ALL_HANDLERS.value().equals(ref)
                        || HandlerRef.DEFAULT_HANDLERS.value().equals(ref));
        return group && handlerOverrides.stream().map(HandlerLevelOverrideData::getHandlerRef).distinct().count() > 1;
    }

    /** The {@code VENDOR} cell: the vendor setting, marked when it's reset to native (doc/specs/reset-to-native.md "Surfaces"). */
    private static String vendorCell(String vendorSetting, boolean resetToNative) {
        if (vendorSetting == null) {
            return Format.NONE;
        }
        return resetToNative ? vendorSetting + " (reset to native)" : vendorSetting;
    }

    /**
     * {@code status}'s vendor line: the summary without the {@code env}-style "loaded (...)"
     * wrapper, and a pointer to {@code doctor} when the file was rejected.
     */
    private static String vendorDefaultsStatusForStatus(String status) {
        if (status == null) {
            return Format.NONE;
        }
        int close = status.indexOf(')');
        if (status.startsWith("loaded (") && close > 0) {
            // "loaded (2 loggers), 1 reset to native" -> "2 loggers, 1 reset to native"
            return status.substring("loaded (".length(), close) + status.substring(close + 1);
        }
        if (status.startsWith("rejected")) {
            return "REJECTED, see logctl doctor";
        }
        return status;
    }

    /**
     * The CONTEXT column shows only when the result actually spans more than
     * one logging context — a plain {@code java -jar} user, and a stock
     * standalone WildFly (one shared system context), never see it
     * (doc/specs/wildfly-support.md, Slice 3's "logctl changes"). Shared by
     * every row type that carries a context key ({@link LoggerInfoData},
     * {@link DoctorFindingData}).
     */
    private static <T> boolean spansMultipleContexts(List<T> rows, Function<T, String> context) {
        return rows.stream()
                .map(context)
                .filter(Objects::nonNull)
                .distinct()
                .limit(2)
                .count() > 1;
    }

    /**
     * Whether {@code target} is a pattern rather than an exact logger name --
     * the one check both {@code setLogger} and {@code reset} branch on before
     * deciding whether they're looking at a one-time selection (doc/specs/
     * pattern-selection-semantics.md). {@code logaperture-core}'s equivalent
     * ({@code NameFilter.isPattern}) isn't reachable from this module --
     * package-private, and deliberately not part of the JMX wire surface --
     * so this is its own small copy rather than a shared dependency.
     */
    static boolean isPattern(String target) {
        return target.indexOf('*') >= 0;
    }

    /**
     * Whether {@code target}'s trailing segment is {@code *} -- {@code
     * setLogger} rejects this outright (doc/specs/
     * pattern-selection-semantics.md, Decision #5), so the CLI skips its
     * whole preview/confirm dance for one and lets the server's usage error
     * surface instead. Only ever called after {@link #isPattern} is already
     * known true, so no need to re-check for a {@code *} at all. Same
     * "core's package-private copy isn't reachable from here" reasoning as
     * {@link #isPattern}.
     *
     * <p><b>Keep this in lockstep with {@code NameFilter.isTrailingWildcard}
     * in {@code logaperture-core}</b> (a code-review finding: two
     * independent copies of the same classification is a real drift risk --
     * a false positive here would silently skip confirmation for what the
     * server still treats as an ordinary batch mutation, exactly the risk
     * Decision #1 keeps confirmation for). Both are currently the one-line
     * {@code target.endsWith(".*")}; if that check ever grows more
     * conditions on one side, mirror it on the other.
     */
    static boolean isTrailingWildcard(String target) {
        return target.endsWith(".*");
    }

    /**
     * {@code target} is either an exact logger name or a pattern (doc/specs/
     * pattern-selection-semantics.md) -- see {@link SetLoggerCommand}.
     */
    static Command setLogger(String target, String level, String reason, String tierName, long forSeconds,
            boolean yes, boolean json) {
        return setLogger(target, level, reason, tierName, forSeconds, yes, json, false);
    }

    /** With {@code force}: doc/specs/set-logger-force.md. */
    static Command setLogger(String target, String level, String reason, String tierName, long forSeconds,
            boolean yes, boolean json, boolean force) {
        return setLogger(target, level, reason, tierName, forSeconds, yes, json, force, false);
    }

    /** With {@code keepHandlers}: only the logger changes (doc/specs/default-handlers-follow.md). */
    static Command setLogger(String target, String level, String reason, String tierName, long forSeconds,
            boolean yes, boolean json, boolean force, boolean keepHandlers) {
        return new SetLoggerCommand(target, level, reason, new Parser.TierChoice(tierName, forSeconds), yes, json,
                force, keepHandlers);
    }

    /** {@code set logger [<target>]} with the level left out, on a terminal (doc/specs/guided-commands.md #7). */
    static Command setLoggerGuided(String target, String reason) {
        return setLoggerGuided(target, reason, false);
    }

    /** With {@code force} given on the command line, the guided question about descendants isn't asked. */
    static Command setLoggerGuided(String target, String reason, boolean force) {
        return setLoggerGuided(target, reason, force, false);
    }

    /** With {@code keepHandlers} given on the command line, it is added to the command the guided run prints. */
    static Command setLoggerGuided(String target, String reason, boolean force, boolean keepHandlers) {
        return new SetLoggerCommand(target, null, reason, null, false, false, force, keepHandlers);
    }

    /**
     * The handler names in {@code DEFAULT_HANDLERS}' catalog row summary -- {@code "FILE, CONSOLE"},
     * {@code "(auto: CONSOLE)"} or {@code "(vendor: CONSOLE, FILE)"}; none for {@code "(none)"} or
     * {@code "(auto -- no handlers yet)"}.
     */
    static List<String> defaultHandlerNames(String membersSummary) {
        String names = membersSummary;
        if (names.startsWith("(")) {
            int colon = names.indexOf(": ");
            if (colon < 0 || !names.endsWith(")")) {
                return List.of();
            }
            names = names.substring(colon + 2, names.length() - 1);
        }
        return List.of(names.split(", "));
    }

    /**
     * The actionable warning doc/specs/handler-floor-control.md "Warning on
     * level commands" calls for: names every handler that will still
     * swallow records at the level just applied, and the exact {@code
     * logctl set handler} command to clear each one — one per handler, since
     * a developer may only want the console lowered, not every sink.
     */
    static void printBlockingHandlersWarning(java.io.PrintStream out, String level, List<HandlerFloorData> blocking) {
        if (blocking.isEmpty()) {
            return;
        }
        if (blocking.size() == 1) {
            HandlerFloorData floor = blocking.get(0);
            out.println("WARN: handler " + floor.getHandlerRef() + " is at " + floor.getCurrentLevel()
                    + " and will drop " + level + " records from this logger.");
            out.println("      To see them: logctl set handler " + floor.getHandlerRef() + " " + level);
        } else {
            out.println("WARN: " + blocking.size() + " handlers are above " + level
                    + " and will drop these records:");
            for (HandlerFloorData floor : blocking) {
                out.println("      logctl set handler " + floor.getHandlerRef() + " " + level
                        + "   (currently " + floor.getCurrentLevel() + ")");
            }
            out.println("      Run the ones you actually want -- you may only need one.");
        }
    }

    /**
     * doc/specs/quarkus-support.md, "Min-level honesty": the level was recorded, but the backend
     * enforces a floor less verbose than it, so nothing at that level will appear. Says what the
     * backend does emit, and the backend's own hint on lowering the floor when it has one.
     */
    static void printBelowFloorWarning(java.io.PrintStream out, List<LevelFloorData> belowFloor) {
        if (belowFloor.isEmpty()) {
            return;
        }
        for (LevelFloorData notice : belowFloor) {
            out.println("WARN: " + notice.getLoggerName() + " is set to " + notice.getRequested()
                    + " but the logging backend only emits " + notice.getLowest() + " and above for it;"
                    + " nothing more verbose will appear.");
            if (notice.getHint() != null) {
                out.println("      " + notice.getHint() + ".");
            }
        }
    }

    static Command setHandlerLevel(String handlerRef, String level, String reason, String tierName, long forSeconds,
            boolean json) {
        return (mbean, out, in, interactive) -> {
            HandlerLevelOverrideData result = mbean.setHandlerLevel(handlerRef, level, reason, tierName, forSeconds);
            if (result != null) {
                LastLevels.record(LastLevels.Kind.HANDLER, level);
            }
            if (result == null) {
                // doc/specs/handler-floor-control.md "Logback / none" -- this
                // framework's handlers have no level of their own.
                if (json) {
                    out.println(Json.handlerNoOp(handlerRef));
                } else {
                    out.println("logctl set handler: this framework's handlers have no level of their own; "
                            + "nothing to change.");
                }
                return CliError.OK;
            }
            if (json) {
                out.println(Json.handlerOverride(result));
                return CliError.OK;
            }
            out.println("handler " + handlerRef + " → " + result.getLevel() + "   ("
                    + tierDetail(result.getTier(), result.getExpiresAt()) + ")");
            printSquelchedLoggersWarning(out, handlerRef, result.getLevel(), result.getWarnings());
            return CliError.OK;
        };
    }

    /**
     * The actionable warning doc/specs/handler-floor-control.md "Squelch
     * warning" calls for (issue #16) -- {@link #printBlockingHandlersWarning}'s
     * mirror image: names every currently-active logger override that {@code
     * logctl set handler <name> <stricter-level>} just started silencing, and
     * the one {@code logctl set handler} command that would let all of them
     * back through (the most verbose level among them -- a developer who
     * wants only some back can always raise it again from there).
     */
    private static void printSquelchedLoggersWarning(java.io.PrintStream out, String handlerRef, String newLevel,
            List<SquelchedLoggerData> squelched) {
        if (squelched.isEmpty()) {
            return;
        }
        if (squelched.size() == 1) {
            SquelchedLoggerData one = squelched.get(0);
            out.println("WARN: handler " + handlerRef + " is now " + newLevel + " and will drop " + one.getLevel()
                    + " records from " + one.getLoggerName() + ".");
            out.println("      To keep seeing them: logctl set handler " + handlerRef + " " + one.getLevel());
        } else {
            out.println("WARN: handler " + handlerRef + " is now " + newLevel + " and will drop records from "
                    + squelched.size() + " loggers:");
            for (SquelchedLoggerData one : squelched) {
                out.println("      " + one.getLoggerName() + "   (" + one.getLevel() + ")");
            }
            out.println("      To keep seeing all of them: logctl set handler " + handlerRef + " "
                    + mostVerboseLevel(squelched));
        }
    }

    private static String mostVerboseLevel(List<SquelchedLoggerData> squelched) {
        Level most = null;
        for (SquelchedLoggerData one : squelched) {
            Level level = Level.valueOf(one.getLevel());
            if (most == null || level.isMoreVerboseThan(most)) {
                most = level;
            }
        }
        return most.name();
    }

    /**
     * {@code logctl set default-handler <name> ...} — assigns {@code
     * DEFAULT_HANDLERS}'s explicit membership. {@code logctl reset
     * default-handler} clears it (empty {@code names}), reverting to the
     * deterministic selection rule (doc/specs/handler-floor-control.md
     * "Default handler group", issue #28).
     */
    static Command setDefaultHandlerMembers(List<String> names, boolean json) {
        return (mbean, out, in, interactive) -> {
            List<String> result = mbean.setDefaultHandlerMembers(names);
            if (json) {
                out.println(Json.defaultHandlerMembers(result));
                return CliError.OK;
            }
            if (names.isEmpty()) {
                out.println("DEFAULT_HANDLERS cleared -- back to the automatic pick "
                        + "(see 'logctl list handlers --show-all').");
            } else {
                out.println("DEFAULT_HANDLERS → " + String.join(", ", result));
            }
            return CliError.OK;
        };
    }

    /**
     * {@code logctl reset default-handler [--to-native]} (doc/specs/reset-to-native.md): clears the
     * explicit membership, so the vendor defaults' list -- or, with {@code toNative} or without a
     * vendor list, the automatic pick -- decides again.
     */
    static Command resetDefaultHandler(boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            if (!toNative) {
                // The operation every agent has -- a plain reset needs nothing newer, so this
                // keeps working against an agent that predates doc/specs/reset-to-native.md.
                List<String> explicit = mbean.setDefaultHandlerMembers(List.of());
                if (json) {
                    out.println(Json.defaultHandlerMembers(explicit));
                    return CliError.OK;
                }
            } else {
                List<String> inEffect = mbean.resetDefaultHandler(true);
                if (json) {
                    out.println(Json.resetDefaultHandler(inEffect, true));
                    return CliError.OK;
                }
            }
            String summary = mbean.listHandlers().stream()
                    .filter(row -> "DEFAULT_HANDLERS".equals(row.getRef()))
                    .map(HandlerInfoData::getMembersSummary)
                    .findFirst().orElse(null);
            String vendorPrefix = "(vendor: ";
            if (summary != null && summary.startsWith(vendorPrefix) && summary.endsWith(")")) {
                out.println("DEFAULT_HANDLERS cleared -- back to the vendor defaults' list: "
                        + summary.substring(vendorPrefix.length(), summary.length() - 1) + ".");
            } else if (toNative) {
                out.println("DEFAULT_HANDLERS cleared -- back to the automatic pick, ignoring the vendor defaults' "
                        + "list until restart (see 'logctl list handlers --show-all').");
            } else {
                out.println("DEFAULT_HANDLERS cleared -- back to the automatic pick "
                        + "(see 'logctl list handlers --show-all').");
            }
            return CliError.OK;
        };
    }

    /**
     * {@code logctl set handler <name> AUTO} — doc/specs/handler-floor-control.md
     * "AUTO handler level" (issue #20). Puts {@code handlerRef} into a
     * self-tracking mode instead of a fixed level.
     */
    static Command setHandlerAuto(String handlerRef, String reason, String tierName, long forSeconds, boolean json) {
        return (mbean, out, in, interactive) -> {
            HandlerLevelOverrideData result = mbean.setHandlerAuto(handlerRef, reason, tierName, forSeconds);
            if (result != null) {
                LastLevels.record(LastLevels.Kind.HANDLER, "AUTO");
            }
            if (result == null) {
                if (json) {
                    out.println(Json.handlerNoOp(handlerRef));
                } else {
                    out.println("logctl set handler: this framework's handlers have no level of their own, or nothing "
                            + "is active to track yet; nothing to change.");
                }
                return CliError.OK;
            }
            if (json) {
                out.println(Json.handlerOverride(result));
                return CliError.OK;
            }
            out.println("handler " + handlerRef + " → AUTO, currently " + result.getLevel() + "   ("
                    + tierDetail(result.getTier(), result.getExpiresAt()) + ")");
            return CliError.OK;
        };
    }

    /**
     * {@code target} is either an exact logger name or a pattern. An exact
     * name whose active override is {@code STICKY} and {@code
     * includeSticky} is {@code false} refuses outright — {@code
     * mbean.resetLogger} throws {@code IllegalArgumentException}, left to
     * propagate to {@code Main}'s existing exit-2 mapping (doc/specs/
     * reset-command-surface.md, Decision #1). A pattern instead reverts
     * whatever it currently matches and reports any sticky member it left
     * alone — no confirmation either way, matching {@code reset}'s existing
     * no-prompt convention (reverting a bounded, current state is the
     * opposite risk shape from applying a batch mutation).
     */
    static Command resetLogger(String target, boolean includeSticky, boolean json) {
        return resetLogger(target, includeSticky, false, json);
    }

    /**
     * @param toNative doc/specs/reset-to-native.md: land on the native level, ignoring the vendor
     *                 defaults until restart; vendor rules attached to {@code target} are switched
     *                 off until restart too (doc/specs/alter-rule.md "Reset", A8)
     */
    static Command resetLogger(String target, boolean includeSticky, boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            if (isPattern(target)) {
                return resetLoggerPattern(mbean, out, target, includeSticky, toNative, json);
            }
            LoggerInfoData before = findLogger(mbean.listLoggers(target), target);
            boolean wasOverridden = before != null && before.isOverrideActive();
            org.logaperture.control.jmx.ResetOutcomeData outcome = toNative
                    ? mbean.resetLogger(target, includeSticky, true)
                    : mbean.resetLogger(target, includeSticky);
            // doc/specs/set-logger-force.md F8: the loggers a force on target tied to it go back with it.
            List<String> forcedReverted = outcome == null ? List.of() : outcome.getRevertedLoggerNames().stream()
                    .filter(name -> !name.equals(target)).toList();
            List<String> forcedSkipped = outcome == null ? List.of() : outcome.getSkippedStickyLoggerNames();
            LoggerInfoData after = findLogger(mbean.listLoggers(target), target);
            // doc/specs/rule-pipeline-foundation.md "Command surface": resetting a
            // logger also removes every rule attached directly to it, reusing this
            // command's own --include-sticky. Text output only -- see that
            // section's note on scoping this to the exact-name path for now.
            org.logaperture.control.jmx.RuleResetOutcomeData rulesOutcome =
                    mbean.resetRulesForLogger(target, includeSticky, toNative);
            if (json) {
                out.println(Json.resetLoggerWithRules(after, target, wasOverridden, rulesOutcome.getRemovedIds(),
                        rulesOutcome.getSkippedStickyIds(), rulesOutcome.getVendorResetIds(), forcedReverted,
                        forcedSkipped));
                return CliError.OK;
            }
            if (after != null && (wasOverridden || forcedReverted.isEmpty())) {
                out.println(target + " → " + after.getEffectiveLevel() + landedOn(after));
            } else if (wasOverridden) {
                out.println(target + " → baseline (not yet instantiated, so no level to show)");
            } else if (forcedReverted.isEmpty() && forcedSkipped.isEmpty()) {
                out.println(target + " — nothing was overridden.");
            }
            if (!forcedReverted.isEmpty()) {
                Map<String, LoggerInfoData> rows = new LinkedHashMap<>();
                for (LoggerInfoData row : mbean.listLoggers(target)) {
                    rows.putIfAbsent(row.getName(), row);
                }
                for (String name : forcedReverted) {
                    LoggerInfoData row = rows.get(name);
                    out.println(name + " → " + (row != null ? row.getEffectiveLevel() + landedOn(row) : "baseline")
                            + "   (forced by " + target + ")");
                }
            }
            printSkippedSticky(out, "sticky forced override(s)", forcedSkipped);
            if (!rulesOutcome.getRemovedIds().isEmpty()) {
                out.println("Removed " + rulesOutcome.getRemovedIds().size() + " rule(s) attached to " + target + ".");
            }
            printSkippedSticky(out, "sticky rule(s)", rulesOutcome.getSkippedStickyIds());
            printVendorReset(out, rulesOutcome.getVendorResetIds(), toNative);
            return CliError.OK;
        };
    }

    /**
     * The server reports exactly what it reverted ({@link
     * org.logaperture.control.jmx.ResetOutcomeData}), so this no longer
     * reconstructs that by diffing two {@code listLoggers} reads taken
     * before and after a {@code void} call -- that diff was racy against
     * concurrent mutation (a code-review finding against the original
     * slice).
     */
    private static int resetLoggerPattern(org.logaperture.control.jmx.LevelControlMXBean mbean,
            java.io.PrintStream out, String pattern, boolean includeSticky, boolean toNative, boolean json) {
        org.logaperture.control.jmx.ResetOutcomeData outcome = toNative
                ? mbean.resetLogger(pattern, includeSticky, true)
                : mbean.resetLogger(pattern, includeSticky);
        List<String> reverted = outcome.getRevertedLoggerNames();
        List<String> skippedSticky = outcome.getSkippedStickyLoggerNames();

        if (json) {
            out.println(Json.resetPattern(pattern, reverted, skippedSticky));
            return CliError.OK;
        }
        if (reverted.isEmpty() && skippedSticky.isEmpty()) {
            out.println("'" + pattern + "' — nothing was overridden.");
            return CliError.OK;
        }
        Map<String, LoggerInfoData> afterByName = new LinkedHashMap<>();
        for (LoggerInfoData row : mbean.listLoggers(pattern)) {
            afterByName.put(row.getName(), row);
        }
        for (String name : reverted) {
            LoggerInfoData row = afterByName.get(name);
            out.println(name + " → " + (row != null ? row.getEffectiveLevel() + landedOn(row) : "baseline"));
        }
        printSkippedSticky(out, "sticky override(s)", skippedSticky);
        return CliError.OK;
    }

    /**
     * Where a reset left a logger (doc/specs/reset-to-native.md "Surfaces"): its native level
     * until restart, its vendor default, or its baseline.
     */
    private static String landedOn(LoggerInfoData row) {
        if (row.isResetToNative()) {
            return " (native default, until restart)";
        }
        return row.getVendorDefaultLevel() != null ? " (vendor default)" : " (baseline)";
    }

    /** {@code logctl reset loggers} — reverts every currently-overridden logger (doc/specs/reset-command-surface.md). */
    static Command resetAllLoggers(boolean includeSticky, boolean json) {
        return resetAllLoggers(includeSticky, false, json);
    }

    /** {@code logctl reset loggers [--to-native]} (doc/specs/reset-to-native.md). */
    static Command resetAllLoggers(boolean includeSticky, boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            org.logaperture.control.jmx.ResetOutcomeData outcome = toNative
                    ? mbean.resetAllLoggers(includeSticky, true)
                    : mbean.resetAllLoggers(includeSticky);
            List<String> reverted = outcome.getRevertedLoggerNames();
            List<String> skippedSticky = outcome.getSkippedStickyLoggerNames();
            if (json) {
                out.println(Json.resetAllLoggers(reverted, skippedSticky));
                return CliError.OK;
            }
            if (reverted.isEmpty() && skippedSticky.isEmpty()) {
                out.println("No overrides to reset.");
                return CliError.OK;
            }
            out.println(toNative
                    ? "Reset " + reverted.size() + " logger(s) to their native default (until restart)."
                    : "Reverted " + reverted.size() + " override(s).");
            printSkippedSticky(out, "sticky override(s)", skippedSticky);
            return CliError.OK;
        };
    }

    /**
     * {@code logctl reset handler <name>}. A {@code STICKY} override
     * without {@code includeSticky} refuses outright, same as {@link
     * #resetLogger}'s exact-name case (doc/specs/reset-command-surface.md,
     * Decision #1).
     */
    static Command resetHandler(String handlerRef, boolean includeSticky, boolean json) {
        return resetHandler(handlerRef, includeSticky, false, json);
    }

    /** {@code logctl reset handler <name> [--to-native]} (doc/specs/reset-to-native.md). */
    static Command resetHandler(String handlerRef, boolean includeSticky, boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            org.logaperture.control.jmx.HandlerResetOutcomeData outcome = toNative
                    ? mbean.resetHandler(handlerRef, includeSticky, true)
                    : mbean.resetHandler(handlerRef, includeSticky);
            boolean reverted = outcome.getRevertedHandlerRefs().contains(handlerRef);
            if (json) {
                out.println(Json.handlerReset(handlerRef, reverted));
                return CliError.OK;
            }
            String landed = toNative ? "reset to its native level (until restart)." : "reset to its previous level.";
            out.println(reverted
                    ? "handler " + handlerRef + " → " + landed
                    : "handler " + handlerRef + " — nothing was overridden.");
            return CliError.OK;
        };
    }

    /** {@code logctl reset handlers} — reverts every currently-overridden handler (doc/specs/reset-command-surface.md). */
    static Command resetAllHandlers(boolean includeSticky, boolean json) {
        return resetAllHandlers(includeSticky, false, json);
    }

    /** {@code logctl reset handlers [--to-native]} (doc/specs/reset-to-native.md). */
    static Command resetAllHandlers(boolean includeSticky, boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            org.logaperture.control.jmx.HandlerResetOutcomeData outcome = toNative
                    ? mbean.resetAllHandlers(includeSticky, true)
                    : mbean.resetAllHandlers(includeSticky);
            List<String> reverted = outcome.getRevertedHandlerRefs();
            List<String> skippedSticky = outcome.getSkippedStickyHandlerRefs();
            if (json) {
                out.println(Json.resetAllHandlers(reverted, skippedSticky));
                return CliError.OK;
            }
            if (reverted.isEmpty() && skippedSticky.isEmpty()) {
                out.println("No handler overrides to reset.");
                return CliError.OK;
            }
            out.println(toNative
                    ? "Reset " + reverted.size() + " handler(s) to their native level (until restart)."
                    : "Reverted " + reverted.size() + " handler override(s).");
            printSkippedSticky(out, "sticky handler override(s)", skippedSticky);
            return CliError.OK;
        };
    }

    /** The vendor-rule line the rule-reset forms share (doc/specs/alter-rule.md "Reset", A8). */
    private static void printVendorReset(java.io.PrintStream out, List<String> vendorReset, boolean toNative) {
        if (vendorReset.isEmpty()) {
            return;
        }
        out.println((toNative
                ? "Switched off " + vendorReset.size() + " vendor rule(s) until the application restarts: "
                : "Put " + vendorReset.size() + " vendor rule(s) back to the vendor definition: ")
                + String.join(", ", vendorReset));
    }

    /** The "left N sticky override(s) in place" line every bulk/pattern reset form shares (doc/specs/reset-command-surface.md, Decision #1). */
    private static void printSkippedSticky(java.io.PrintStream out, String noun, List<String> skipped) {
        if (skipped.isEmpty()) {
            return;
        }
        out.println("Left " + skipped.size() + " " + noun + " in place (pass --include-sticky to include them): "
                + String.join(", ", skipped));
    }

    /**
     * {@code logctl doctor} — doc/specs/doctor.md "The operation". Read-only:
     * no target, no tier, nothing to confirm.
     */
    static Command doctor(boolean json) {
        return (mbean, out, in, interactive) -> {
            List<DoctorFindingData> findings = mbean.diagnose();
            if (json) {
                out.println(Json.doctor(findings));
                return CliError.OK;
            }
            if (findings.isEmpty()) {
                out.println("No checks could run against this JVM.");
                printStormPointer(mbean, out);
                return CliError.OK;
            }
            boolean showContext = spansMultipleContexts(findings, DoctorFindingData::getContext);
            int critical = 0;
            int warning = 0;
            int info = 0;
            int clean = 0;
            for (DoctorFindingData f : findings) {
                switch (f.getSeverity()) {
                    case "CRITICAL" -> critical++;
                    case "WARNING" -> warning++;
                    case "INFO" -> info++;
                    default -> clean++;
                }
                StringBuilder line = new StringBuilder();
                if (showContext) {
                    line.append('[').append(orDash(f.getContext())).append("] ");
                }
                String bracket = "[" + severityLabel(f.getSeverity()) + "]";
                line.append(bracket.length() < 8 ? String.format("%-8s", bracket) : bracket + " ")
                        .append(f.getSummary());
                out.println(line);
                if (f.getDetail() != null) {
                    out.println("        " + f.getDetail());
                }
                if (f.getSuggestedFix() != null) {
                    out.println("        suggested: " + f.getSuggestedFix());
                }
            }
            out.println();
            out.println(Json.checksRun(findings) + " checks run — " + critical + " critical, " + warning
                    + " warning, " + info + " info, " + clean + " clean.");
            printStormPointer(mbean, out);
            return CliError.OK;
        };
    }

    /**
     * doc/specs/storm-detection.md Decision #10: a standalone {@code storms}
     * command, with {@code doctor} printing a one-line pointer when storms
     * are active -- read-only, no effect on findings/checksRun. Guarded: an
     * older agent that predates this operation, or any failure reaching it,
     * must never turn {@code doctor}'s "never exits non-zero for what it
     * finds" guarantee into a hard failure over a pointer line.
     */
    private static void printStormPointer(org.logaperture.control.jmx.LevelControlMXBean mbean, java.io.PrintStream out) {
        // doc/specs/storm-detection-toggle.md T9: an informational line, not a finding -- disabled is
        // the default, not a problem.
        StormDetectionData stormDetection = stormDetectionOrNull(mbean);
        if (stormDetection != null && !stormDetection.isEnabled()) {
            out.println("Storm detection is disabled — see 'logctl enable storms'.");
            return;
        }
        int ongoingStorms;
        try {
            ongoingStorms = mbean.activeStorms(0).getOngoingCount();
        } catch (RuntimeException e) {
            return;
        }
        if (ongoingStorms > 0) {
            out.println(ongoingStorms + (ongoingStorms == 1 ? " log storm is" : " log storms are")
                    + " currently ongoing — see 'logctl storms'.");
        }
    }

    /**
     * doc/specs/quarkus-extension.md #7: {@code agent} or {@code extension}. An agent older than the
     * extension reports nothing, and is always an agent.
     */
    static String delivery(EnvironmentReportData report) {
        return report.getDelivery() == null ? "agent" : report.getDelivery();
    }

    /**
     * {@code logctl env} — doc/specs/environment-report.md "The operation".
     * Read-only, like {@code doctor}/{@code top}: no target, no tier,
     * nothing to confirm. {@code logctl}'s own version is stitched in
     * locally ({@link Main#version()}) alongside the agent-reported facts —
     * it's not on the wire shape at all (doc/specs/environment-report.md
     * "Data model": "Deliberately no {@code cliVersion} field").
     */
    static Command env(boolean json) {
        return (mbean, out, in, interactive) -> {
            EnvironmentReportData report = mbean.environmentReport();
            String cliVersion = Main.version();
            if (json) {
                out.println(Json.env(report, cliVersion));
                return CliError.OK;
            }
            List<List<String>> rows = new ArrayList<>();
            rows.add(List.of("LogAperture " + delivery(report), report.getAgentVersion() + "  (logctl " + cliVersion + ")"));
            rows.add(List.of("Java", report.getJavaVersion() + "  " + report.getJavaVendor()));
            rows.add(List.of("OS", report.getOsName() + " " + report.getOsVersion() + "  " + report.getOsArch()));
            if (report.getBackendName() != null) {
                rows.add(List.of("Logging backend", nameAndVersion(report.getBackendName(), report.getBackendVersion())));
            }
            if (report.getContainerName() != null) {
                rows.add(List.of("Framework/container",
                        nameAndVersion(report.getContainerName(), report.getContainerVersion())));
            }
            // doc/specs/instance-identity.md: only when there is a name; an App Service id in full, so it
            // can be pasted into `az webapp ssh --instance`.
            if (report.getInstance() != null) {
                rows.add(List.of("Instance", report.getInstance() + "  (" + instanceSourceLabel(report) + ")"));
            }
            // Decision #5: shown either way, including "not set" -- the next
            // question in most support threads, closed in the same paste.
            rows.add(List.of("Diagnostics level",
                    report.getDiagnosticsLevel() != null ? report.getDiagnosticsLevel() : Format.NONE));
            // Same "shown either way" convention -- doc/specs/environment-report.md
            // "State file": absent persistence is itself diagnostically useful,
            // not a fact to quietly drop the line for.
            rows.add(List.of("State file",
                    report.getStateFilePath() != null ? report.getStateFilePath() : Format.NONE));
            // doc/specs/vendor-defaults.md "Surfaces": shown either way, like the state file.
            rows.add(List.of("Vendor defaults", report.getVendorDefaultsPath() != null
                    ? report.getVendorDefaultsPath() + "  " + report.getVendorDefaultsStatus()
                    : orDash(report.getVendorDefaultsStatus())));
            out.println(Format.table(rows));
            return CliError.OK;
        };
    }

    /**
     * How {@code status} and {@code env} name where an instance name came from, with the App Service id when it isn't
     * the name itself (doc/specs/instance-identity.md I9).
     */
    static String instanceSourceLabel(EnvironmentReportData report) {
        String id = report.getInstanceId();
        return sourceLabel(report) + (id == null || id.equals(report.getInstance()) ? "" : ", id " + id);
    }

    private static String sourceLabel(EnvironmentReportData report) {
        String source = report.getInstanceSource();
        if (source == null) {
            return "unknown source";
        }
        return switch (source) {
            case "azure-app-service" -> "Azure App Service";
            case "kubernetes" -> "Kubernetes pod";
            case "configured" -> "logaperture.instanceId";
            default -> source;
        };
    }

    private static String nameAndVersion(String name, String version) {
        return version == null ? name : name + " " + version;
    }

    /**
     * {@code logctl list handlers} — the addressable handler catalog (doc/specs/
     * handler-floor-control.md "The handler catalog", issue #15). Read-only,
     * no target, nothing to confirm — the counterpart to {@code logctl
     * levels} for handlers.
     */
    static Command listHandlers(boolean showAll, boolean json) {
        return (mbean, out, in, interactive) -> {
            List<HandlerInfoData> catalog = mbean.listHandlers();
            List<HandlerInfoData> rows = showAll
                    ? catalog
                    : catalog.stream().filter(row -> row.isOverrideActive() || row.getVendorDefault() != null).toList();
            if (json) {
                out.println(Json.handlers(rows));
                return CliError.OK;
            }
            if (rows.isEmpty()) {
                out.println(catalog.isEmpty()
                        ? "This framework's handlers have no level of their own — nothing to list."
                        : "No handlers have an active override or vendor default.");
                return CliError.OK;
            }
            boolean showContext = spansMultipleContexts(rows, HandlerInfoData::getContext);
            boolean showVendor = rows.stream().anyMatch(row -> row.getVendorDefault() != null);
            boolean showRecipe = rows.stream().anyMatch(row -> row.getOverrideRecipe() != null);
            List<List<String>> table = new ArrayList<>();
            for (HandlerInfoData row : rows) {
                boolean notALiveHandler = !isLiveHandler(row);
                List<String> cells = new ArrayList<>();
                if (showContext) {
                    cells.add(orDash(row.getContext()));
                }
                cells.add(orDash(row.getRef()));
                cells.add(orDash(row.getLevel()));
                if (showVendor) {
                    cells.add(vendorCell(row.getVendorDefault(), row.isResetToNative()));
                }
                cells.add(notALiveHandler ? Format.NONE : (row.isPersistent() ? "file" : "no"));
                // DEFAULT_HANDLERS (issue #28) has no target path of its own -- this
                // otherwise-unused cell shows its current members instead.
                cells.add(row.getMembersSummary() != null ? row.getMembersSummary() : orDash(row.getTargetPath()));
                cells.add(handlerCatalogOverrideCell(row));
                if (showRecipe) {
                    cells.add(orDash(row.getOverrideRecipe()));
                }
                table.add(cells);
            }
            List<String> headers = new ArrayList<>();
            if (showContext) {
                headers.add("CONTEXT");
            }
            headers.addAll(List.of("HANDLER", "LEVEL"));
            if (showVendor) {
                headers.add("VENDOR");
            }
            headers.addAll(List.of("PERSISTS", "TARGET", "OVERRIDE"));
            if (showRecipe) {
                headers.add("RECIPE");
            }
            out.println(Format.table(headers, table));
            return CliError.OK;
        };
    }

    /**
     * {@code logctl list rules} — every attached content-based rule, across
     * every registered context (doc/specs/rule-pipeline-foundation.md
     * "Command surface"). No concrete rule type ships in this slice, so this
     * is always empty until #72/#34 add one — exercised here against a
     * stubbed report in tests.
     */
    static Command listRules(boolean json) {
        return listRules(false, json);
    }

    /** @param verbose doc/specs/list-rules-verbose.md: add the {@code EXPRESSION} column */
    static Command listRules(boolean verbose, boolean json) {
        return (mbean, out, in, interactive) -> {
            List<org.logaperture.control.jmx.RuleData> rows = mbean.listRules();
            if (json) {
                out.println(Json.rules(rows));
                return CliError.OK;
            }
            if (rows.isEmpty()) {
                out.println("No rules attached.");
                return CliError.OK;
            }
            out.println(rulesTable(rows, verbose));
            return CliError.OK;
        };
    }

    /**
     * {@code logctl list recipes} -- doc/specs/recipes.md "logctl list recipes". {@code verbose}
     * shows full source locations, the recipes a vendor or folder recipe shadows, and each
     * unreadable file's errors (#11).
     */
    static Command listRecipes(boolean verbose, boolean json) {
        return (mbean, out, in, interactive) -> {
            RecipeListData list = mbean.listRecipes();
            if (json) {
                out.println(Json.recipes(list));
                return CliError.OK;
            }
            List<RecipeData> rows = list.getRecipes().stream().filter(row -> verbose || !row.isShadowed()).toList();
            if (rows.isEmpty()) {
                out.println("No recipes found. Libraries' recipes appear once the library has loaded.");
            } else {
                List<List<String>> table = new ArrayList<>();
                boolean ambiguous = false;
                for (RecipeData row : rows) {
                    ambiguous |= row.isAmbiguous() && !row.isShadowed();
                    List<String> cells = new ArrayList<>(List.of(row.getId(),
                            row.isOffered() ? row.getSummary() : "(no longer offered)"));
                    if (!row.isOffered()) {
                        cells.add(Format.NONE); // B7: still applied, so it can be found and reset
                    } else if (verbose) {
                        cells.add(row.getSourceLocation());
                    } else {
                        int others = row.getOtherSourceLabels().size();
                        cells.add(row.getSourceLabel() + (others == 0 ? "" : " (+" + others + " more)"));
                    }
                    cells.add(RecipeCommands.appliedCell(row));
                    if (verbose) {
                        cells.add(recipeNote(row));
                    }
                    table.add(cells);
                }
                List<String> headers = new ArrayList<>(List.of("ID", "SUMMARY", "SOURCE", "APPLIED"));
                if (verbose) {
                    headers.add("NOTE");
                }
                out.println(Format.table(headers, table));
                if (ambiguous) {
                    out.println("Some recipes share an id but differ between sources -- pick one with "
                            + "'logctl show recipe <id> --from <source>'.");
                }
            }
            List<RecipeFileProblemData> broken = list.getBrokenFiles();
            if (!broken.isEmpty() && !verbose) {
                out.println(broken.size() + (broken.size() == 1 ? " recipe file" : " recipe files")
                        + " could not be read -- see logctl list recipes --verbose");
            }
            if (verbose) {
                for (RecipeFileProblemData file : broken) {
                    out.println();
                    out.println("Could not read " + file.getSourceLocation() + ":");
                    for (String error : file.getErrors()) {
                        out.println("  " + error);
                    }
                }
            }
            return CliError.OK;
        };
    }

    private static String recipeNote(RecipeData row) {
        List<String> notes = new ArrayList<>();
        if (row.isShadowed()) {
            notes.add("shadowed");
        } else if (row.isAmbiguous()) {
            notes.add("needs --from");
        }
        if (!row.getOtherSourceLabels().isEmpty()) {
            notes.add("also " + String.join(", ", row.getOtherSourceLabels()));
        }
        return String.join("; ", notes);
    }

    /**
     * {@code logctl show recipe <id>} -- doc/specs/recipes.md "logctl show recipe": what the
     * recipe is for, where it came from, and each change against the live level. A change that
     * would be skipped or refused shows why instead of an arrow.
     */
    static Command showRecipe(String id, String from, boolean json) {
        return (mbean, out, in, interactive) -> {
            RecipeDetailData detail = mbean.showRecipe(id, from);
            if (json) {
                out.println(Json.recipe(detail));
                return CliError.OK;
            }
            RecipeCommands.printRecipe(out, detail);
            return CliError.OK;
        };
    }

    /** {@code list rules}' table, also {@code status}'s rules table (issue #170) without {@code verbose}. */
    private static String rulesTable(List<org.logaperture.control.jmx.RuleData> rows, boolean verbose) {
        boolean showContext = spansMultipleContexts(rows, org.logaperture.control.jmx.RuleData::getContext);
        boolean showRecipe = rows.stream().anyMatch(row -> row.getRecipe() != null);
        List<List<String>> table = new ArrayList<>();
        for (org.logaperture.control.jmx.RuleData row : rows) {
            List<String> cells = new ArrayList<>();
            if (showContext) {
                cells.add(orDash(row.getContext()));
            }
            cells.add(row.getId());
            cells.add(row.getLoggerName());
            if (verbose) {
                cells.add(RuleExpression.of(row));
            }
            cells.add(row.getAction());
            cells.add(ruleTierCell(row));
            cells.add(ruleExpiresCell(row));
            cells.add(String.valueOf(row.getHitCount()));
            if (showRecipe) {
                cells.add(orDash(row.getRecipe()));
            }
            table.add(cells);
        }
        List<String> headers = new ArrayList<>();
        if (showContext) {
            headers.add("CONTEXT");
        }
        headers.addAll(List.of("ID", "LOGGER"));
        if (verbose) {
            headers.add("EXPRESSION");
        }
        headers.addAll(List.of("ACTION", "TIER", "EXPIRES", "HITS"));
        if (showRecipe) {
            headers.add("RECIPE");
        }
        return Format.table(headers, table);
    }

    /** A deadline as {@code status} shows one, local time and time remaining (issue #171); {@code --json} keeps the instant. */
    private static String ruleExpiresCell(org.logaperture.control.jmx.RuleData row) {
        if (row.getExpiresAt() == null) {
            return Format.NONE;
        }
        return Format.clock(row.getExpiresAt()) + " (" + Format.relative(row.getExpiresAt()) + ")";
    }

    /**
     * doc/specs/alter-rule.md A10: a vendor rule shows its origin instead of a tier -- plus the
     * alteration's tier when altered, or {@code (off)} when switched off until restart.
     */
    private static String ruleTierCell(org.logaperture.control.jmx.RuleData row) {
        if (row.getOrigin() == null) {
            return row.getTier();
        }
        if (row.isToNative()) {
            return row.getOrigin() + " (off)";
        }
        return row.isAltered() ? row.getOrigin() + ", " + row.getTier() : row.getOrigin();
    }

    /**
     * {@code logctl reset rule <id>} — refuses on a {@code STICKY} rule
     * without {@code --include-sticky}, same single-named-target shape
     * {@code reset logger <exact-name>} already uses (doc/specs/
     * rule-pipeline-foundation.md "Command surface").
     */
    static Command resetRule(String id, boolean includeSticky, boolean json) {
        return resetRule(id, includeSticky, false, json);
    }

    /**
     * @param toNative doc/specs/alter-rule.md "Reset" (A8): a {@code vendor:} rule is switched off
     *                 until restart instead of put back to the vendor's definition; an operator
     *                 rule is removed either way
     */
    static Command resetRule(String id, boolean includeSticky, boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            org.logaperture.control.jmx.RuleData result = mbean.resetRule(id, includeSticky, toNative);
            if (json) {
                out.println(Json.resetRule(id, result));
                return CliError.OK;
            }
            if (result == null) {
                out.println("rule " + id + " — nothing to reset.");
            } else if (result.getOrigin() == null) {
                out.println("rule " + id + " → removed.");
            } else if (result.isToNative()) {
                out.println("rule " + id + " → switched off until the application restarts.");
            } else {
                out.println("rule " + id + " → back to the vendor definition.");
            }
            return CliError.OK;
        };
    }

    /**
     * {@code logctl alter rule <id>} — doc/specs/alter-rule.md "Command surface". Changes only the
     * parts given; prints the definition before and after in {@code list rules --verbose} form.
     * An unknown id is an error (A4): there is nothing to alter.
     */
    static Command alterRule(String id, RuleAlteration alteration, boolean json) {
        return (mbean, out, in, interactive) -> {
            org.logaperture.control.jmx.RuleAlterationData result = mbean.alterRule(id,
                    alteration.messageContains(), alteration.messageIgnoreCase(), alteration.clearMessage(),
                    alteration.throwableType(), alteration.clearThrowable(), alteration.throwableMessageContains(),
                    alteration.clearThrowableMessage(), alteration.anyCause(), alteration.belowLevel(),
                    alteration.sampleFullEnabled(), alteration.sampleFullEveryMillis(), alteration.frames(),
                    alteration.collapseCauses(), alteration.reason(), alteration.tierName(),
                    alteration.forSeconds());
            if (result == null) {
                throw new CliError(CliError.USAGE, "No rule with id '" + id + "' -- see 'logctl list rules'.");
            }
            if (json) {
                out.println(Json.alterRule(result));
                return CliError.OK;
            }
            org.logaperture.control.jmx.RuleData rule = result.getRule();
            if (!result.isChanged()) {
                out.println("rule " + id + " — no change.");
                return CliError.OK;
            }
            out.println("rule " + id + " (" + rule.getAction() + ", " + rule.getLoggerName() + ") altered");
            out.println("  was: " + result.getPreviousExpression());
            out.println("  now: " + RuleExpression.of(rule));
            String previousLifetime = alterationLifetime(result.getPreviousTier(), result.getPreviousExpiresAt());
            String lifetime = rule.getOrigin() != null && !rule.isAltered() ? rule.getOrigin()
                    : alterationLifetime(rule.getTier(), rule.getExpiresAt());
            out.println("  tier: " + (lifetime.equals(previousLifetime) ? lifetime + ", unchanged"
                    : "was " + previousLifetime + ", now " + lifetime));
            return CliError.OK;
        };
    }

    private static String alterationLifetime(String tier, String expiresAt) {
        if (org.logaperture.control.jmx.RuleAlterationData.VENDOR_BASELINE_TIER.equals(tier)) {
            return tier;
        }
        return tierDetail(tier, expiresAt);
    }

    /**
     * {@code logctl alter rule}'s parsed parts -- each {@code null} (or {@code clear…} {@code
     * false}) is kept as the rule has it (doc/specs/alter-rule.md "Patch semantics").
     *
     * @param tierName {@code null} to keep the rule's lifetime
     */
    record RuleAlteration(String messageContains, boolean messageIgnoreCase, boolean clearMessage,
            String throwableType, boolean clearThrowable, String throwableMessageContains,
            boolean clearThrowableMessage, Boolean anyCause, String belowLevel, Boolean sampleFullEnabled,
            Long sampleFullEveryMillis, Integer frames, Boolean collapseCauses, String reason, String tierName,
            long forSeconds) {
    }

    /**
     * Runs one command per chosen item, in turn -- the guided commands' apply step (doc/specs/
     * guided-commands.md #1). With several, a refused one doesn't stop the others: refusals are printed
     * after the successes and the exit code is the first failure's (guided-add-rule.md G10). With one, a
     * failure is the command's, reported by {@code Main}.
     *
     * @param names each command's item, naming it in its refusal line
     */
    static int runEach(org.logaperture.control.jmx.LevelControlMXBean mbean, java.io.PrintStream out,
            java.io.PrintStream err, java.io.InputStream in, boolean interactive, List<String> names,
            List<Command> commands) {
        if (commands.size() == 1) {
            return commands.get(0).run(mbean, out, err, in, interactive);
        }
        List<String> refusals = new ArrayList<>();
        int exitCode = CliError.OK;
        for (int i = 0; i < commands.size(); i++) {
            try {
                commands.get(i).run(mbean, out, err, in, interactive);
            } catch (RuntimeException e) {
                Main.Failure failure = Main.failureOf(e);
                refusals.add(names.get(i) + ": " + failure.message());
                if (exitCode == CliError.OK) {
                    exitCode = failure.exitCode();
                }
            }
        }
        for (String refusal : refusals) {
            err.println(refusal);
        }
        return exitCode;
    }

    /**
     * {@code logctl add rule} -- doc/specs/drop-rule.md and doc/specs/trim-rule.md "Command surface",
     * with the pattern targets and guided questions of doc/specs/guided-add-rule.md.
     */
    static Command addRule(AddRuleRequest request) {
        return new AddRuleCommand(request);
    }

    /** A complete {@code add rule drop} with one exact target -- the shape the parser produced before guided mode. */
    static Command addRuleDrop(String target, String messageContains, boolean messageIgnoreCase,
            String throwableType, String throwableMessageContains, boolean anyCause, String belowLevel,
            boolean sampleFullEnabled, long sampleFullEveryMillis, String reason, String tierName, long forSeconds,
            boolean json) {
        return addRule(new AddRuleRequest(AddRuleRequest.DROP, target, messageContains, messageIgnoreCase,
                throwableType, throwableMessageContains, anyCause, belowLevel, sampleFullEnabled,
                sampleFullEveryMillis, null, false, new Parser.TierChoice(tierName, forSeconds), reason, false, json));
    }

    /** A complete {@code add rule trim} with one exact target, as {@link #addRuleDrop}. */
    static Command addRuleTrim(String target, String messageContains, boolean messageIgnoreCase,
            String throwableType, String throwableMessageContains, boolean anyCause, String belowLevel, int frames,
            boolean collapseCauses, String reason, String tierName, long forSeconds, boolean json) {
        return addRule(new AddRuleRequest(AddRuleRequest.TRIM, target, messageContains, messageIgnoreCase,
                throwableType, throwableMessageContains, anyCause, belowLevel, null, null, frames, collapseCauses,
                new Parser.TierChoice(tierName, forSeconds), reason, false, json));
    }

    /** {@code logctl reset rules} — removes every operator rule and resets every vendor rule, across every registered context. */
    static Command resetAllRules(boolean includeSticky, boolean json) {
        return resetAllRules(includeSticky, false, json);
    }

    /** @param toNative switch vendor rules off until restart (doc/specs/alter-rule.md "Reset", A8) */
    static Command resetAllRules(boolean includeSticky, boolean toNative, boolean json) {
        return (mbean, out, in, interactive) -> {
            org.logaperture.control.jmx.RuleResetOutcomeData outcome = mbean.resetAllRules(includeSticky, toNative);
            List<String> removed = outcome.getRemovedIds();
            List<String> skippedSticky = outcome.getSkippedStickyIds();
            List<String> vendorReset = outcome.getVendorResetIds();
            if (json) {
                out.println(Json.resetAllRules(removed, skippedSticky, vendorReset));
                return CliError.OK;
            }
            if (removed.isEmpty() && skippedSticky.isEmpty() && vendorReset.isEmpty()) {
                out.println("No rules to reset.");
                return CliError.OK;
            }
            if (!removed.isEmpty()) {
                out.println("Removed " + removed.size() + " rule(s).");
            }
            printVendorReset(out, vendorReset, toNative);
            printSkippedSticky(out, "sticky rule(s)", skippedSticky);
            return CliError.OK;
        };
    }

    /**
     * {@code logctl export vendor-defaults [--out <file>] [--force]} -- doc/specs/vendor-defaults-export.md
     * "Command". The agent builds and validates the file; this prints it, or writes it to {@code
     * outPath} via a temporary file in the same directory and a rename, so a failed write never
     * leaves a partial file. An existing {@code outPath} is refused unless {@code force}.
     */
    static Command exportVendorDefaults(String outPath, boolean force) {
        return new Command() {
            @Override
            public int run(org.logaperture.control.jmx.LevelControlMXBean mbean, java.io.PrintStream out,
                    java.io.InputStream in, boolean interactive) {
                return run(mbean, out, new java.io.PrintStream(java.io.OutputStream.nullOutputStream()), in,
                        interactive);
            }

            @Override
            public int run(org.logaperture.control.jmx.LevelControlMXBean mbean, java.io.PrintStream out,
                    java.io.PrintStream err, java.io.InputStream in, boolean interactive) {
                java.nio.file.Path target = outPath == null ? null
                        : java.nio.file.Path.of(outPath).toAbsolutePath().normalize();
                if (target != null && java.nio.file.Files.exists(target) && !force) {
                    throw new CliError(CliError.UNEXPECTED, target + " already exists -- pass --force to "
                            + "overwrite it.");
                }
                String text = mbean.exportVendorDefaults();
                String summary = exportSummary(text);
                if (summary.isEmpty()) {
                    err.println("Nothing to export: no vendor defaults file and no sticky settings.");
                }
                if (target == null) {
                    out.print(text);
                    return CliError.OK;
                }
                writeAtomically(target, text);
                out.println("Wrote " + (summary.isEmpty() ? "no settings" : summary) + " to " + target + ".");
                return CliError.OK;
            }
        };
    }

    /** E.g. {@code "3 loggers, 1 handler, default handlers, 2 rules"}, counted from the file's own sections; empty if none. */
    static String exportSummary(String text) {
        Map<String, Integer> counts = new java.util.LinkedHashMap<>();
        String section = null;
        for (String line : text.lines().toList()) {
            if (line.isEmpty()) {
                continue; // a blank line inside a recipe's '|' description
            }
            if (!line.startsWith(" ") && !line.startsWith("#") && line.endsWith(":")) {
                section = line.substring(0, line.length() - 1);
                counts.put(section, 0);
            } else if (section != null && line.startsWith("  - ")) {
                counts.merge(section, 1, Integer::sum);
            } else if (!line.startsWith(" ")) {
                section = null;
            }
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            int n = entry.getValue();
            switch (entry.getKey()) {
                case "loggers" -> parts.add(n + (n == 1 ? " logger" : " loggers"));
                case "handlers" -> parts.add(n + (n == 1 ? " handler" : " handlers"));
                case "defaultHandlers" -> parts.add("default handlers");
                case "rules" -> parts.add(n + (n == 1 ? " rule" : " rules"));
                case "recipes" -> parts.add(n + (n == 1 ? " recipe" : " recipes"));
                default -> { }
            }
        }
        return String.join(", ", parts);
    }

    /** POSIX permissions only; a no-op on a file system without them. */
    private static void copyPermissions(java.nio.file.Path from, java.nio.file.Path to) throws java.io.IOException {
        try {
            java.nio.file.Files.setPosixFilePermissions(to, java.nio.file.Files.getPosixFilePermissions(from));
        } catch (UnsupportedOperationException notPosix) {
            // nothing to copy
        }
    }

    private static void writeAtomically(java.nio.file.Path target, String text) {
        java.nio.file.Path directory = target.getParent();
        java.nio.file.Path temp = null;
        try {
            // Not Files.createTempFile: that is always owner-only (0600), and the rename would carry it
            // onto the vendor file -- which the application's own account then can't read (a code-review
            // finding). createFile applies the umask, like any file the user writes; an overwritten file
            // keeps its own permissions.
            temp = directory.resolve("." + target.getFileName() + "." + java.util.UUID.randomUUID() + ".tmp");
            java.nio.file.Files.createFile(temp);
            if (java.nio.file.Files.exists(target)) {
                copyPermissions(target, temp);
            }
            java.nio.file.Files.writeString(temp, text, java.nio.charset.StandardCharsets.UTF_8);
            try {
                java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE);
            } catch (java.nio.file.AtomicMoveNotSupportedException e) {
                java.nio.file.Files.move(temp, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (java.io.IOException e) {
            if (temp != null) {
                try {
                    java.nio.file.Files.deleteIfExists(temp);
                } catch (java.io.IOException ignored) {
                    // best effort -- the write already failed and is being reported
                }
            }
            throw new CliError(CliError.UNEXPECTED, "Can't write " + target + ": " + e.getMessage());
        }
    }

    /**
     * {@code logctl top} — doc/specs/top.md "The operation". Read-only, like
     * {@code doctor}; unlike it, rate and the stack-trace percentage are
     * computed here from the raw counts plus how long measurement has been
     * running, not carried on the wire (doc/specs/top.md "Data model").
     */
    static Command top(int limit, boolean json) {
        return (mbean, out, in, interactive) -> {
            TopReportData report = mbean.topLoggers(limit);
            if (json) {
                HandlerCensus census = handlerCensus(mbean);
                out.println(census == null ? Json.top(report) : Json.top(report, census.persistent()));
                return CliError.OK;
            }
            List<LoggerByteCountData> loggers = report.getLoggers();
            String startedAtRaw = report.getMeasurementStartedAt();
            if (loggers.isEmpty() || startedAtRaw == null) {
                HandlerCensus census = handlerCensus(mbean);
                if (loggers.isEmpty() && census != null && census.persistent() == 0) {
                    out.println("No log files to measure: `top` counts bytes written to files, and this "
                            + "application's handlers write to none (found: " + String.join(", ", census.liveNames())
                            + ").");
                    out.println("See `logctl list handlers`; send output to a file to measure it.");
                    return CliError.OK;
                }
                out.println("No byte-volume measurements available yet.");
                return CliError.OK;
            }
            boolean showContext = spansMultipleContexts(loggers, LoggerByteCountData::getContext);
            Instant startedAt = Instant.parse(startedAtRaw);
            double hoursElapsed = Math.max(1.0 / 3_600, Duration.between(startedAt, Instant.now()).toMillis() / 3_600_000.0);

            List<List<String>> table = new ArrayList<>();
            for (LoggerByteCountData row : loggers) {
                double bytesPerHour = row.getTotalBytes() / hoursElapsed;
                long pct = row.getTotalBytes() == 0 ? 0 : Math.round(100.0 * row.getStackTraceBytes() / row.getTotalBytes());
                List<String> cells = new ArrayList<>();
                if (showContext) {
                    cells.add('[' + orDash(row.getContext()) + ']');
                }
                cells.add(row.getLoggerName());
                cells.add(Format.bytes(bytesPerHour) + "/h");
                cells.add("(" + Format.bytes(bytesPerHour * 24) + "/day)");
                cells.add(pct + "% stack traces");
                table.add(cells);
            }
            out.println(Format.table(table));
            out.println();
            out.println("measured over " + Format.elapsed(Duration.between(startedAt, Instant.now()))
                    + " (since agent start, " + startedAt + ") — " + report.getTrackedCount()
                    + (report.getTrackedCount() == 1 ? " logger" : " loggers") + " tracked.");
            return CliError.OK;
        };
    }

    /**
     * A catalog row that is a real handler, not an aggregate such as {@code ALL_HANDLERS} or
     * {@code DEFAULT_HANDLERS}, which have no level, sink or target of their own.
     */
    private static boolean isLiveHandler(HandlerInfoData row) {
        return row.getLevel() != null || row.isPersistent() || row.getTargetPath() != null
                || row.getAutoFlush() != null;
    }

    /** What {@code top} needs to know about the handlers: how many write to a file, and the live names. */
    private record HandlerCensus(int persistent, List<String> liveNames) {
    }

    /**
     * The handler census for {@code top}'s "nothing to measure" explanation (doc/specs/top-no-file-output.md
     * TN1, TN4), or {@code null} if the answer is unknown: the lookup failed (the explanation is an
     * improvement on a report that already worked, never a new way for {@code top} to fail), or the
     * framework lists no handlers at all (Logback, say), which says nothing about files.
     */
    private static HandlerCensus handlerCensus(LevelControlMXBean mbean) {
        try {
            List<HandlerInfoData> live = mbean.listHandlers().stream().filter(Commands::isLiveHandler).toList();
            if (live.isEmpty()) {
                return null;
            }
            int persistent = (int) live.stream().filter(HandlerInfoData::isPersistent).count();
            return new HandlerCensus(persistent, live.stream().map(HandlerInfoData::getRef).toList());
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * {@code logctl enable|disable storms} -- doc/specs/storm-detection-toggle.md "Turning it on or off
     * at runtime". Sets the position named, whatever the current one; exit 0 either way.
     */
    static Command setStormDetection(boolean enable, String reason, Parser.TierChoice tier, boolean json) {
        return (mbean, out, in, interactive) -> {
            StormDetectionData change;
            try {
                change = mbean.setStormDetection(enable, reason, tier.tierName(), tier.forSeconds());
            } catch (RuntimeException e) {
                if (isMissingOperation(e)) {
                    throw new CliError(CliError.UNEXPECTED, "logctl: this agent does not support enabling or "
                            + "disabling storm detection; it is always on.");
                }
                throw e;
            }
            if (json) {
                out.println(Json.stormDetectionChange(change));
                return CliError.OK;
            }
            String now = position(change.isEnabled());
            if (!change.isChanged()) {
                out.println("Storm detection is already " + now + tierNote(change) + ". Nothing changed.");
                return CliError.OK;
            }
            StringBuilder line = new StringBuilder("Storm detection is now ").append(now)
                    .append(" (was ").append(position(change.isPrevious())).append(')');
            if ("FOR".equals(change.getTier())) {
                line.append(" until ").append(change.getExpiresAt()).append(", then ")
                        .append(position(!change.isEnabled())).append('.');
            } else if ("STICKY".equals(change.getTier())) {
                line.append(". Stays ").append(now).append(" across restarts.");
            } else {
                line.append('.');
            }
            if (change.isEnabled() && !change.isPrevious()) {
                line.append(" Measuring from ").append(change.getChangedAt()).append('.');
            } else if (!change.isEnabled() && change.isPrevious()) {
                line.append(" Storms tracked so far are kept as of ").append(change.getChangedAt()).append('.');
            }
            out.println(line);
            return CliError.OK;
        };
    }

    private static String position(boolean enabled) {
        return enabled ? "enabled" : "disabled";
    }

    /**
     * What the tier adds after the position (doc/specs/storm-detection-toggle.md "Surfaces"):
     * {@code " until <time>, then disabled"} for {@code FOR}, {@code " (sticky)"} for {@code
     * STICKY}, nothing for {@code SESSION}.
     */
    private static String tierNote(StormDetectionData detection) {
        if ("FOR".equals(detection.getTier())) {
            return " until " + detection.getExpiresAt() + ", then " + position(!detection.isEnabled());
        }
        return "STICKY".equals(detection.getTier()) ? " (sticky)" : "";
    }

    /**
     * {@code status}'s form of {@link #tierNote}, in parentheses: {@code " (until <time>, then
     * disabled)"}, {@code " (sticky)"}, or for {@code SESSION} {@code " (since <time>)"} after a
     * runtime change and nothing before one.
     */
    private static String statusTierNote(StormDetectionData detection) {
        String note = tierNote(detection);
        if (!note.isEmpty()) {
            return note.startsWith(" (") ? note : " (" + note.strip() + ")";
        }
        return detection.getChangedAt() != null ? " (since " + detection.getChangedAt() + ")" : "";
    }

    /**
     * The storm-detection switch, or {@code null} from an agent that predates it (alpha.3 and
     * earlier, where storm detection was always on) -- or any failure reaching it, since every
     * caller only adds a line for it.
     */
    private static StormDetectionData stormDetectionOrNull(LevelControlMXBean mbean) {
        try {
            return mbean.stormDetection();
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Whether {@code e} is the MXBean proxy's report of an operation the agent doesn't have: the
     * server's {@code ReflectionException} (wrapping {@code NoSuchMethodException}), which the proxy
     * rethrows wrapped, being checked.
     */
    static boolean isMissingOperation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof javax.management.ReflectionException) {
                return true;
            }
        }
        return false;
    }

    /** How {@code storms} says to turn detection on; a fleet's read says it its own way (FleetReads). */
    static final String ENABLE_STORMS_HINT = "Enable it with 'logctl enable storms', or start the agent with "
            + "--storm-detection=on.";

    /**
     * {@code logctl storms} — doc/specs/storm-detection.md "The operation".
     * Read-only, like {@code doctor}/{@code top}: no target, no tier, nothing
     * to confirm, never exits non-zero for what it finds.
     */
    static Command storms(int limit, boolean json) {
        return (mbean, out, in, interactive) -> {
            StormReportData report = mbean.activeStorms(limit);
            if (json) {
                out.println(Json.storms(report));
                return CliError.OK;
            }
            List<StormData> storms = report.getStorms();
            // doc/specs/storm-detection-toggle.md "How it is reported": disabled says so first, and what
            // was tracked before is shown as of the moment it was disabled.
            boolean disabled = !report.isDetectionEnabled();
            String changedAt = report.getDetectionChangedAt();
            StormDetectionData detection = changedAt == null ? null : stormDetectionOrNull(mbean);
            String tierNote = detection == null ? "" : tierNote(detection);
            if (disabled && (storms.isEmpty() || changedAt == null)) {
                out.println("Storm detection is disabled" + tierNote + ". " + ENABLE_STORMS_HINT);
                return CliError.OK;
            }
            if (disabled) {
                out.println("Storm detection is disabled since " + changedAt + tierNote
                        + ". Figures below are as of then.");
                out.println();
            } else if (!tierNote.isEmpty()) {
                out.println("Storm detection is enabled" + tierNote + ".");
                out.println();
            }
            if (storms.isEmpty()) {
                out.println("No log storms detected.");
                return CliError.OK;
            }
            boolean showContext = spansMultipleContexts(storms, StormData::getContext);
            Instant now = disabled ? Instant.parse(changedAt) : Instant.now();
            boolean textLeftOut = false;
            for (int i = 0; i < storms.size(); i++) {
                StormData storm = storms.get(i);
                boolean ongoing = "ONGOING".equals(storm.getStatus());
                StringBuilder header = new StringBuilder();
                if (showContext) {
                    header.append('[').append(orDash(storm.getContext())).append("] ");
                }
                header.append(ongoing ? "[ONGOING]  " : "[ENDED]    ");
                header.append(storm.getLoggerName()).append("  ")
                        .append(storm.getThrowableClass() != null ? storm.getThrowableClass() : "(no exception)");
                if (storm.getNormalizedMessage() != null) {
                    header.append("  \"").append(storm.getNormalizedMessage()).append('"');
                } else {
                    // through the hub (doc/specs/hub-more-commands.md M11): where in the code instead of the text
                    header.append("  ").append(storm.getLevel());
                    textLeftOut = true;
                }
                out.println(header);
                if (storm.getNormalizedMessage() == null && storm.getTopFrames() != null) {
                    for (String frame : storm.getTopFrames()) {
                        out.println("           at " + frame);
                    }
                }

                Instant firstEventAt = Instant.parse(storm.getFirstEventAt());
                Instant lastEventAt = Instant.parse(storm.getLastEventAt());
                String eventsFormatted = String.format(Locale.ROOT, "%,d", storm.getEventCount());
                if (ongoing) {
                    Duration elapsed = Duration.between(firstEventAt, now);
                    double minutes = Math.max(1.0 / 60, elapsed.toMillis() / 60_000.0);
                    long perMinute = Math.round(storm.getEventCount() / minutes);
                    out.println("           started " + firstEventAt + " (" + agoCoarse(elapsed) + " ago) — "
                            + eventsFormatted + " events — ~" + String.format(Locale.ROOT, "%,d", perMinute) + "/min");
                    if (storm.getFirstOccurrence() != null && !storm.getFirstOccurrence().isEmpty()) {
                        out.println(storm.getSampleEventNumber() > 0
                                ? "           sample (event #" + String.format(Locale.ROOT, "%,d", storm.getSampleEventNumber())
                                        + ", when the storm was detected):"
                                : "           sample (when the storm was detected):");
                        for (String line : storm.getFirstOccurrence().split("\n", -1)) {
                            out.println("             " + line);
                        }
                    }
                } else {
                    Instant endedAt = Instant.parse(storm.getEndedAt());
                    Duration span = Duration.between(firstEventAt, endedAt);
                    Duration since = Duration.between(endedAt, now);
                    out.println("           " + firstEventAt + "–" + endedAt + " (" + agoCoarse(span) + ") — "
                            + eventsFormatted + " events — ended " + agoCoarse(since) + " ago");
                }
                if (i < storms.size() - 1) {
                    out.println();
                }
            }
            out.println();
            String startedAt = report.getMeasurementStartedAt();
            out.println(report.getTrackedCount() + (report.getTrackedCount() == 1 ? " storm" : " storms")
                    + " tracked — " + report.getOngoingCount() + " ongoing, "
                    + (report.getTrackedCount() - report.getOngoingCount()) + " ended."
                    + (startedAt == null ? ""
                            : changedAt == null ? " measured since agent start, " + startedAt + "."
                            : " measured since " + startedAt + ".")
                    + (report.getNotRetainedCount() > 0
                            ? " (" + report.getNotRetainedCount() + " detected, not retained)" : ""));
            if (textLeftOut) {
                out.println("Message text and samples are left out: they don't go through the hub. Open the log, "
                        + "or use --target, to read them.");
            }
            return CliError.OK;
        };
    }

    /** Coarse elapsed rendering for {@code storms} -- seconds-precision below a minute, matching the spec's worked example ({@code 7m29s}). */
    private static String agoCoarse(Duration duration) {
        long totalSeconds = Math.max(0, duration.getSeconds());
        long minutes = totalSeconds / 60;
        long seconds = totalSeconds % 60;
        if (minutes == 0) {
            return seconds + "s";
        }
        if (seconds == 0) {
            return minutes + "m";
        }
        return minutes + "m" + seconds + "s";
    }

    /** {@code WARNING} renders as {@code WARN} in text mode (matching the blocking-handler warning's own convention); {@code --json} keeps the full enum name. */
    private static String severityLabel(String severity) {
        return "WARNING".equals(severity) ? "WARN" : severity;
    }

    /** Sorts soonest-revert first; {@code FOR} entries by their deadline, {@code STICKY}/{@code SESSION} (no deadline) last. */
    private static Instant revertSortKey(LoggerInfoData row) {
        return row.getExpiresAt() == null ? Instant.MAX : Instant.parse(row.getExpiresAt());
    }

    private static LoggerInfoData findLogger(List<LoggerInfoData> rows, String name) {
        return rows.stream().filter(r -> r.getName().equals(name)).findFirst().orElse(null);
    }

    private static String orDash(String value) {
        return value == null ? Format.NONE : value;
    }

    private static String overrideCell(LoggerInfoData row) {
        if (!row.isOverrideActive()) {
            return Format.NONE;
        }
        StringBuilder cell = new StringBuilder(orDash(row.getTier()));
        if ("FOR".equals(row.getTier()) && row.getExpiresAt() != null) {
            cell.append(", reverts ").append(Format.clock(row.getExpiresAt()))
                    .append(" (").append(Format.relative(row.getExpiresAt())).append(')');
        }
        if (row.getOverrideReason() != null) {
            cell.append(" — \"").append(row.getOverrideReason()).append('"');
        } else if (row.getOverrideForcedBy() != null) {
            cell.append(" — forced by ").append(row.getOverrideForcedBy()); // set-logger-force.md F10
        }
        return cell.toString();
    }

    private static String revertsCell(LoggerInfoData row) {
        if ("FOR".equals(row.getTier()) && row.getExpiresAt() != null) {
            return Format.clock(row.getExpiresAt()) + " (" + Format.relative(row.getExpiresAt()) + ")";
        }
        if ("SESSION".equals(row.getTier())) {
            return "until restart";
        }
        return "until reset";
    }

    private static String handlerCatalogOverrideCell(HandlerInfoData row) {
        if (!row.isOverrideActive()) {
            return Format.NONE;
        }
        StringBuilder cell = new StringBuilder();
        if ("AUTO".equals(row.getOverrideMode())) {
            cell.append("AUTO → ");
        }
        cell.append(orDash(row.getOverrideLevel()));
        if (!row.getOverrideFollows().isEmpty()) { // doc/specs/default-handlers-follow.md: its tier is the loggers'
            return cell.append(" (follows ").append(String.join(", ", row.getOverrideFollows())).append(')')
                    .toString();
        }
        cell.append(" (").append(orDash(row.getOverrideTier()));
        if ("FOR".equals(row.getOverrideTier()) && row.getOverrideExpiresAt() != null) {
            cell.append(", reverts ").append(Format.relative(row.getOverrideExpiresAt()));
        }
        if (!row.getOverrideThenFollows().isEmpty()) {
            cell.append(", then follows ").append(String.join(", ", row.getOverrideThenFollows()));
        }
        return cell.append(')').toString();
    }

    /** The reason given, else what the override follows (doc/specs/default-handlers-follow.md, as F10's {@code forced by}). */
    private static String handlerReasonCell(HandlerLevelOverrideData row) {
        if (row.getReason() != null) {
            return '"' + row.getReason() + '"';
        }
        if (!row.getFollows().isEmpty()) {
            return "follows " + String.join(", ", row.getFollows());
        }
        if (!row.getThenFollows().isEmpty()) {
            return "then follows " + String.join(", ", row.getThenFollows());
        }
        return Format.NONE;
    }

    private static String handlerRevertsCell(HandlerLevelOverrideData row) {
        if (!row.getFollows().isEmpty()) {
            // ends with the logger changes it follows, named once, in the REASON column
            return row.getFollows().size() == 1 ? "with the logger" : "with the loggers";
        }
        if ("FOR".equals(row.getTier()) && row.getExpiresAt() != null) {
            return Format.clock(row.getExpiresAt()) + " (" + Format.relative(row.getExpiresAt()) + ")";
        }
        if ("SESSION".equals(row.getTier())) {
            return "until restart";
        }
        return "until reset";
    }

    static String tierDetail(String tier, String expiresAt) {
        return switch (tier) {
            case "SESSION" -> "SESSION — until the JVM stops";
            case "STICKY" -> "STICKY — until reset";
            case "FOR" -> expiresAt == null
                    ? "FOR"
                    : "FOR, reverts " + Format.clock(expiresAt) + " local — "
                            + Format.relative(expiresAt);
            default -> tier;
        };
    }
}
