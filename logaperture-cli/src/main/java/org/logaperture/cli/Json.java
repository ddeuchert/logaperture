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

import org.logaperture.control.jmx.DescendantLevelData;
import org.logaperture.control.jmx.DoctorFindingData;
import org.logaperture.control.jmx.EnvironmentReportData;
import org.logaperture.control.jmx.RecipeApplyResultData;
import org.logaperture.control.jmx.RecipeChangeData;
import org.logaperture.control.jmx.RecipeData;
import org.logaperture.control.jmx.RecipeDetailData;
import org.logaperture.control.jmx.RecipeFileProblemData;
import org.logaperture.control.jmx.RecipeListData;
import org.logaperture.control.jmx.RecipeResetResultData;
import org.logaperture.control.jmx.FollowedHandlerData;
import org.logaperture.control.jmx.HandlerFloorData;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.HandlerLevelOverrideData;
import org.logaperture.control.jmx.LevelFloorData;
import org.logaperture.control.jmx.LevelOverrideData;
import org.logaperture.control.jmx.LoggerByteCountData;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.RuleAlterationData;
import org.logaperture.control.jmx.NotAppliedData;
import org.logaperture.control.jmx.RuleData;
import org.logaperture.control.jmx.SetLevelResultData;
import org.logaperture.control.jmx.SquelchedLoggerData;
import org.logaperture.control.jmx.StormData;
import org.logaperture.control.jmx.StormDetectionData;
import org.logaperture.control.jmx.StormReportData;
import org.logaperture.control.jmx.TopReportData;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.StringJoiner;

/**
 * A hand-written JSON writer for the {@code --json} output. The shapes are
 * tiny and fully controlled on both ends, so pulling in a JSON library
 * would add this graph's first third-party dependency for nothing — same
 * reasoning as doc/specs/persistence.md's hand-written state-file reader.
 * Object key order matches the {@code LoggerInfoData} / {@code
 * LevelOverrideData} getter order named in doc/specs/cli-transport.md.
 */
final class Json {

    private Json() {
    }

    /** {@code list loggers --json}: {@code {"loggers": [...]}}, an object like every other command's (issue #165). */
    static String listLoggers(List<LoggerInfoData> rows) {
        return new Obj().raw("loggers", loggers(rows)).toString();
    }

    static String loggers(List<LoggerInfoData> rows) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (LoggerInfoData row : rows) {
            array.add(logger(row));
        }
        return array.toString();
    }

    static String logger(LoggerInfoData row) {
        return loggerObj(row).toString();
    }

    private static Obj loggerObj(LoggerInfoData row) {
        return new Obj()
                .str("name", row.getName())
                .str("configuredLevel", row.getConfiguredLevel())
                .str("effectiveLevel", row.getEffectiveLevel())
                .bool("overrideActive", row.isOverrideActive())
                .str("overrideSource", row.getOverrideSource())
                .str("overrideReason", row.getOverrideReason())
                .str("tier", row.getTier())
                .str("expiresAt", row.getExpiresAt())
                .str("vendorDefaultLevel", row.getVendorDefaultLevel())
                .bool("resetToNative", row.isResetToNative())
                .str("recipe", row.getOverrideRecipe())
                .str("forcedBy", row.getOverrideForcedBy());
    }

    static String override(LevelOverrideData data) {
        return overrideObj(data).toString();
    }

    private static Obj overrideObj(LevelOverrideData data) {
        return new Obj()
                .str("loggerName", data.getLoggerName())
                .str("level", data.getLevel())
                .str("reason", data.getReason())
                .str("appliedAt", data.getAppliedAt())
                .str("source", data.getSource())
                .str("tier", data.getTier())
                .str("expiresAt", data.getExpiresAt())
                .str("forcedBy", data.getForcedBy());
    }

    /**
     * {@code setLogger}'s full JSON result: {@code overrides} — one entry
     * for an exact-name target, zero or more for a pattern (doc/specs/
     * pattern-selection-semantics.md) — plus {@code warnings}, one entry per
     * handler that will still swallow records at the new level
     * (doc/specs/handler-floor-control.md "Warning on level commands"),
     * empty on the common case of no such handler.
     */
    static String setLevelResult(SetLevelResultData result) {
        StringJoiner overrides = new StringJoiner(",", "[", "]");
        for (LevelOverrideData override : result.getOverrides()) {
            overrides.add(overrideObj(override).toString());
        }
        StringJoiner warnings = new StringJoiner(",", "[", "]");
        for (HandlerFloorData floor : result.getBlockingHandlers()) {
            warnings.add(new Obj()
                    .str("handlerRef", floor.getHandlerRef())
                    .str("currentLevel", floor.getCurrentLevel())
                    .toString());
        }
        StringJoiner descendants = new StringJoiner(",", "[", "]");
        for (DescendantLevelData descendant : result.getDescendants()) {
            descendants.add(new Obj()
                    .str("loggerName", descendant.getLoggerName())
                    .str("level", descendant.getLevel())
                    .str("kind", descendant.getKind())
                    .toString());
        }
        StringJoiner belowFloor = new StringJoiner(",", "[", "]");
        for (LevelFloorData notice : result.getBelowFloor()) {
            belowFloor.add(new Obj()
                    .str("loggerName", notice.getLoggerName())
                    .str("requested", notice.getRequested())
                    .str("lowest", notice.getLowest())
                    .str("hint", notice.getHint())
                    .toString());
        }
        // doc/specs/default-handlers-follow.md: the default handlers this change let through.
        StringJoiner following = new StringJoiner(",", "[", "]");
        for (FollowedHandlerData followed : result.getFollowing()) {
            following.add(new Obj()
                    .str("handlerRef", followed.getHandlerRef())
                    .str("previousLevel", followed.getPreviousLevel())
                    .str("level", followed.getLevel())
                    .raw("follows", stringArray(followed.getFollows()))
                    .bool("carriesOn", followed.isCarriesOn())
                    .str("ownTier", followed.getOwnTier())
                    .str("ownExpiresAt", followed.getOwnExpiresAt())
                    .toString());
        }
        return new Obj().raw("overrides", overrides.toString()).raw("warnings", warnings.toString())
                .raw("descendants", descendants.toString()).raw("following", following.toString())
                .str("followDenied", result.getFollowDenied()).raw("belowFloor", belowFloor.toString()).toString();
    }

    static String handlerOverride(HandlerLevelOverrideData data) {
        return handlerOverrideObj(data).toString();
    }

    static String handlerOverrides(List<HandlerLevelOverrideData> rows) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (HandlerLevelOverrideData row : rows) {
            array.add(handlerOverride(row));
        }
        return array.toString();
    }

    private static Obj handlerOverrideObj(HandlerLevelOverrideData data) {
        StringJoiner warnings = new StringJoiner(",", "[", "]");
        for (SquelchedLoggerData squelched : data.getWarnings()) {
            warnings.add(new Obj()
                    .str("loggerName", squelched.getLoggerName())
                    .str("level", squelched.getLevel())
                    .toString());
        }
        return new Obj()
                .str("handlerRef", data.getHandlerRef())
                .str("level", data.getLevel())
                .str("mode", data.getMode())
                .str("reason", data.getReason())
                .str("appliedAt", data.getAppliedAt())
                .str("source", data.getSource())
                .str("tier", data.getTier())
                .str("expiresAt", data.getExpiresAt())
                .raw("warnings", warnings.toString())
                .raw("follows", stringArray(data.getFollows()))
                .raw("thenFollows", stringArray(data.getThenFollows()));
    }

    /**
     * {@code logctl status --json}: active logger overrides plus active
     * handler overrides, each an array under its own key — a plain array of
     * loggers alone would have no room to also carry the handler overrides
     * doc/specs/handler-floor-control.md's "logctl status shows handler
     * overrides too" calls for.
     */
    static String status(List<LoggerInfoData> loggerOverrides, List<HandlerLevelOverrideData> handlerOverrides) {
        return statusObj(loggerOverrides, handlerOverrides).toString();
    }

    /** {@code status --json} plus doc/specs/vendor-defaults.md's {@code vendorDefaults} object ({@code null} when none configured). */
    static String status(List<LoggerInfoData> loggerOverrides, List<HandlerLevelOverrideData> handlerOverrides,
            EnvironmentReportData report) {
        return status(loggerOverrides, handlerOverrides, report, null);
    }

    /**
     * ... plus doc/specs/storm-detection-toggle.md's {@code stormDetection} object -- {@code enabled}
     * and {@code changedAt} -- or {@code null} from an agent that predates the switch.
     */
    static String status(List<LoggerInfoData> loggerOverrides, List<HandlerLevelOverrideData> handlerOverrides,
            EnvironmentReportData report, StormDetectionData stormDetection) {
        return status(loggerOverrides, handlerOverrides, List.of(), report, stormDetection);
    }

    /** ... plus doc/specs/rule-pipeline-foundation.md's {@code rules}, as {@code list rules --json} gives them (issue #170). */
    static String status(List<LoggerInfoData> loggerOverrides, List<HandlerLevelOverrideData> handlerOverrides,
            List<RuleData> rules, EnvironmentReportData report, StormDetectionData stormDetection) {
        String vendorDefaults = report.getVendorDefaultsPath() == null ? "null"
                : new Obj().str("path", report.getVendorDefaultsPath())
                        .str("status", report.getVendorDefaultsStatus()).toString();
        String storms = stormDetection == null ? "null"
                : new Obj().bool("enabled", stormDetection.isEnabled())
                        .str("changedAt", stormDetection.getChangedAt())
                        .str("tier", stormDetection.getTier())
                        .str("expiresAt", stormDetection.getExpiresAt()).toString();
        return statusObj(loggerOverrides, handlerOverrides).raw("rules", rulesArray(rules))
                .raw("vendorDefaults", vendorDefaults)
                .raw("stormDetection", storms)
                .str("instance", report.getInstance())
                .str("instanceSource", report.getInstanceSource())
                .str("instanceId", report.getInstanceId()).toString();
    }

    private static Obj statusObj(List<LoggerInfoData> loggerOverrides, List<HandlerLevelOverrideData> handlerOverrides) {
        return new Obj()
                .raw("loggers", loggers(loggerOverrides))
                .raw("handlerOverrides", handlerOverrides(handlerOverrides));
    }

    /** {@code logctl handler} against a framework whose handlers have no level of their own (Logback, {@code none}). */
    static String handlerNoOp(String handlerRef) {
        return new Obj()
                .str("handlerRef", handlerRef)
                .bool("changed", false)
                .toString();
    }

    static String handlerReset(String handlerRef, boolean reverted) {
        return new Obj()
                .str("handlerRef", handlerRef)
                .bool("reset", reverted)
                .toString();
    }

    /**
     * {@code logctl doctor --json} — doc/specs/doctor.md "The operation".
     * {@code checksRun} is the count of distinct {@code check} ids among
     * {@code findings}, same figure the text renderer's summary line uses
     * ({@link #checksRun}).
     */
    static String doctor(List<DoctorFindingData> findings) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (DoctorFindingData finding : findings) {
            array.add(new Obj()
                    .str("check", finding.getCheck())
                    .str("severity", finding.getSeverity())
                    .str("subject", finding.getSubject())
                    .str("summary", finding.getSummary())
                    .str("detail", finding.getDetail())
                    .str("suggestedFix", finding.getSuggestedFix())
                    .str("context", finding.getContext())
                    .toString());
        }
        return new Obj().raw("findings", array.toString()).raw("checksRun", String.valueOf(checksRun(findings)))
                .toString();
    }

    /**
     * The count of distinct {@code check} ids among {@code findings} — one
     * check can flag more than one subject (e.g. two misconfigured handlers),
     * so this is not the same as {@code findings.size()}. Shared by both the
     * {@code --json} {@code checksRun} field and the text renderer's "N
     * checks run" summary line.
     */
    static int checksRun(List<DoctorFindingData> findings) {
        Set<String> checks = new LinkedHashSet<>();
        for (DoctorFindingData finding : findings) {
            checks.add(finding.getCheck());
        }
        return checks.size();
    }

    /**
     * {@code logctl top --json} — doc/specs/top.md "The operation". Raw
     * counts only, same as the wire {@link LoggerByteCountData} shape — rate
     * and the stack-trace percentage are the text renderer's own derivation
     * (doc/specs/top.md "Data model"); a script wanting them computes from
     * {@code totalBytes}/{@code stackTraceBytes} and {@code
     * measurementStartedAt} the same way. {@code trackedCount} is the true
     * count of tracked loggers, independent of {@code --limit} -- it can
     * exceed {@code loggers}' own size once the limit has truncated it.
     */
    static String top(TopReportData report) {
        return top(report, null);
    }

    /**
     * As {@link #top(TopReportData)}, plus {@code persistentHandlers}: how many file-backed handlers the
     * application has, so a script can tell "no files to measure" (0) from "nothing written yet" (more
     * than 0). Omitted when null (the count could not be fetched). doc/specs/top-no-file-output.md TN3.
     */
    static String top(TopReportData report, Integer persistentHandlers) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (LoggerByteCountData logger : report.getLoggers()) {
            array.add(new Obj()
                    .str("loggerName", logger.getLoggerName())
                    .raw("totalBytes", String.valueOf(logger.getTotalBytes()))
                    .raw("stackTraceBytes", String.valueOf(logger.getStackTraceBytes()))
                    .str("context", logger.getContext())
                    .toString());
        }
        Obj top = new Obj()
                .raw("loggers", array.toString())
                .str("measurementStartedAt", report.getMeasurementStartedAt())
                .raw("trackedCount", String.valueOf(report.getTrackedCount()));
        if (persistentHandlers != null) {
            top.raw("persistentHandlers", String.valueOf(persistentHandlers));
        }
        return top.toString();
    }

    /**
     * {@code logctl storms --json} — doc/specs/storm-detection.md "The
     * operation": {@code trackedCount}/{@code ongoingCount} are the true
     * pre-{@code --limit} counts, same discipline as {@code top}'s.
     */
    static String storms(StormReportData report) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (StormData storm : report.getStorms()) {
            array.add(new Obj()
                    .str("loggerName", storm.getLoggerName())
                    .str("level", storm.getLevel())
                    .str("throwableClass", storm.getThrowableClass())
                    .str("normalizedMessage", storm.getNormalizedMessage())
                    .raw("topFrames", storm.getTopFrames() == null ? "null" : stringArray(storm.getTopFrames()))
                    .str("status", storm.getStatus())
                    .str("firstEventAt", storm.getFirstEventAt())
                    .str("lastEventAt", storm.getLastEventAt())
                    .str("endedAt", storm.getEndedAt())
                    .raw("eventCount", String.valueOf(storm.getEventCount()))
                    .str("firstOccurrence", storm.getFirstOccurrence())
                    .raw("sampleEventNumber", String.valueOf(storm.getSampleEventNumber()))
                    .str("context", storm.getContext())
                    .toString());
        }
        return new Obj()
                .raw("storms", array.toString())
                .raw("trackedCount", String.valueOf(report.getTrackedCount()))
                .raw("ongoingCount", String.valueOf(report.getOngoingCount()))
                .str("measurementStartedAt", report.getMeasurementStartedAt())
                .raw("notRetainedCount", String.valueOf(report.getNotRetainedCount()))
                .bool("detectionEnabled", report.isDetectionEnabled())
                .str("detectionChangedAt", report.getDetectionChangedAt())
                .toString();
    }

    /**
     * {@code logctl enable|disable storms --json} -- doc/specs/storm-detection-toggle.md "Turning it
     * on or off at runtime".
     */
    static String stormDetectionChange(StormDetectionData change) {
        return new Obj()
                .bool("enabled", change.isEnabled())
                .bool("previous", change.isPrevious())
                .str("changedAt", change.getChangedAt())
                .str("tier", change.getTier())
                .str("expiresAt", change.getExpiresAt())
                .toString();
    }

    /**
     * {@code logctl list handlers --json} — the addressable handler catalog
     * (doc/specs/handler-floor-control.md "The handler catalog", issue #15).
     * {@code level} / {@code autoFlush} / the override fields are {@code null}
     * where they don't apply (the {@code ALL_HANDLERS} row, a console
     * handler's {@code targetPath}, a handler with no override).
     */
    static String handlers(List<HandlerInfoData> rows) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (HandlerInfoData row : rows) {
            array.add(new Obj()
                    .str("ref", row.getRef())
                    .str("level", row.getLevel())
                    .bool("persistent", row.isPersistent())
                    .str("targetPath", row.getTargetPath())
                    .raw("autoFlush", row.getAutoFlush() == null ? "null" : String.valueOf(row.getAutoFlush()))
                    .bool("overrideActive", row.isOverrideActive())
                    .str("overrideLevel", row.getOverrideLevel())
                    .str("overrideMode", row.getOverrideMode())
                    .str("overrideTier", row.getOverrideTier())
                    .str("overrideExpiresAt", row.getOverrideExpiresAt())
                    .str("membersSummary", row.getMembersSummary())
                    .str("context", row.getContext())
                    .str("vendorDefault", row.getVendorDefault())
                    .bool("resetToNative", row.isResetToNative())
                    .str("recipe", row.getOverrideRecipe())
                    .raw("follows", stringArray(row.getOverrideFollows()))
                    .raw("thenFollows", stringArray(row.getOverrideThenFollows()))
                    .toString());
        }
        return new Obj().raw("handlers", array.toString()).toString();
    }

    /**
     * {@code reset <logger>} fell through with no post-reset {@link LoggerInfoData}
     * to emit — the logger is not "Live" and holds no override, so {@code
     * listLoggers} returns nothing for it. Report what is actually known instead
     * of a bare {@code null}: the name, that no override is active, and whether
     * this call cleared one.
     */
    static String reset(String loggerName, boolean wasOverridden) {
        return resetObj(loggerName, wasOverridden).toString();
    }

    private static Obj resetObj(String loggerName, boolean wasOverridden) {
        return new Obj()
                .str("name", loggerName)
                .bool("overrideActive", false)
                .bool("wasOverridden", wasOverridden);
    }

    /**
     * {@code reset logger <exact-name> --json}, doc/specs/
     * rule-pipeline-foundation.md "Command surface": the same base shape
     * {@link #logger}/{@link #reset} already emit, with the rule-removal
     * side effect folded in rather than silently dropped (a code-review
     * finding against an earlier version of this call site, which computed
     * the outcome and then never wrote it to the JSON response).
     */
    static String resetLoggerWithRules(LoggerInfoData after, String target, boolean wasOverridden,
            List<String> removedRuleIds, List<String> skippedStickyRuleIds, List<String> vendorResetRuleIds) {
        return resetLoggerWithRules(after, target, wasOverridden, removedRuleIds, skippedStickyRuleIds,
                vendorResetRuleIds, List.of(), List.of());
    }

    /**
     * With the loggers a {@code --force} on {@code target} tied to it: reset with it, or left for being
     * sticky (doc/specs/set-logger-force.md).
     */
    static String resetLoggerWithRules(LoggerInfoData after, String target, boolean wasOverridden,
            List<String> removedRuleIds, List<String> skippedStickyRuleIds, List<String> vendorResetRuleIds,
            List<String> forcedReverted, List<String> forcedSkippedSticky) {
        Obj obj = after != null ? loggerObj(after) : resetObj(target, wasOverridden);
        return obj
                .raw("removedRuleIds", stringArray(removedRuleIds))
                .raw("skippedStickyRuleIds", stringArray(skippedStickyRuleIds))
                .raw("vendorResetRuleIds", stringArray(vendorResetRuleIds))
                .raw("forcedRevertedLoggerNames", stringArray(forcedReverted))
                .raw("forcedSkippedStickyLoggerNames", stringArray(forcedSkippedSticky))
                .toString();
    }

    /**
     * {@code reset logger <pattern> --json} (doc/specs/
     * reset-command-surface.md): the loggers this call actually reverted --
     * every currently-matched logger that carried an active, non-skipped
     * override -- plus any it left alone for being {@code STICKY}. Both
     * empty when the pattern currently matches nothing overridden.
     */
    static String resetPattern(String pattern, List<String> reverted, List<String> skippedSticky) {
        return new Obj()
                .str("pattern", pattern)
                .raw("revertedLoggerNames", stringArray(reverted))
                .raw("skippedStickyLoggerNames", stringArray(skippedSticky))
                .toString();
    }

    /** {@code reset loggers --json} (doc/specs/reset-command-surface.md). */
    static String resetAllLoggers(List<String> reverted, List<String> skippedSticky) {
        return new Obj()
                .raw("revertedLoggerNames", stringArray(reverted))
                .raw("skippedStickyLoggerNames", stringArray(skippedSticky))
                .toString();
    }

    /** {@code reset handlers --json} (doc/specs/reset-command-surface.md). */
    static String resetAllHandlers(List<String> reverted, List<String> skippedSticky) {
        return new Obj()
                .raw("revertedHandlerRefs", stringArray(reverted))
                .raw("skippedStickyHandlerRefs", stringArray(skippedSticky))
                .toString();
    }

    /**
     * {@code set default-handler --json} / {@code reset default-handler --json}
     * (doc/specs/handler-floor-control.md
     * "Default handler group", issue #28) -- an empty array either means
     * "cleared, now rule-derived" (empty {@code names} was passed) or "set to
     * nothing," which {@code Commands.setDefaultHandlerMembers} never actually
     * allows through; the caller distinguishes those two by what it passed in,
     * not by this response.
     */
    static String defaultHandlerMembers(List<String> members) {
        return new Obj()
                .raw("defaultHandlerMembers", stringArray(members))
                .toString();
    }

    /**
     * {@code reset default-handler --to-native --json}: the same {@code defaultHandlerMembers}
     * (the explicit membership -- always empty after a reset) as a plain reset, plus the members
     * now in effect and whether the vendor defaults' list is being ignored until restart
     * (doc/specs/reset-to-native.md).
     */
    static String resetDefaultHandler(List<String> membersInEffect, boolean toNative) {
        return new Obj()
                .raw("defaultHandlerMembers", stringArray(List.of()))
                .raw("membersInEffect", stringArray(membersInEffect))
                .bool("toNative", toNative)
                .toString();
    }

    /** {@code logctl list rules --json} (doc/specs/rule-pipeline-foundation.md "Command surface"). */
    /** {@code logctl list recipes --json} -- doc/specs/recipes.md. */
    static String recipes(RecipeListData list) {
        StringJoiner recipes = new StringJoiner(",", "[", "]");
        for (RecipeData row : list.getRecipes()) {
            recipes.add(recipeObj(row).toString());
        }
        StringJoiner broken = new StringJoiner(",", "[", "]");
        for (RecipeFileProblemData file : list.getBrokenFiles()) {
            broken.add(new Obj()
                    .str("sourceKind", file.getSourceKind())
                    .str("sourceLabel", file.getSourceLabel())
                    .str("sourceLocation", file.getSourceLocation())
                    .raw("errors", strings(file.getErrors()))
                    .toString());
        }
        return new Obj().raw("recipes", recipes.toString()).raw("brokenFiles", broken.toString()).toString();
    }

    /** {@code logctl show recipe --json} -- doc/specs/recipes.md. */
    static String recipe(RecipeDetailData detail) {
        return recipeObj(detail.getRecipe())
                .str("description", detail.getDescription())
                .raw("changes", changes(detail.getChanges()))
                .str("fingerprint", detail.getFingerprint())
                .toString();
    }

    /** {@code logctl apply recipe --json} -- doc/specs/recipes.md B10. */
    static String recipeApply(RecipeApplyResultData result) {
        return recipeObj(result.getRecipe())
                .str("tier", result.getTier())
                .str("expiresAt", result.getExpiresAt())
                .raw("applied", changes(result.getApplied()))
                .raw("skipped", changes(result.getSkipped()))
                .raw("ruleIds", strings(result.getRuleIds()))
                .toString();
    }

    /** {@code logctl reset recipe --json} -- doc/specs/recipes.md B11. */
    static String recipeReset(RecipeResetResultData result) {
        return new Obj()
                .str("id", result.getRecipeId())
                .raw("loggers", strings(result.getLoggers()))
                .raw("handlers", strings(result.getHandlers()))
                .raw("rules", strings(result.getRules()))
                .raw("keptSticky", strings(result.getKeptSticky()))
                .toString();
    }

    private static String changes(List<RecipeChangeData> changes) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (RecipeChangeData change : changes) {
            array.add(new Obj()
                    .str("kind", change.getKind())
                    .str("target", change.getTarget())
                    .str("currentLevel", change.getCurrentLevel())
                    .str("newLevel", change.getNewLevel())
                    .str("detail", change.getDetail())
                    .str("note", change.getNote())
                    .toString());
        }
        return array.toString();
    }

    private static Obj recipeObj(RecipeData row) {
        return new Obj()
                .str("id", row.getId())
                .str("summary", row.getSummary())
                .str("sourceKind", row.getSourceKind())
                .str("sourceLabel", row.getSourceLabel())
                .str("sourceLocation", row.getSourceLocation())
                .raw("otherSourceLabels", strings(row.getOtherSourceLabels()))
                .bool("ambiguous", row.isAmbiguous())
                .bool("shadowed", row.isShadowed())
                .bool("offered", row.isOffered())
                .raw("appliedCount", String.valueOf(row.getAppliedCount()))
                .raw("entryCount", String.valueOf(row.getEntryCount()))
                .str("appliedTier", row.getAppliedTier())
                .str("appliedExpiresAt", row.getAppliedExpiresAt());
    }

    private static String strings(List<String> values) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (String value : values) {
            array.add(quote(value));
        }
        return array.toString();
    }

    static String rules(List<RuleData> rows) {
        return new Obj().raw("rules", rulesArray(rows)).toString();
    }

    private static String rulesArray(List<RuleData> rows) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (RuleData row : rows) {
            array.add(rule(row));
        }
        return array.toString();
    }

    static String rule(RuleData row) {
        return ruleObj(row).toString();
    }

    private static Obj ruleObj(RuleData row) {
        return new Obj()
                .str("id", row.getId())
                .str("loggerName", row.getLoggerName())
                .str("action", row.getAction())
                .str("levelAtMost", row.getLevelAtMost())
                .str("messageContains", row.getMessageContains())
                .bool("messageIgnoreCase", row.isMessageIgnoreCase())
                .str("throwableType", row.getThrowableType())
                .str("throwableMessageContains", row.getThrowableMessageContains())
                .bool("anyCause", row.isAnyCause())
                .str("reason", row.getReason())
                .str("tier", row.getTier())
                .str("expiresAt", row.getExpiresAt())
                .str("createdAt", row.getCreatedAt())
                .str("context", row.getContext())
                .raw("hitCount", String.valueOf(row.getHitCount()))
                .raw("frames", row.getFrames() == null ? "null" : String.valueOf(row.getFrames()))
                .raw("collapseCauses", row.getCollapseCauses() == null ? "null" : String.valueOf(row.getCollapseCauses()))
                .str("origin", row.getOrigin())
                .bool("toNative", row.isToNative())
                .bool("altered", row.isAltered())
                .str("recipe", row.getRecipe())
                .raw("sampleFullEnabled", row.getSampleFullEnabled() == null ? "null"
                        : String.valueOf(row.getSampleFullEnabled()))
                .raw("sampleFullEveryMillis", row.getSampleFullEveryMillis() == null ? "null"
                        : String.valueOf(row.getSampleFullEveryMillis()))
                .str("expression", RuleExpression.of(row))
                .raw("notAppliedIn", notAppliedIn(row));
    }

    /** doc/specs/rules-need-support.md R4: the contexts a rule is in but can't act in; {@code []} from an older agent. */
    private static String notAppliedIn(RuleData row) {
        StringJoiner contexts = new StringJoiner(",", "[", "]");
        for (NotAppliedData context : row.getNotAppliedIn()) {
            contexts.add(new Obj()
                    .str("context", context.getContext())
                    .str("framework", context.getFramework())
                    .str("reason", context.getReason())
                    .toString());
        }
        return contexts.toString();
    }

    /**
     * {@code alter rule <id> --json} (doc/specs/alter-rule.md "Command surface"): the rule as
     * {@code list rules --json} shows it, plus what it was.
     */
    static String alterRule(RuleAlterationData result) {
        return ruleObj(result.getRule())
                .str("previousExpression", result.getPreviousExpression())
                .str("previousTier", result.getPreviousTier())
                .str("previousExpiresAt", result.getPreviousExpiresAt())
                .bool("changed", result.isChanged())
                .toString();
    }

    /**
     * {@code reset rule <id> --json} with a vendor rule's outcome (doc/specs/alter-rule.md "Reset"):
     * {@code removed} for an operator rule; {@code vendorReset} for a vendor rule put back to its
     * definition or switched on or off, with {@code toNative} saying which.
     */
    static String resetRule(String id, RuleData result) {
        boolean vendor = result != null && result.getOrigin() != null;
        return new Obj()
                .str("id", id)
                .bool("removed", result != null && !vendor)
                .bool("vendorReset", vendor)
                .bool("toNative", vendor && result.isToNative())
                .toString();
    }

    /** {@code reset rules --json} / {@code reset logger <target> --json}'s rule side effect. */
    static String resetAllRules(List<String> removed, List<String> skippedSticky, List<String> vendorReset) {
        return new Obj()
                .raw("removedIds", stringArray(removed))
                .raw("skippedStickyIds", stringArray(skippedSticky))
                .raw("vendorResetIds", stringArray(vendorReset))
                .toString();
    }

    private static String stringArray(List<String> values) {
        StringJoiner array = new StringJoiner(",", "[", "]");
        for (String value : values) {
            array.add(quote(value));
        }
        return array.toString();
    }

    /**
     * {@code logctl env --json} — doc/specs/environment-report.md "The
     * operation". A flat object; {@code cliVersion} is added here rather
     * than carried on {@code EnvironmentReportData} itself, same "logctl
     * already knows its own version locally" split the text renderer uses.
     * A fact this JVM can't resolve is {@code null}, matching the text
     * renderer's own "leave the line out" for backend/container.
     */
    static String env(EnvironmentReportData report, String cliVersion) {
        return new Obj()
                .str("agentVersion", report.getAgentVersion())
                .str("cliVersion", cliVersion)
                .str("javaVersion", report.getJavaVersion())
                .str("javaVendor", report.getJavaVendor())
                .str("osName", report.getOsName())
                .str("osVersion", report.getOsVersion())
                .str("osArch", report.getOsArch())
                .str("backendName", report.getBackendName())
                .str("backendVersion", report.getBackendVersion())
                .str("containerName", report.getContainerName())
                .str("containerVersion", report.getContainerVersion())
                .str("diagnosticsLevel", report.getDiagnosticsLevel())
                .str("stateFilePath", report.getStateFilePath())
                .str("vendorDefaultsPath", report.getVendorDefaultsPath())
                .str("vendorDefaultsStatus", report.getVendorDefaultsStatus())
                .str("delivery", Commands.delivery(report))
                .str("instance", report.getInstance())
                .str("instanceSource", report.getInstanceSource())
                .str("instanceId", report.getInstanceId())
                .toString();
    }

    /**
     * The merged result of a command run with {@code --target} (doc/specs/exec-fan-out.md "What the operator sees").
     * Each instance's {@code result} is its own {@code --json} reply, embedded unchanged, or {@code null}.
     */
    static String fanOut(String target, List<FanOut.Outcome> outcomes, List<FanOutPlatform.Skipped> skipped,
            int succeeded, int failed) {
        StringJoiner instances = new StringJoiner(",", "[", "]");
        for (FanOut.Outcome outcome : outcomes) {
            instances.add(new Obj()
                    .str("instance", outcome.instance())
                    .raw("exitCode", outcome.exitCode() == null ? "null" : String.valueOf(outcome.exitCode()))
                    .raw("result", outcome.result() == null ? "null" : outcome.result().strip())
                    .str("error", outcome.error())
                    .toString());
        }
        StringJoiner skippedArray = new StringJoiner(",", "[", "]");
        for (FanOutPlatform.Skipped row : skipped) {
            skippedArray.add(new Obj().str("instance", row.instance()).str("reason", row.reason()).toString());
        }
        return new Obj()
                .str("target", target)
                .raw("instances", instances.toString())
                .raw("skipped", skippedArray.toString())
                .raw("succeeded", String.valueOf(succeeded))
                .raw("failed", String.valueOf(failed))
                .toString();
    }

    /**
     * {@code logctl --fleet <name> <read> --json} (doc/specs/hub.md slice 4): {@link #fanOut}'s document with
     * {@code fleet} in place of {@code target}, and each node's id beside its name.
     */
    static String fleetRead(String fleet, List<FleetReads.NodeOutcome> outcomes, int succeeded, int failed) {
        StringJoiner instances = new StringJoiner(",", "[", "]");
        for (FleetReads.NodeOutcome node : outcomes) {
            FanOut.Outcome outcome = node.outcome();
            instances.add(new Obj()
                    .str("instance", node.name())
                    .str("node", node.id())
                    .raw("exitCode", outcome.exitCode() == null ? "null" : String.valueOf(outcome.exitCode()))
                    .raw("result", outcome.result() == null ? "null" : outcome.result().strip())
                    .str("error", outcome.error())
                    .toString());
        }
        return new Obj()
                .str("fleet", fleet)
                .raw("instances", instances.toString())
                .raw("skipped", "[]")
                .raw("succeeded", String.valueOf(succeeded))
                .raw("failed", String.valueOf(failed))
                .toString();
    }

    private static final class Obj {
        private final StringJoiner body = new StringJoiner(",", "{", "}");

        Obj str(String key, String value) {
            body.add(quote(key) + ":" + (value == null ? "null" : quote(value)));
            return this;
        }

        Obj bool(String key, boolean value) {
            body.add(quote(key) + ":" + value);
            return this;
        }

        /** Embeds an already-serialized JSON value verbatim -- e.g. an array built from other {@link Obj}s. */
        Obj raw(String key, String rawJsonValue) {
            body.add(quote(key) + ":" + rawJsonValue);
            return this;
        }

        @Override
        public String toString() {
            return body.toString();
        }
    }

    /** {@code attach}'s result: {@code state} is {@code active}, {@code loaded} (not up yet) or {@code already-running}. */
    static String attach(long pid, String state, String version, String backend, String delivery, String agentJar,
            String agentJarSource) {
        return new Obj()
                .raw("pid", Long.toString(pid))
                .str("state", state)
                .str("version", version)
                .str("backend", backend)
                .str("delivery", delivery)
                .str("agentJar", agentJar)
                .str("agentJarSource", agentJarSource)
                .toString();
    }

    private static String quote(String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 2).append('"');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }
}
