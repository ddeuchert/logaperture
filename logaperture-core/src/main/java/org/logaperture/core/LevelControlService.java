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
package org.logaperture.core;

import org.logaperture.api.DescendantLevel;
import org.logaperture.api.HandlerFloor;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.Level;
import org.logaperture.api.LevelFloor;
import org.logaperture.api.LevelOverride;
import org.logaperture.api.LoggerInfo;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.RecipeTag;
import org.logaperture.api.ResetOutcome;
import org.logaperture.api.SetLevelOptions;
import org.logaperture.api.SetLevelResult;
import org.logaperture.bridge.Diagnostics;
import org.logaperture.core.spi.LevelFloorInfo;
import org.logaperture.core.spi.LoggingAdapter;
import org.logaperture.core.spi.StateStore;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * The level-control engine — framework- and agent-agnostic, per
 * doc/specs/level-control.md and doc/specs/persistence.md. Every mutating
 * method follows the same ordering rule: <b>capability check &rarr; adapter
 * mutation &rarr; registry commit &rarr; state-store write &rarr; audit
 * record</b>, so a failure at any step leaves no partial registry/audit/
 * state-store state for the logger in question.
 */
public final class LevelControlService implements LevelControlOperations {

    private final LoggingAdapter adapter;
    private final BaselineRegistry baselines;
    private final OverrideRegistry overrides;
    private final CapabilityPolicy policy;
    private final AuditLog auditLog;
    private final StateStore stateStore;
    private final String principal;
    private final String fixedSource;

    /** The audit source of a change made by applying a recipe (doc/specs/recipes.md #13). */
    static final String RECIPE_AUDIT_SOURCE = "recipe";
    private final LoggerOverrideChangeListener changeListener;
    private final HandlerFollowing handlerFollowing;

    /** Convenience overload for every context that doesn't need to react to logger-override changes (doc/specs/handler-floor-control.md "AUTO handler level"). */
    public LevelControlService(
            LoggingAdapter adapter,
            BaselineRegistry baselines,
            OverrideRegistry overrides,
            CapabilityPolicy policy,
            AuditLog auditLog,
            StateStore stateStore,
            String principal,
            String source) {
        this(adapter, baselines, overrides, policy, auditLog, stateStore, principal, source,
                LoggerOverrideChangeListener.NONE);
    }

    public LevelControlService(
            LoggingAdapter adapter,
            BaselineRegistry baselines,
            OverrideRegistry overrides,
            CapabilityPolicy policy,
            AuditLog auditLog,
            StateStore stateStore,
            String principal,
            String source,
            LoggerOverrideChangeListener changeListener) {
        this(adapter, baselines, overrides, policy, auditLog, stateStore, principal, source, changeListener,
                HandlerFollowing.NONE);
    }

    /**
     * @param handlerFollowing what lets the default handlers follow an operator's {@code set logger}
     *                         (doc/specs/default-handlers-follow.md) -- wired by the container, like
     *                         {@code changeListener}
     */
    public LevelControlService(
            LoggingAdapter adapter,
            BaselineRegistry baselines,
            OverrideRegistry overrides,
            CapabilityPolicy policy,
            AuditLog auditLog,
            StateStore stateStore,
            String principal,
            String source,
            LoggerOverrideChangeListener changeListener,
            HandlerFollowing handlerFollowing) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.baselines = Objects.requireNonNull(baselines, "baselines");
        this.overrides = Objects.requireNonNull(overrides, "overrides");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
        this.principal = Objects.requireNonNull(principal, "principal");
        this.fixedSource = Objects.requireNonNull(source, "source");
        this.changeListener = Objects.requireNonNull(changeListener, "changeListener");
        this.handlerFollowing = Objects.requireNonNull(handlerFollowing, "handlerFollowing");
    }

    @Override
    public List<LoggerInfo> listLoggers(String filter) {
        requireCapability(Capability.VIEW);

        // Validated and compiled once, up front -- so an invalid filter is
        // rejected even when there happen to be zero candidate names below,
        // and a valid one isn't re-parsed/re-compiled per name in the loop.
        Predicate<String> matchesFilter = NameFilter.compile(filter);

        TreeSet<String> names = new TreeSet<>(adapter.knownLoggerNames());
        names.addAll(overrides.all().keySet());
        names.addAll(baselines.vendorLoggerNames());

        List<LoggerInfo> result = new ArrayList<>();
        for (String name : names) {
            if (!matchesFilter.test(name)) {
                continue;
            }
            Optional<Level> configured = baselines.captureIfAbsent(name, adapter);
            // doc/specs/quarkus-support.md "Min-level honesty": never claim a level the backend won't emit.
            Level effective = adapter.levelFloor(name).map(LevelFloorInfo::lowest)
                    .orElseGet(() -> adapter.effectiveLevel(name));
            Optional<LevelOverride> override = overrides.get(name);
            result.add(new LoggerInfo(
                    name,
                    configured.orElse(null),
                    effective,
                    override.isPresent(),
                    override.map(LevelOverride::source).orElse(null),
                    override.map(LevelOverride::reason).orElse(null),
                    override.map(LevelOverride::tier).orElse(null),
                    override.map(LevelOverride::expiresAt).orElse(null),
                    null,
                    baselines.vendorLevel(name).orElse(null),
                    baselines.isResetToNative(name),
                    override.map(LevelOverride::recipe).orElse(null),
                    override.map(LevelOverride::forcedBy).orElse(null)));
        }
        return List.copyOf(result);
    }

    @Override
    public SetLevelResult setLogger(String target, Level level, SetLevelOptions options) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(level, "level");
        SetLevelOptions opts = options == null ? SetLevelOptions.defaults() : options;

        rejectIfTrailingWildcard(target, level);
        if (NameFilter.isPattern(target)) {
            return setLevelForPattern(target, level, opts);
        }
        return setLevelForExactName(target, level, opts);
    }

    /**
     * {@link AggregateLevelControl}'s broadcast entry point once it has
     * already resolved {@code target} and capability-checked the result via
     * {@link #checkSetLevelPermittedAndResolve} for its own "all pass or all
     * fail" pre-flight across every context -- applies {@code
     * resolvedMatches} directly for a pattern target instead of re-resolving
     * it (a code-review finding). {@code resolvedMatches} is meaningless for
     * an exact-name target (it always mutates just {@code target} itself,
     * same as the two-arg overload) and is ignored in that case.
     */
    SetLevelResult setLogger(String target, Level level, SetLevelOptions options, List<String> resolvedMatches) {
        Objects.requireNonNull(target, "target");
        Objects.requireNonNull(level, "level");
        SetLevelOptions opts = options == null ? SetLevelOptions.defaults() : options;

        rejectIfTrailingWildcard(target, level);
        if (NameFilter.isPattern(target)) {
            return applyToMatches(resolvedMatches, level, opts);
        }
        return setLevelForExactName(target, level, opts);
    }

    private SetLevelResult setLevelForExactName(String loggerName, Level level, SetLevelOptions opts) {
        List<DescendantLevel> descendants = descendantsNotFollowing(loggerName, level, knownNames(), Set.of());
        List<String> toForce = opts.force() ? forceTargets(descendants) : List.of();
        List<String> checked = new ArrayList<>(List.of(loggerName));
        checked.addAll(toForce);
        checkSetLevelPermitted(checked, level, opts); // the target and every forced descendant, all or nothing (F7)

        Map<String, Level> previousEffective = new LinkedHashMap<>();
        for (String name : checked) {
            baselines.captureIfAbsent(name, adapter);
            previousEffective.put(name, adapter.effectiveLevel(name));
        }

        LevelOverride parent = applyAndRecordMutation(loggerName, level, opts);
        List<LevelOverride> created = new ArrayList<>(List.of(parent));
        created.addAll(applyForced(loggerName, toForce, level, opts, parent.appliedAt()));

        // AUTO handler recompute (doc/specs/handler-floor-control.md "AUTO
        // handler level", "Recompute trigger") -- must run before the
        // blocking-handler floor check below, so an AUTO handler that just
        // tracked down to this new level doesn't show up in that answer.
        changeListener.onChange();
        // The default handlers follow (doc/specs/default-handlers-follow.md), after the recompute
        // above and before the floor check below, so a handler that now follows isn't warned about.
        HandlerFollowing.Outcome following = handlerFollowing.follow(created, opts.followHandlers());

        return new SetLevelResult(created, blockingFloors(previousEffective, level),
                reportedDescendants(descendants, level, opts), following.following(), following.denied(),
                belowFloor(created));
    }

    /**
     * The overrides just made that the backend will not emit: it enforces a floor less verbose than
     * the level now set on the logger (doc/specs/quarkus-support.md, "Min-level honesty"). Asked of
     * the adapter after the level was applied, so the answer is the backend's own.
     */
    private List<LevelFloor> belowFloor(Collection<LevelOverride> made) {
        List<LevelFloor> notices = new ArrayList<>();
        for (LevelOverride override : made) {
            if (override.level() == null) {
                continue;
            }
            Optional<LevelFloorInfo> floor = adapter.levelFloor(override.loggerName());
            if (floor.isPresent() && override.level().isMoreVerboseThan(floor.get().lowest())) {
                notices.add(new LevelFloor(override.loggerName(), override.level(), floor.get().lowest(),
                        floor.get().hint()));
            }
        }
        return notices;
    }

    /** The union of handlers that still swallow {@code level} on any raised logger's path, stricter reading per ref. */
    private List<HandlerFloor> blockingFloors(Map<String, Level> previousEffectiveByTarget, Level level) {
        Map<HandlerRef, HandlerFloor> blockingByRef = new LinkedHashMap<>();
        for (Map.Entry<String, Level> entry : previousEffectiveByTarget.entrySet()) {
            if (level.isMoreVerboseThan(entry.getValue())) {
                for (HandlerFloor floor : adapter.handlerFloorsBelow(entry.getKey(), level)) {
                    blockingByRef.merge(floor.handlerRef(), floor, LevelControlService::stricterFloor);
                }
            }
        }
        return List.copyOf(blockingByRef.values());
    }

    // --- set logger --force (doc/specs/set-logger-force.md) ------------------------------------

    /** Whether {@code name} is a descendant of {@code ancestor} -- {@link DescendantLevel#isUnder}. */
    static boolean isDescendant(String ancestor, String name) {
        return DescendantLevel.isUnder(ancestor, name);
    }

    /** Every logger name this context knows of -- built once per call and range-queried per target. */
    private TreeSet<String> knownNames() {
        TreeSet<String> names = new TreeSet<>(adapter.knownLoggerNames());
        names.addAll(overrides.all().keySet());
        names.addAll(baselines.vendorLoggerNames());
        return names;
    }

    /** The names under {@code target} in {@code names}: a range, since '/' sorts right after '.'. */
    private static Collection<String> under(String target, NavigableSet<String> names) {
        if (DescendantLevel.ROOT.equals(target)) {
            TreeSet<String> all = new TreeSet<>(names);
            all.remove(DescendantLevel.ROOT);
            return all;
        }
        return names.subSet(target + ".", true, target + "/", false);
    }

    /**
     * The currently-known loggers under {@code target} that don't follow {@code level}
     * ("Which loggers get forced", F2-F4): each with its own level that differs ({@code
     * OWN_LEVEL}); each tied by an earlier {@code --force} on {@code target} or on one of its
     * ancestors, which this force takes over ({@code FORCED_EARLIER}); each with any other override
     * ({@code OPERATOR_OVERRIDE}). A descendant with no level of its own already follows and isn't
     * listed, nor is one in {@code setByThisCall} -- a pattern match this same call just set.
     */
    private List<DescendantLevel> descendantsNotFollowing(String target, Level level, NavigableSet<String> names,
            Set<String> setByThisCall) {
        List<DescendantLevel> result = new ArrayList<>();
        for (String name : under(target, names)) {
            if (setByThisCall.contains(name)) {
                continue;
            }
            Optional<LevelOverride> override = overrides.get(name);
            if (override.isPresent()) {
                String forcedBy = override.get().forcedBy();
                boolean tiedHere = forcedBy != null
                        && (forcedBy.equals(target) || DescendantLevel.isUnder(forcedBy, target));
                result.add(new DescendantLevel(name, override.get().level(), tiedHere
                        ? DescendantLevel.Kind.FORCED_EARLIER
                        : DescendantLevel.Kind.OPERATOR_OVERRIDE));
                continue;
            }
            Optional<Level> own = adapter.configuredLevel(name);
            if (own.isPresent() && own.get() != level) {
                result.add(new DescendantLevel(name, own.get(), DescendantLevel.Kind.OWN_LEVEL));
            }
        }
        return result;
    }

    /** What {@code --force} sets: every own-level descendant, and every one an earlier force tied (F5). */
    private static List<String> forceTargets(List<DescendantLevel> descendants) {
        List<String> names = new ArrayList<>();
        for (DescendantLevel descendant : descendants) {
            if (descendant.kind() != DescendantLevel.Kind.OPERATOR_OVERRIDE) {
                names.add(descendant.loggerName());
            }
        }
        return names;
    }

    /**
     * What the result reports: with {@code --force}, the descendants left alone because the
     * operator set them (F3); without, the ones that won't follow -- an own level, or an earlier
     * force whose level or lifetime this set doesn't match (F5, F6). A {@code for} set always
     * counts: its new deadline is never the tied ones' deadline.
     */
    private List<DescendantLevel> reportedDescendants(List<DescendantLevel> descendants, Level level,
            SetLevelOptions opts) {
        List<DescendantLevel> reported = new ArrayList<>();
        for (DescendantLevel descendant : descendants) {
            boolean report = switch (descendant.kind()) {
                case OPERATOR_OVERRIDE -> opts.force();
                case OWN_LEVEL -> !opts.force();
                case FORCED_EARLIER -> !opts.force() && (descendant.level() != level
                        || opts.tier() == PersistenceTier.FOR
                        || overrides.get(descendant.loggerName()).map(o -> o.tier() != opts.tier()).orElse(false));
            };
            if (report) {
                reported.add(descendant);
            }
        }
        return reported;
    }

    /**
     * Sets each of {@code names} to {@code level} with the parent's tier, expiry and reason --
     * built from the parent's own {@code appliedAt}, so a {@code for} force expires as one --
     * tagged {@code forcedBy: parent} so the parent's reset can find it again (F8).
     */
    private List<LevelOverride> applyForced(String parent, List<String> names, Level level, SetLevelOptions opts,
            Instant parentAppliedAt) {
        List<LevelOverride> created = new ArrayList<>();
        for (String name : names) {
            created.add(applyAndRecordMutation(name, level, opts, parentAppliedAt, parent));
        }
        return created;
    }

    /** Every {@code --force} parent with the loggers its still-tagged overrides cover, in name order. */
    private Map<String, TreeSet<String>> forcedByParent() {
        Map<String, TreeSet<String>> byParent = new java.util.HashMap<>();
        for (LevelOverride override : overrides.all().values()) { // the registry's own order isn't stable
            if (override.forcedBy() != null) {
                byParent.computeIfAbsent(override.forcedBy(), parent -> new TreeSet<>()).add(override.loggerName());
            }
        }
        return byParent;
    }

    /** The loggers whose active override an earlier {@code --force} on {@code parent} made, in name order. */
    private List<String> forcedBy(String parent) {
        return List.copyOf(forcedByParent().getOrDefault(parent, new TreeSet<>()));
    }

    /**
     * The pattern-selection apply path (doc/specs/
     * pattern-selection-semantics.md "Operations") -- a one-time selection,
     * resolved and applied in the same call, nothing left standing
     * afterward. Only reachable for a target with a leading star and no
     * trailing star: {@link #setLogger} rejects a trailing-star target
     * before this is ever called.
     */
    private SetLevelResult setLevelForPattern(String pattern, Level level, SetLevelOptions opts) {
        List<String> matches = resolveConfirmedMatches(pattern, opts);

        // No precedence filtering (doc/specs/pattern-selection-semantics.md
        // "Precedence, retired"): every match is a candidate, full stop --
        // a pattern-based set overwrites whatever a match already carries,
        // exactly as re-running an exact-name set against it would.
        checkSetLevelPermitted(withForceTargets(matches, level, opts), level, opts); // F7 covers forced ones too
        return applyToMatches(matches, level, opts);
    }

    /**
     * The part of the pattern apply path that comes after matches are
     * resolved and capability-checked -- pulled out so {@link
     * AggregateLevelControl}'s broadcast, which already resolved and
     * capability-checked this same match list once via {@link
     * #checkSetLevelPermittedAndResolve}, can apply it directly instead of
     * paying for a second, independent resolution of the same pattern (a
     * code-review finding: the match set used to be resolved twice per
     * context for one logical broadcast -- once in the pre-flight check,
     * once again in this call).
     */
    private SetLevelResult applyToMatches(List<String> matches, Level level, SetLevelOptions opts) {
        Map<String, Level> previousEffectiveByTarget = new LinkedHashMap<>();
        for (String name : matches) {
            baselines.captureIfAbsent(name, adapter);
            previousEffectiveByTarget.put(name, adapter.effectiveLevel(name));
        }

        Map<String, LevelOverride> created = new LinkedHashMap<>();
        for (String name : matches) {
            created.put(name, applyAndRecordMutation(name, level, opts));
        }

        // --force under each match (doc/specs/set-logger-force.md), after every match is set. A match
        // under another match is one of this call's own targets, neither forced nor reported; a
        // descendant under two matches ends up tied to the nearer one, the later in name order.
        Set<String> matchSet = Set.copyOf(matches);
        TreeSet<String> names = knownNames();
        Map<String, DescendantLevel> reported = new LinkedHashMap<>();
        for (String name : matches) {
            List<DescendantLevel> descendants = descendantsNotFollowing(name, level, names, matchSet);
            if (opts.force()) {
                List<String> toForce = forceTargets(descendants);
                for (String forced : toForce) {
                    baselines.captureIfAbsent(forced, adapter);
                    previousEffectiveByTarget.putIfAbsent(forced, adapter.effectiveLevel(forced));
                }
                for (LevelOverride forced : applyForced(name, toForce, level, opts, created.get(name).appliedAt())) {
                    created.remove(forced.loggerName());
                    created.put(forced.loggerName(), forced);
                }
            }
            for (DescendantLevel descendant : reportedDescendants(descendants, level, opts)) {
                reported.putIfAbsent(descendant.loggerName(), descendant);
            }
        }

        HandlerFollowing.Outcome following = HandlerFollowing.Outcome.NONE;
        if (!created.isEmpty()) {
            changeListener.onChange();
            following = handlerFollowing.follow(List.copyOf(created.values()), opts.followHandlers());
        }
        return new SetLevelResult(List.copyOf(created.values()), blockingFloors(previousEffectiveByTarget, level),
                List.copyOf(reported.values()), following.following(), following.denied(),
                belowFloor(created.values()));
    }

    /**
     * Validates and resolves {@code pattern}'s current matches, then throws
     * {@link ConfirmationRequiredException} if {@code opts.confirmed()} is
     * {@code false} -- shared by the real apply path and {@link
     * #checkSetLevelPermitted(String, Level, SetLevelOptions)}'s pre-flight,
     * so both refuse an unconfirmed pattern the same way (doc/specs/
     * pattern-selection-semantics.md, Decision #1).
     */
    private List<String> resolveConfirmedMatches(String pattern, SetLevelOptions opts) {
        List<String> matches = matchesFor(pattern);
        if (!opts.confirmed()) {
            throw new ConfirmationRequiredException(pattern, matches);
        }
        return matches;
    }

    /** Every currently-known logger name {@code pattern} matches -- validates the grammar as a side effect. */
    private List<String> matchesFor(String pattern) {
        Predicate<String> matcher = NameFilter.compile(pattern);
        TreeSet<String> knownNames = new TreeSet<>(adapter.knownLoggerNames());
        knownNames.addAll(overrides.all().keySet());
        List<String> matches = new ArrayList<>();
        for (String name : knownNames) {
            if (matcher.test(name)) {
                matches.add(name);
            }
        }
        return matches;
    }

    /**
     * Runs {@code setLogger}'s capability pre-flight without mutating anything —
     * throws {@link CapabilityDeniedException} (or, for a pattern target,
     * {@link ConfirmationRequiredException}, or {@link IllegalArgumentException}
     * for a trailing-star target) exactly where {@code setLogger} would.
     * {@link AggregateLevelControl} calls this against <em>every</em>
     * context before broadcasting a {@code setLogger}, so a denial in any one
     * context fails the whole broadcast before any context is mutated
     * (doc/specs/wildfly-support.md, "all pass or all fail").
     */
    public void checkSetLevelPermitted(String target, Level level, SetLevelOptions options) {
        checkSetLevelPermittedAndResolve(target, level, options);
    }

    /**
     * {@link #checkSetLevelPermitted(String, Level, SetLevelOptions)}, plus
     * the resolved match list it already had to compute internally --
     * {@link AggregateLevelControl}'s broadcast keeps this result and hands
     * it to {@link #setLogger(String, Level, SetLevelOptions, List)} instead
     * of discarding it and re-resolving the same pattern a second time (a
     * code-review finding).
     */
    List<String> checkSetLevelPermittedAndResolve(String target, Level level, SetLevelOptions options) {
        Objects.requireNonNull(target, "target");
        SetLevelOptions opts = options == null ? SetLevelOptions.defaults() : options;
        rejectIfTrailingWildcard(target, level);
        List<String> targets = NameFilter.isPattern(target)
                ? resolveConfirmedMatches(target, opts)
                : List.of(target);
        checkSetLevelPermitted(withForceTargets(targets, level, opts), level, opts); // F7: all or nothing
        return targets;
    }

    /** {@code targets}, plus with {@code --force} every descendant it would force under them (F7). */
    private List<String> withForceTargets(List<String> targets, Level level, SetLevelOptions opts) {
        if (!opts.force()) {
            return targets;
        }
        List<String> checked = new ArrayList<>(targets);
        TreeSet<String> names = knownNames();
        Set<String> targetSet = Set.copyOf(targets);
        for (String name : targets) {
            checked.addAll(forceTargets(descendantsNotFollowing(name, level, names, targetSet)));
        }
        return checked;
    }

    private void checkSetLevelPermitted(List<String> targets, Level level, SetLevelOptions opts) {
        // Pre-check capability for every target before mutating any of
        // them (see the implementation plan's design call #5): removes
        // "partially applied because a capability was denied N loggers in"
        // as a failure mode. Does not eliminate a mid-fan-out adapter-level
        // exception's partial effect -- the adapter has no rollback
        // primitive, so that residual case is intentional, not hidden.
        for (String target : targets) {
            Capability required = requiredCapabilityFor(target, level);
            if (!policy.isGranted(required)) {
                throw new CapabilityDeniedException(required);
            }
        }
        // persist is required in addition to raise/lower whenever the
        // change is meant to outlive this session (doc/specs/persistence.md
        // "Capability and audit") -- checked once per call, not once per
        // target: PERSIST is a property of the call's tier, not of any one
        // target, and a call with zero targets (a pattern matching no
        // currently-known logger) must not skip this check just because the
        // loop above never ran (a code-review finding -- this used to be
        // nested inside it).
        if (opts.tier() != PersistenceTier.SESSION && !policy.isGranted(Capability.PERSIST)) {
            throw new CapabilityDeniedException(Capability.PERSIST);
        }
    }

    /**
     * Throws the usage error {@link #setLogger}/{@link #checkSetLevelPermitted}
     * share for a trailing-wildcard target (doc/specs/
     * pattern-selection-semantics.md, Decision #5) -- pulled into one place
     * (a code-review finding) so the two call sites can't drift if this rule
     * ever changes.
     */
    private static void rejectIfTrailingWildcard(String target, Level level) {
        if (NameFilter.isTrailingWildcard(target)) {
            throw rejectTrailingWildcard(target, level);
        }
    }

    /**
     * Builds the usage error for a trailing-wildcard target -- naming the
     * literal ancestor (the target with its trailing {@code ".*"} stripped)
     * as the fix, since the framework's own inheritance already covers every
     * descendant once the ancestor itself is set.
     *
     * <p>A target with <em>both</em> a leading and a trailing star (e.g.
     * {@code "*.apache.tomcat.*"}) strips down to an ancestor that is
     * itself still a pattern -- there is no single literal logger name to
     * set, so the framework-inheritance fix doesn't apply and isn't offered
     * (a code-review finding against an earlier version of this message,
     * which suggested running the still-a-pattern "ancestor" as if it were
     * one, silently contradicting its own inheritance claim).
     */
    private static IllegalArgumentException rejectTrailingWildcard(String target, Level level) {
        String ancestor = target.substring(0, target.length() - 2);
        String header = "'" + target + "': a trailing wildcard isn't accepted for a level-setting command.";
        if (NameFilter.isPattern(ancestor)) {
            return new IllegalArgumentException(header + " '" + ancestor + "' still matches more than one "
                    + "logger with no common ancestor to set instead -- run 'logctl list loggers " + ancestor
                    + " --show-all' to see the current matches, then set the ones you actually want by their own "
                    + "exact name.");
        }
        String fix = "logctl set logger " + ancestor + " " + level.name();
        return new IllegalArgumentException(header + " Every descendant of '" + ancestor + "' already inherits "
                + "its level from the logging framework once '" + ancestor + "' itself is set -- run '" + fix
                + "' instead (add --force to also set loggers under it that have their own level).");
    }

    @Override
    public ResetOutcome resetLogger(String target, boolean includeSticky) {
        return resetLogger(target, includeSticky, false);
    }

    /**
     * doc/specs/reset-to-native.md: a plain reset lands on the baseline, clearing a reset to
     * native along with any override; {@code toNative} lands a vendor-named logger on its native
     * value instead, until restart. A target with neither an override nor a vendor-layer change
     * to make is a no-op.
     */
    @Override
    public ResetOutcome resetLogger(String target, boolean includeSticky, boolean toNative) {
        Objects.requireNonNull(target, "target");
        if (NameFilter.isPattern(target)) {
            return resetPattern(target, includeSticky, toNative);
        }
        Optional<LevelOverride> existing = overrides.get(target);
        boolean ownChange = existing.isPresent() || vendorLayerWouldChange(target, toNative);
        List<String> forced = forcedBy(target);
        if (!ownChange && forced.isEmpty()) {
            return ResetOutcome.nothingReset(); // no-op, not an error -- per spec
        }
        if (existing.isPresent() && existing.get().tier() == PersistenceTier.STICKY && !includeSticky) {
            // Decision #1 (doc/specs/reset-command-surface.md): a single
            // named target refuses outright rather than silently doing
            // nothing -- checked before the capability check below, same
            // "validate the target's shape/eligibility first" ordering
            // rejectIfTrailingWildcard already uses ahead of setLogger's own
            // capability check. With --to-native too: the vendor layer is
            // left alone when the reset is refused.
            throw rejectSticky(target);
        }
        // Simplification for this slice: every reset requires LEVEL_LOWER,
        // regardless of whether reverting to baseline happens to raise or
        // lower the effective level for this particular logger. resetAll's
        // "get me back to normal" framing is the dominant use case; the
        // capability-direction nuance for a reset that's actually a raise
        // (reverting a manual silence) is a known, documented gap -- not
        // resolved by the spec, not addressed here.
        requireCapability(Capability.LEVEL_LOWER);
        List<String> reverted = new ArrayList<>();
        if (ownChange) {
            ResetStep step = resetOne(target, existing.orElse(null), toNative, source());
            if (step.overrideRemoved()) {
                safePersist(() -> stateStore.remove(target));
            }
            reverted.add(target);
        }
        ResetOutcome forcedOutcome = resetForced(target, forced, includeSticky);
        reverted.addAll(forcedOutcome.revertedLoggerNames());
        changeListener.onChange(); // this logger's override just went away -- an AUTO handler tracking it needs to know
        return new ResetOutcome(reverted, forcedOutcome.skippedStickyLoggerNames());
    }

    /**
     * Resets the overrides an earlier {@code --force} on {@code parent} made and that still carry
     * its tag -- doc/specs/set-logger-force.md F8: one changed since no longer carries it and is
     * left alone. Each lands where it was found, its reset-to-native state kept as it is. A
     * sticky one is skipped and reported unless {@code includeSticky}. One state-file rewrite.
     */
    private ResetOutcome resetForced(String parent, List<String> names, boolean includeSticky) {
        List<String> reverted = new ArrayList<>();
        List<String> skippedSticky = new ArrayList<>();
        for (String name : names) {
            Optional<LevelOverride> current = overrides.get(name);
            if (current.isEmpty() || !parent.equals(current.get().forcedBy())) {
                continue; // changed since the snapshot -- no longer the parent's to reset
            }
            if (current.get().tier() == PersistenceTier.STICKY && !includeSticky) {
                skippedSticky.add(name);
                continue;
            }
            if (resetOne(name, current.get(), baselines.isResetToNative(name), source()).overrideRemoved()) {
                reverted.add(name);
            }
        }
        if (!reverted.isEmpty()) {
            safePersist(() -> stateStore.removeAll(reverted));
        }
        return new ResetOutcome(reverted, skippedSticky);
    }

    /**
     * A pattern target's {@code resetLogger} (doc/specs/
     * pattern-selection-semantics.md "Operations") -- resolves {@code
     * pattern}'s current match set (same matcher as always) and resets
     * whichever of those loggers carry an active {@link LevelOverride},
     * regardless of how that override came to exist, or have a vendor-layer
     * change to make (doc/specs/reset-to-native.md). A {@code STICKY} match is
     * left alone and reported rather than refused (doc/specs/
     * reset-command-surface.md, Decision #1 -- a pattern names a set, however
     * large, not one specific thing).
     */
    private ResetOutcome resetPattern(String pattern, boolean includeSticky, boolean toNative) {
        // One read per candidate name, not two (a code-review finding
        // against an earlier version of this method, which read `overrides`
        // once to decide whether a name qualified, then again, separately,
        // right before reverting it): iterate matchesFor's plain name
        // snapshot -- same discipline sweepExpiredOverrides follows -- and
        // act on whatever a single fresh overrides.get(name) finds. The
        // capability check is deferred to the first name actually reset, so
        // a match set with nothing to reset (nothing overridden, or every
        // match sticky-skipped) still skips it entirely, same convention as
        // an exact-name target.
        TreeSet<String> candidates = new TreeSet<>(matchesFor(pattern));
        Predicate<String> matcher = NameFilter.compile(pattern);
        for (String vendorName : baselines.vendorLoggerNames()) {
            if (matcher.test(vendorName)) {
                candidates.add(vendorName); // named by the vendor file but not instantiated yet
            }
        }
        Map<String, TreeSet<String>> forced = forcedByParent();
        for (String name : List.copyOf(candidates)) {
            candidates.addAll(forced.getOrDefault(name, new TreeSet<>())); // a reset match takes its forced ones (F8)
        }
        return resetEach(candidates, includeSticky, toNative, false);
    }

    @Override
    public ResetOutcome resetAllLoggers(boolean includeSticky) {
        return resetAllLoggers(includeSticky, false);
    }

    @Override
    public ResetOutcome resetAllLoggers(boolean includeSticky, boolean toNative) {
        // Unconditional capability check up front, matching the removed
        // resetAll()'s own convention (unlike resetPattern's lazy check) --
        // "reset everything" asks for authorization to do that regardless of
        // what, if anything, currently qualifies.
        requireCapability(Capability.LEVEL_LOWER);
        TreeSet<String> candidates = new TreeSet<>(overrides.all().keySet());
        candidates.addAll(toNative ? baselines.activeVendorLoggerNames() : baselines.resetToNativeNames());
        return resetEach(candidates, includeSticky, toNative, true);
    }

    /**
     * The shared loop of {@link #resetPattern} and {@link #resetAllLoggers}: resets every
     * candidate that has an override or a vendor-layer change to make, skipping and reporting a
     * sticky override unless {@code includeSticky}. One state-file rewrite for the whole set
     * (issue #17).
     */
    private ResetOutcome resetEach(Collection<String> candidates, boolean includeSticky, boolean toNative,
            boolean capabilityChecked) {
        List<String> reverted = new ArrayList<>();
        List<String> skippedSticky = new ArrayList<>();
        List<String> removedOverrides = new ArrayList<>();
        boolean checked = capabilityChecked;
        for (String name : candidates) {
            Optional<LevelOverride> current = overrides.get(name);
            if (current.isEmpty() && !vendorLayerWouldChange(name, toNative)) {
                continue;
            }
            if (current.isPresent() && current.get().tier() == PersistenceTier.STICKY && !includeSticky) {
                skippedSticky.add(name);
                continue;
            }
            if (!checked) {
                requireCapability(Capability.LEVEL_LOWER);
                checked = true;
            }
            ResetStep step = resetOne(name, current.orElse(null), toNative, source());
            if (step.changed()) {
                reverted.add(name);
            }
            if (step.overrideRemoved()) {
                removedOverrides.add(name);
            }
        }
        if (reverted.isEmpty() && skippedSticky.isEmpty()) {
            return ResetOutcome.nothingReset();
        }
        if (!removedOverrides.isEmpty()) {
            safePersist(() -> stateStore.removeAll(removedOverrides)); // one rewrite, not one per logger (issue #17)
        }
        if (!reverted.isEmpty()) {
            changeListener.onChange();
        }
        return new ResetOutcome(reverted, skippedSticky);
    }

    /** How many vendor-named loggers are reset to native -- the {@code status}/{@code env} count. */
    public int resetToNativeCount() {
        return baselines.resetToNativeNames().size();
    }

    /** The loggers reset to native in this context -- what {@link AggregateLevelControl#addContext} copies to a newcomer. */
    public Set<String> resetToNativeLoggerNames() {
        return baselines.resetToNativeNames();
    }

    /**
     * Reset to native in this context what another context in the same aggregate already has --
     * the {@link #adoptOverride} counterpart (doc/specs/reset-to-native.md "Multi-context"). No
     * capability check: it reinstates what an already-authorized reset established. Audited with
     * source {@code "resume"}, like an adopted override.
     */
    public void adoptResetToNative(Collection<String> loggerNames) {
        for (String name : loggerNames) {
            if (baselines.markResetToNative(name) && overrides.get(name).isEmpty()) {
                applyBaseline(name, "resume", VendorDefaults.RESET_TO_NATIVE_REASON);
            }
        }
    }

    /** Puts a logger reset to native back on its native value, unaudited -- undoing a vendor re-apply that lost a race. */
    private void restoreNativeSilently(String loggerName, LoggingAdapter targetAdapter) {
        try {
            baselines.restore(loggerName, targetAdapter);
        } catch (IllegalStateException neverCaptured) {
            // nothing to restore to
        }
    }

    /** Whether a reset of {@code name} would change its vendor layer -- see {@link #resetOne}. */
    private boolean vendorLayerWouldChange(String name, boolean toNative) {
        return toNative
                ? baselines.vendorLevel(name).isPresent() && !baselines.isResetToNative(name)
                : baselines.isResetToNative(name);
    }

    /**
     * Resets one logger: first its vendor layer (doc/specs/reset-to-native.md -- {@code toNative}
     * ignores a vendor level until restart, a plain reset puts one back), then its override, if
     * {@code current} is one, landing on the resulting baseline. With no override, a vendor-layer
     * change is applied on its own. Capability and sticky checks are the caller's.
     */
    private ResetStep resetOne(String loggerName, LevelOverride current, boolean toNative, String auditSource) {
        boolean layerChanged = toNative
                ? baselines.markResetToNative(loggerName)
                : baselines.clearResetToNative(loggerName);
        String reason = ResetStep.reason(layerChanged, toNative);
        if (current != null && applyReset(loggerName, current, auditSource, reason)) {
            return new ResetStep(true, true);
        }
        if (layerChanged && overrides.get(loggerName).isEmpty()) {
            applyBaseline(loggerName, auditSource, reason);
        }
        return new ResetStep(layerChanged, false);
    }

    /**
     * Sets {@code loggerName} to its baseline with no override involved -- a vendor-layer change
     * on its own. A logger whose native value was never captured (its vendor default failed to
     * apply at install) is left alone: there is no native value to land on, and throwing here
     * would abort a bulk reset part-way through.
     */
    private void applyBaseline(String loggerName, String auditSource, String reason) {
        String previousValue = adapter.configuredLevel(loggerName).map(Level::toString).orElse("<inherited>");
        Optional<Level> baseline;
        try {
            baseline = baselines.get(loggerName);
        } catch (IllegalStateException neverCaptured) {
            return;
        }
        baselines.restore(loggerName, adapter);
        auditLog.record(new AuditRecord(Instant.now(), principal, auditSource, loggerName, previousValue,
                baseline.map(Level::toString).orElse("<inherited>"), reason, AuditRecord.Action.REVERSION));
    }

    /**
     * Builds the usage error for a sticky exact-name reset target (doc/specs/
     * reset-command-surface.md, Decision #1) -- reuses {@code
     * IllegalArgumentException}, the same type {@link #rejectTrailingWildcard}
     * already throws for a different {@code reset}/{@code set} usage
     * mistake, so it needs no new exception type and reaches {@code logctl}
     * as the same exit-2 usage error (doc/specs/cli-transport.md's existing
     * {@code IllegalArgumentException} -&gt; exit 2 mapping, unchanged by
     * this slice).
     */
    private static IllegalArgumentException rejectSticky(String target) {
        return new IllegalArgumentException(
                "'" + target + "' is STICKY -- reset refused without --include-sticky.");
    }

    /** When a framework reconfiguration last made {@link #reapplyActiveOverrides} run; null if never. */
    private volatile Instant lastReapplyAt;

    /**
     * A native level change this soon after a reconfiguration is the application's own start-up
     * configuration (Spring's {@code logging.level} after its swap, spike SB6): put back and audited, but
     * not warned about (doc/specs/log4j2-adapter.md A1).
     */
    static final Duration RECONFIGURATION_QUIET = Duration.ofSeconds(5);

    /**
     * Re-applies every currently-tracked override to {@code adapter} --
     * called from the composition root's reconfiguration-reset callback
     * (doc/specs/persistence.md "Reconfiguration re-application") once a
     * real reset event exists to drive it; also exercised directly by
     * tests, per doc/specs/level-control.md's re-appliability note.
     */
    public void reapplyActiveOverrides(LoggingAdapter targetAdapter) {
        reapplyActiveOverrides(targetAdapter, Instant.now());
    }

    /**
     * {@link #reapplyActiveOverrides(LoggingAdapter)}, stamped with the caller's clock: the
     * {@link #RECONFIGURATION_QUIET} window of {@link #reassertAfterNativeChange} is measured against it.
     */
    void reapplyActiveOverrides(LoggingAdapter targetAdapter, Instant now) {
        lastReapplyAt = now;
        baselines.refreshNativeTokens(targetAdapter); // keep a token only if the application still declares its level (N3)
        // The vendor layer first, for loggers no override covers -- doc/specs/vendor-defaults.md
        // "Reconfiguration and the verification sweep": a framework reset erased it too.
        for (String name : baselines.vendorLoggerNames()) {
            if (overrides.get(name).isEmpty() && !baselines.isResetToNative(name)) {
                targetAdapter.applyLevel(name, baselines.vendorLevel(name).orElseThrow());
                if (baselines.isResetToNative(name)) {
                    restoreNativeSilently(name, targetAdapter); // a concurrent reset --to-native won
                }
            }
        }
        for (LevelOverride override : overrides.all().values()) {
            OverrideApplier.apply(override, targetAdapter);
        }
    }

    /**
     * Applies the vendor defaults file's logger levels -- doc/specs/vendor-defaults.md "Loggers".
     * Runs once, at composition-root install time, after native baseline capture and before
     * {@link #resumeFromStateStore}, so persisted overrides land on top. Each logger's native
     * baseline is captured first, so the application's own value is never read back as the
     * vendor's. Eager (Decision M1): a logger that doesn't exist yet is configured now. No
     * capability check (vendor-config-epic.md Decision #11). No audit record per logger: the load
     * itself is audited once, with the file's hash (doc/specs/quieter-output.md Q1). A logger whose
     * apply throws is skipped, the rest still apply.
     */
    public void applyVendorDefaults(Instant now) {
        for (String name : baselines.vendorLoggerNames()) {
            try {
                baselines.captureIfAbsent(name, adapter);
                Level vendorLevel = baselines.vendorLevel(name).orElseThrow();
                adapter.applyLevel(name, vendorLevel);
            } catch (RuntimeException e) {
                Diagnostics.warn("failed to apply the vendor default for logger '" + name
                        + "', skipping it: " + e);
            }
        }
    }

    /**
     * The verification sweep (doc/specs/wildfly-support.md, §15.5; §15.5's
     * "re-establish installed state from an event <em>or</em> a periodic
     * sweep"): for every active override, compare the adapter's current
     * {@code effectiveLevel} against the override's level. Where they
     * disagree, something reconfigured the logger out from under us — a
     * WildFly {@code /subsystem=logging} change, an XML edit + {@code
     * :reload}, JBoss LogManager having no reconfiguration event of its own
     * (§4.3) — so re-apply it and record a {@code "verification-sweep"}
     * mutation. Idempotent: an already-correct override is skipped, so a
     * quiet system produces no re-applies and no audit noise. Expired {@code
     * FOR} overrides are left to {@link #sweepExpiredOverrides}.
     *
     * <p>Concurrency: this runs on the composition root's sweep thread while
     * {@code setLogger}/{@code resetLevel} run on a control-plane thread. It
     * follows {@link #sweepExpiredOverrides}'s discipline — iterate a snapshot
     * of <em>names</em>, re-read the registry entry per iteration, and (here)
     * re-check the entry <em>after</em> applying — so a concurrent reset that
     * removed the override cannot be "resurrected" by a stale snapshot value,
     * and a concurrent {@code setLogger} that replaced it is honoured rather
     * than shadowed.
     *
     * @return how many overrides had drifted and were re-applied
     */
    public int verifyAndReapply(Instant now) {
        return verifyOverrides(now) + verifyVendorLayer(now);
    }

    /**
     * {@link #verifyAndReapply}'s override half alone: compare each active override with the level in
     * force and put back (and audit) any that differ. Knows nothing about <em>who</em> changed the level,
     * so it neither rebases a baseline nor warns; {@link #reassertAfterNativeChange} does both, for a
     * framework that reports native changes.
     *
     * @return how many overrides had drifted and were re-applied
     */
    int verifyOverrides(Instant now) {
        return reassertDriftedOverrides(now).size();
    }

    /**
     * Puts back the overrides a level changed <em>natively</em> just undid -- Spring Boot's
     * {@code logging.level}, an Actuator {@code POST}, application code (doc/specs/log4j2-adapter.md A1,
     * {@code LoggingAdapter#onNativeChange}). The sweep's own override check, and then, because here the
     * change is known to be someone else's:
     * <ul>
     *   <li>the logger's native baseline becomes the level the native source set, read just before the
     *       override goes back (A2), so a later {@code reset} gives back Spring's level and not the one
     *       from before Spring ran;</li>
     *   <li>a {@code Diagnostics} warning, at most once a minute per logger, names the override and
     *       what undid it (A1), except within {@link #RECONFIGURATION_QUIET} of a reconfiguration.</li>
     * </ul>
     * Both run after the whole pass, not inside it, so the listener of a framework's reconfiguration
     * does the least it can while the framework holds its locks. The vendor layer is left out: a vendor
     * default sits under the application's own configuration.
     *
     * @return how many overrides had been changed and were put back
     */
    public int reassertAfterNativeChange(Instant now) {
        List<Reasserted> reasserted = reassertDriftedOverrides(now);
        for (Reasserted one : reasserted) {
            afterNativeChange(one, now);
        }
        return reasserted.size();
    }

    /**
     * One override that was found changed and put back, and what the logger held just before.
     *
     * @param changedTo     the effective level it had been changed to
     * @param nativeSetting its own configured level just before the override went back: what the native
     *                      source set (A2); empty means "inherited" only when {@code nativeSettingRead}
     * @param nativeSettingRead false if the adapter could not say (it threw): the pass still put the
     *                      override back, and no baseline is written from a value nobody read
     */
    private record Reasserted(String loggerName, LevelOverride override, Level changedTo,
                              Optional<Level> nativeSetting, Object nativeToken, boolean nativeSettingRead) {
    }

    /**
     * One pass at a time: the 30 s sweep and a framework's native-change callback both come here, from
     * different threads, and two passes that both found the same drift would both apply it and both
     * write the audit record. (A pass that finds the drift first, the sweep in the microseconds between
     * someone's {@code setLevel} and their {@code updateLoggers()}, puts the override back without the
     * rebase and the warning, which are the native-change callback's: a limit, not a race this closes.)
     */
    private final Object passLock = new Object();

    /** The shared pass: compare each active override with the level in force, put back, audit. */
    private List<Reasserted> reassertDriftedOverrides(Instant now) {
        synchronized (passLock) {
            return reassertDriftedOverridesLocked(now);
        }
    }

    private List<Reasserted> reassertDriftedOverridesLocked(Instant now) {
        List<Reasserted> reasserted = new ArrayList<>();
        for (String loggerName : List.copyOf(overrides.all().keySet())) {
            LevelOverride override = overrides.get(loggerName).orElse(null);
            if (override == null) {
                continue; // reset out from under this sweep between snapshot and now
            }
            if (override.tier() == PersistenceTier.FOR && MonotonicExpiry.isDue(override.expiresAt(), now)) {
                continue; // expired -- the expiry sweep owns this one
            }
            Level current = adapter.effectiveLevel(loggerName);
            if (current == override.level()) {
                continue; // still in force
            }

            // Read before the override overwrites it: what the native source set (A2). A logger the
            // adapter cannot read must not stop the others from being verified.
            Optional<Level> nativeSetting = Optional.empty();
            Object nativeToken = null;
            boolean nativeSettingRead = true;
            try {
                nativeSetting = adapter.configuredLevel(loggerName);
                nativeToken = nativeSetting.isPresent() ? adapter.nativeLevelToken(loggerName) : null;
            } catch (RuntimeException e) {
                nativeSettingRead = false;
            }
            OverrideApplier.apply(override, adapter);

            Optional<LevelOverride> afterApply = overrides.get(loggerName);
            if (!afterApply.map(override::equals).orElse(false)) {
                // A concurrent resetLevel/setLogger won the race between our
                // read and our apply. Undo what we just did rather than leave
                // the adapter disagreeing with the registry, and record no
                // audit for a re-apply that did not stick.
                afterApply.ifPresentOrElse(
                        replacement -> OverrideApplier.apply(replacement, adapter),
                        () -> baselines.restore(loggerName, adapter));
                continue;
            }

            auditLog.record(new AuditRecord(
                    now, principal, "verification-sweep", loggerName, current.toString(),
                    override.level().toString(), override.reason(), AuditRecord.Action.MUTATION));
            reasserted.add(new Reasserted(loggerName, override, current, nativeSetting, nativeToken, nativeSettingRead));
        }
        return reasserted;
    }

    /**
     * A2 and A1 for one override that was put back after a native change. Skipped if the override is no
     * longer the one in force (a reset or a new {@code set logger} landed since): there is then nothing
     * to explain, and a baseline written now would not match what the adapter holds. That check narrows
     * the window; it cannot close it without a lock around the control plane.
     */
    private void afterNativeChange(Reasserted one, Instant now) {
        if (!overrides.get(one.loggerName()).map(one.override()::equals).orElse(false)) {
            return;
        }
        // A level equal to the override's own is one this process wrote (a partial update), not the
        // native source's: never the baseline.
        if (one.nativeSettingRead() && !one.nativeSetting().equals(Optional.of(one.override().level()))) {
            baselines.rebaseNative(one.loggerName(), one.nativeSetting(), one.nativeToken());
        }
        warnNativeChange(one.loggerName(), one.override(), one.changedTo(), now);
    }

    /** A1: a suppressed change is never silent (§9.6), and whoever made it can find out why. */
    private void warnNativeChange(String loggerName, LevelOverride override, Level changedTo, Instant now) {
        Instant reconfigured = lastReapplyAt;
        if (reconfigured != null && Duration.between(reconfigured, now).compareTo(RECONFIGURATION_QUIET) < 0) {
            return;
        }
        Diagnostics.warnThrottled("native-change:" + loggerName,
                "logger '" + loggerName + "' was changed to " + changedTo + " outside LogAperture, and the "
                        + "override on it was put back (" + override.level() + ", " + override.tier()
                        + ", set " + ago(Duration.between(override.appliedAt(), now)) + " via " + override.source()
                        + (override.reason() == null || override.reason().isEmpty()
                                ? "" : ", reason: " + override.reason())
                        + "). 'logctl reset logger " + loggerName
                        + (override.tier() == PersistenceTier.STICKY ? " --include-sticky" : "")
                        + "' ends the override.",
                null);
    }

    /** "12 minutes ago", "3 hours ago": coarse, for a person reading a log line. */
    private static String ago(Duration elapsed) {
        long seconds = Math.max(0, elapsed.getSeconds());
        if (seconds < 90) {
            return seconds + " s ago";
        }
        if (seconds < 90 * 60) {
            return Math.round(seconds / 60.0) + " minutes ago";
        }
        return Math.round(seconds / 3600.0) + " hours ago";
    }

    /**
     * The verification sweep's vendor half -- doc/specs/vendor-defaults.md "Reconfiguration and
     * the verification sweep": a vendor-defaulted logger with no override whose configured level
     * no longer matches the vendor level is re-applied. Same re-check-after-apply discipline as
     * the override half: if an override appeared meanwhile, it wins.
     */
    private int verifyVendorLayer(Instant now) {
        int reapplied = 0;
        for (String loggerName : baselines.vendorLoggerNames()) {
            if (overrides.get(loggerName).isPresent() || baselines.isResetToNative(loggerName)) {
                continue;
            }
            Level vendorLevel = baselines.vendorLevel(loggerName).orElseThrow();
            Optional<Level> current = adapter.configuredLevel(loggerName);
            if (current.isPresent() && current.get() == vendorLevel) {
                continue;
            }
            adapter.applyLevel(loggerName, vendorLevel);
            Optional<LevelOverride> raced = overrides.get(loggerName);
            if (raced.isPresent()) {
                OverrideApplier.apply(raced.get(), adapter);
                continue;
            }
            if (baselines.isResetToNative(loggerName)) {
                // A concurrent reset --to-native won between our check and our apply -- undo,
                // since nothing else re-asserts a logger reset to native.
                restoreNativeSilently(loggerName, adapter);
                continue;
            }
            auditLog.record(new AuditRecord(now, principal, "verification-sweep", loggerName,
                    current.map(Level::toString).orElse("<inherited>"), vendorLevel.toString(), null,
                    AuditRecord.Action.MUTATION));
            reapplied++;
        }
        return reapplied;
    }

    /**
     * Every override this context currently tracks — used by {@link
     * AggregateLevelControl} to re-broadcast the active set onto a
     * context that registered after they were applied
     * (doc/specs/wildfly-support.md, "The redeploy loop").
     */
    public List<LevelOverride> activeOverrides() {
        return List.copyOf(overrides.all().values());
    }

    /**
     * Applies an override that another context in the same aggregate
     * already holds, onto this context — the multi-context broadcast /
     * redeploy re-application path (doc/specs/wildfly-support.md). Adapter
     * mutation, registry commit, and a {@code "resume"} audit record; no
     * capability check (this reinstates state an already-authorized action
     * established) and no state-store write (the originating context
     * already persisted it to the shared store). Deliberately does not fire
     * {@link #changeListener} — this runs once per rebroadcast override
     * during a redeploy, and firing a full AUTO recompute after each one
     * would compute against a partially-rebroadcast context; the caller
     * (doc/specs/handler-floor-control.md "Persistence and resume ordering")
     * does one recompute pass after every override for the new context has
     * been adopted instead.
     */
    public void adoptOverride(LevelOverride override) {
        Objects.requireNonNull(override, "override");
        baselines.captureIfAbsent(override.loggerName(), adapter);
        String previousValue = adapter.effectiveLevel(override.loggerName()).toString();
        OverrideApplier.apply(override, adapter);
        overrides.put(override);
        auditLog.record(new AuditRecord(
                Instant.now(), principal, "resume", override.loggerName(), previousValue,
                override.level().toString(), override.reason(), AuditRecord.Action.MUTATION));
    }

    /**
     * Runs once, at composition-root install time, after baseline capture
     * and before this service is handed back to its caller (doc/specs/
     * persistence.md "Resume on restart"). Bypasses capability checks
     * deliberately -- this reinstates state a previous, already-authorized
     * session persisted; it is not a new operator action. Deliberately does
     * not fire {@link #changeListener} per entry, for the same reason {@link
     * #adoptOverride} doesn't (doc/specs/handler-floor-control.md
     * "Persistence and resume ordering") — the composition root does one
     * recompute pass after both this and the handler service's own resume
     * have finished.
     *
     * @param now injected so tests can simulate "time has passed since the
     *            override was persisted" without a real sleep
     */
    public int resumeFromStateStore(Instant now) {
        int resumed = 0;
        for (LevelOverride persisted : stateStore.loadAll()) {
            try {
                if (resumeOne(persisted, now)) {
                    resumed++;
                }
            } catch (RuntimeException e) {
                // One bad persisted entry must not take the whole install
                // down with it (§9's fail-open discipline) -- skip it and
                // keep resuming the rest.
                Diagnostics.warn("failed to resume persisted override for '"
                        + persisted.loggerName() + "', skipping it: " + e);
            }
        }
        return resumed;
    }

    /** @return whether {@code persisted} is now in force (not expired while stopped) */
    private boolean resumeOne(LevelOverride persisted, Instant now) {
        baselines.captureIfAbsent(persisted.loggerName(), adapter);

        if (persisted.tier() == PersistenceTier.FOR && MonotonicExpiry.isDue(persisted.expiresAt(), now)) {
            // Expired while this JVM was down -- never (re-)applied this
            // session, but still recorded as a reversion and dropped
            // from the store, so the audit trail doesn't have a silent
            // gap where the override simply stops existing.
            recordReversionForNeverApplied(persisted, now);
            safePersist(() -> stateStore.remove(persisted.loggerName()));
            return false;
        }

        OverrideApplier.apply(persisted, adapter);
        overrides.put(persisted);
        return true; // audited once for the whole resume by the composition root (quieter-output.md Q2)
    }

    /**
     * Reverts every {@code FOR} override whose {@code expiresAt} is at or
     * before {@code now}, and drops it from {@code stateStore} so it
     * doesn't reappear on a later resume (doc/specs/persistence.md "Expiry
     * enforcement"). Owned and scheduled by the composition root, not by
     * this class -- {@code core} has no opinion about *when* this runs,
     * only what running it does.
     */
    public void sweepExpiredOverrides(Instant now) {
        // Iterate a snapshot of names, but re-read each one's CURRENT value
        // right before deciding to revert it -- the snapshot can be stale
        // by the time this loop reaches an entry (a concurrent setLogger may
        // have already replaced it), and applyReset's compare-and-remove
        // uses this same fresh value, not the (possibly stale) one below.
        List<String> reverted = new ArrayList<>();
        for (String loggerName : overrides.all().keySet()) {
            Optional<LevelOverride> current = overrides.get(loggerName);
            if (current.isPresent() && current.get().tier() == PersistenceTier.FOR
                    && MonotonicExpiry.isDue(current.get().expiresAt(), now)
                    && applyReset(loggerName, current.get(), "expiry-sweep", null)) {
                reverted.add(loggerName);
            }
        }
        if (!reverted.isEmpty()) {
            safePersist(() -> stateStore.removeAll(reverted)); // one rewrite per sweep tick, not one per expiry (issue #17)
            // Only when something actually expired -- a quiet sweep tick
            // triggers no AUTO recompute, matching this method's own
            // "idempotent, no audit noise" bar for a system with nothing to do.
            changeListener.onChange();
        }
    }

    /**
     * The engine is stopping while the JVM keeps running -- a Quarkus dev-mode restart
     * (doc/specs/quarkus-extension.md #4) -- and the next engine will capture every logger's native
     * level afresh, then resume what the state file holds. So every logger this service changed goes
     * back to its native level first:
     *
     * <ul>
     *   <li>{@code SESSION} overrides are reverted for good, audited with source {@code stop}: the
     *       next engine never knows them.</li>
     *   <li>{@code for} and {@code sticky} overrides, and the vendor defaults layer, go back to the
     *       native level on the adapter only. They stay in the registry and the state file, unaudited,
     *       and the next engine resumes them on top of a true baseline. Left in place, the next engine
     *       would capture LogAperture's own level as the "native" one, and a later reset or expiry
     *       would land there.</li>
     * </ul>
     *
     * @return how many {@code SESSION} overrides were reverted
     */
    public int restoreNativeLevelsForStop() {
        int reverted = 0;
        for (String loggerName : List.copyOf(overrides.all().keySet())) {
            Optional<LevelOverride> current = overrides.get(loggerName);
            if (current.isPresent() && current.get().tier() == PersistenceTier.SESSION
                    && applyReset(loggerName, current.get(), "stop", null)) {
                reverted++;
            }
        }
        Set<String> changed = new LinkedHashSet<>(overrides.all().keySet());
        changed.addAll(baselines.vendorLoggerNames());
        for (String loggerName : changed) {
            if (!baselines.isCaptured(loggerName)) {
                continue; // never touched by this engine
            }
            try {
                baselines.restoreNative(loggerName, adapter);
            } catch (RuntimeException e) {
                Diagnostics.warn("failed to restore logger '" + loggerName + "' to its own level on stop: " + e);
            }
        }
        if (reverted > 0) {
            changeListener.onChange();
        }
        return reverted;
    }

    private Capability requiredCapabilityFor(String loggerName, Level newLevel) {
        baselines.captureIfAbsent(loggerName, adapter);
        Level current = adapter.effectiveLevel(loggerName);
        return newLevel.isMoreVerboseThan(current) ? Capability.LEVEL_RAISE : Capability.LEVEL_LOWER;
    }

    private LevelOverride applyAndRecordMutation(String loggerName, Level level, SetLevelOptions opts) {
        return applyAndRecordMutation(loggerName, level, opts, Instant.now(), null);
    }

    /**
     * @param now      the override's {@code appliedAt}, which its expiry is computed from
     * @param forcedBy the parent of a forced descendant (doc/specs/set-logger-force.md), audited with
     *                 origin {@code forced by <parent>}; {@code null} for an ordinary set
     */
    private LevelOverride applyAndRecordMutation(String loggerName, Level level, SetLevelOptions opts, Instant now,
            String forcedBy) {
        baselines.captureIfAbsent(loggerName, adapter);
        String previousValue = adapter.effectiveLevel(loggerName).toString();

        Instant expiresAt = opts.tier() == PersistenceTier.FOR ? MonotonicExpiry.expiresAt(now, opts.expiresIn()) : null;
        RecipeTag recipe = forcedBy == null ? opts.recipe() : null;
        LevelOverride override = new LevelOverride(loggerName, level, opts.reason(), now, source(), opts.tier(),
                expiresAt, null, recipe == null ? null : recipe.id(), forcedBy);
        // doc/specs/recipes.md #13, B5: a recipe's change is audited as source "recipe", with its origin.
        installOverride(override, recipe == null ? source() : RECIPE_AUDIT_SOURCE, previousValue,
                forcedBy != null ? "forced by " + forcedBy : recipe == null ? null : recipe.origin());
        return override;
    }

    /**
     * The part of "create an override" that a live {@code setLogger} call
     * shares regardless of whether the target was an exact name or a
     * pattern's resolved match -- mutate the adapter, commit to the
     * registry, persist per {@code override}'s tier, and audit it under
     * {@code auditSource}.
     */
    private void installOverride(LevelOverride override, String auditSource, String previousValue, String origin) {
        OverrideApplier.apply(override, adapter); // mutation: the point of no return

        overrides.put(override); // commit
        // state-store write -- SESSION also removes, in case this logger
        // had a previously-persisted FOR/STICKY entry that this plain
        // mutation now supersedes; leaving it would reappear on resume.
        if (override.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.save(override));
        } else {
            safePersist(() -> stateStore.remove(override.loggerName()));
        }
        auditLog.record(new AuditRecord(
                override.appliedAt(), principal, auditSource, override.loggerName(), previousValue,
                override.level().toString(), override.reason(), AuditRecord.Action.MUTATION, origin)); // audit
    }

    /**
     * @return {@code true} if this call actually reverted {@code loggerName} (adapter
     *         mutated, registry entry removed, audit recorded) -- {@code false} if a
     *         concurrent change already superseded {@code toRevert}, nothing to do. The
     *         state-store write is the caller's responsibility (a single-target caller
     *         persists immediately; a batch caller like {@code resetAll} or the expiry
     *         sweep collects every {@code true} name and makes one {@code removeAll}
     *         call after its loop -- doc/specs/persistence.md "Batch removal", issue #17).
     */
    private boolean applyReset(String loggerName, LevelOverride toRevert, String auditSource, String reasonOverride) {
        // Atomic compare-and-remove first: if the registry's current entry
        // for this logger is no longer exactly `toRevert`, a concurrent
        // setLogger already replaced it (the expiry sweep's own race, per
        // doc/specs/persistence.md's review) -- bail out without touching
        // the adapter, so the newer override is never clobbered.
        if (!overrides.removeIfCurrent(loggerName, toRevert)) {
            return false;
        }

        String previousValue = toRevert.level().toString();
        Optional<Level> baseline = baselines.get(loggerName); // always captured -- setLogger/resume guarantees it

        baselines.restore(loggerName, adapter); // mutation

        String newValue = baseline.map(Level::toString).orElse("<inherited>");
        auditLog.record(new AuditRecord(
                Instant.now(), principal, auditSource, loggerName, previousValue, newValue, reasonOverride,
                AuditRecord.Action.REVERSION)); // audit
        return true;
    }

    /**
     * Guards a {@link StateStore} call against a misbehaving implementation
     * -- {@link FileStateStore} itself never throws (it catches and logs
     * its own I/O failures, per doc/specs/persistence.md "Failure
     * handling"), but a {@code StateStore} that does throw must still leave
     * level control fully functional in-memory for the session, not
     * propagate and abort an otherwise-successful mutation.
     */
    private void safePersist(Runnable stateStoreCall) {
        try {
            stateStoreCall.run();
        } catch (RuntimeException e) {
            Diagnostics.warn("state store operation failed, continuing in-memory only: " + e);
        }
    }

    /** A {@code FOR} override that expired while this JVM was stopped -- never reapplied, only recorded. */
    private void recordReversionForNeverApplied(LevelOverride persisted, Instant now) {
        Optional<Level> baseline = baselines.get(persisted.loggerName());
        String newValue = baseline.map(Level::toString).orElse("<inherited>");
        auditLog.record(new AuditRecord(
                now, principal, "resume", persisted.loggerName(), persisted.level().toString(), newValue,
                "expired while stopped", AuditRecord.Action.REVERSION));
    }

    private void requireCapability(Capability capability) {
        if (!policy.isGranted(capability)) {
            throw new CapabilityDeniedException(capability);
        }
    }

    /**
     * The loggers {@code logctl export vendor-defaults} writes -- doc/specs/vendor-defaults-export.md
     * "What goes into the export": each logger's {@code sticky} override if it has one, otherwise
     * its vendor level unless it is reset to native (X4). A {@code session}/{@code for} override
     * is ignored, so the vendor level (if any) is exported instead (X2). Sorted by name. A sticky
     * override's entry carries its state id (doc/specs/export-round-trip.md).
     */
    public List<VendorDefaults.LoggerDefault> exportLoggers() {
        requireCapability(Capability.VIEW);
        Map<String, String> stateIds = new java.util.HashMap<>();
        for (LevelOverride persisted : stateStore.loadAll()) {
            if (persisted.stateId() != null) {
                stateIds.put(persisted.loggerName(), persisted.stateId());
            }
        }
        Map<String, VendorDefaults.LoggerDefault> exported = new java.util.TreeMap<>();
        for (String name : baselines.vendorLoggerNames()) {
            if (!baselines.isResetToNative(name)) {
                exported.put(name, new VendorDefaults.LoggerDefault(name, baselines.vendorLevel(name).orElseThrow(),
                        baselines.vendorReason(name).orElse(null)));
            }
        }
        for (LevelOverride override : overrides.all().values()) {
            if (override.tier() == PersistenceTier.STICKY) {
                exported.put(override.loggerName(), new VendorDefaults.LoggerDefault(override.loggerName(),
                        override.level(), override.reason(), stateIds.get(override.loggerName())));
            }
        }
        return List.copyOf(exported.values());
    }

    /**
     * The stricter (higher-ordinal, less verbose) of two {@link HandlerFloor}
     * readings for what turned out to be the same {@link HandlerRef} --
     * used to merge two targets' blocking-handler results without losing
     * whichever one actually needs the stricter fix (code-review finding;
     * see the merge call site above).
     */
    static HandlerFloor stricterFloor(HandlerFloor a, HandlerFloor b) {
        return a.currentLevel().compareTo(b.currentLevel()) >= 0 ? a : b;
    }

    /** The source of a change made now: the caller's {@link CallOrigin}, else the fixed one. */
    private String source() {
        return CallOrigin.source(fixedSource);
    }
}
