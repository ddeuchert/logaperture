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

import org.logaperture.bridge.Diagnostics;
import org.logaperture.api.HandlerDiagnostics;
import org.logaperture.api.HandlerInfo;
import org.logaperture.api.HandlerLevelMode;
import org.logaperture.api.FollowedHandler;
import org.logaperture.api.HandlerLevelOverride;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.HandlerResetOutcome;
import org.logaperture.api.Level;
import org.logaperture.api.LevelOverride;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.SetHandlerLevelOptions;
import org.logaperture.api.SquelchedLogger;
import org.logaperture.core.spi.LoggingAdapter;
import org.logaperture.core.spi.StateStore;
import org.logaperture.core.spi.UnknownHandlerException;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * The handler-level-control engine — the {@link LevelControlService}
 * counterpart for {@code logctl set handler <name> <level>}, per doc/specs/
 * handler-floor-control.md. Same ordering discipline as {@link
 * LevelControlService}: <b>capability check &rarr; adapter mutation &rarr;
 * registry commit &rarr; state-store write &rarr; audit record</b>.
 *
 * <p>Deliberately a separate class from {@link LevelControlService} rather
 * than folded into it: independent lifetime (doc/specs/
 * handler-floor-control.md "Independent lifetime" — a handler override is
 * not coupled to any logger override), so it needs none of {@link
 * LevelControlService}'s fan-out/overlap machinery, only its own baseline,
 * registry, and persistence, one entry per {@link HandlerRef}.
 */
public final class HandlerLevelControlService implements HandlerLevelControlOperations {

    private final LoggingAdapter adapter;
    private final HandlerBaselineRegistry baselines;
    private final HandlerOverrideRegistry overrides;
    private final DefaultHandlerGroupRegistry defaultHandlerGroup;
    private final CapabilityPolicy policy;
    private final AuditLog auditLog;
    private final StateStore stateStore;
    private final String principal;
    private final String fixedSource;
    private final ActiveLoggerFloor activeLoggerFloor;

    /**
     * Handler refs resumed from persisted state whose adapter application
     * has not yet succeeded even once this process (doc/specs/
     * handler-floor-control.md "Resume resilience and baseline-key
     * migration", issue #29) -- a ref in this set is left alone by {@link
     * #verifyAndReapply} on {@link UnknownHandlerException} instead of being
     * dropped, unlike a ref that resolved before and has since genuinely
     * vanished. In-memory only, one context's lifetime; no grace window --
     * a pending ref waits indefinitely, same "no permanent give-up"
     * discipline {@code JulLoggingAdapter.ensureNamesResolved} applies to
     * name resolution itself.
     */
    private final Set<HandlerRef> pendingResume = ConcurrentHashMap.newKeySet();

    /**
     * Vendor-defaulted handlers not yet applied because they don't resolve yet -- doc/specs/
     * vendor-defaults.md "Handlers": retried on every verification-sweep tick until they do.
     * Never given up on: the vendor layer is permanent for the JVM's life.
     */
    private final Set<HandlerRef> pendingVendor = ConcurrentHashMap.newKeySet();

    /** Convenience overload for every context that doesn't need {@code AUTO} (doc/specs/handler-floor-control.md "AUTO handler level"). */
    public HandlerLevelControlService(
            LoggingAdapter adapter,
            HandlerBaselineRegistry baselines,
            HandlerOverrideRegistry overrides,
            DefaultHandlerGroupRegistry defaultHandlerGroup,
            CapabilityPolicy policy,
            AuditLog auditLog,
            StateStore stateStore,
            String principal,
            String source) {
        this(adapter, baselines, overrides, defaultHandlerGroup, policy, auditLog, stateStore, principal, source,
                ActiveLoggerFloor.NONE);
    }

    public HandlerLevelControlService(
            LoggingAdapter adapter,
            HandlerBaselineRegistry baselines,
            HandlerOverrideRegistry overrides,
            DefaultHandlerGroupRegistry defaultHandlerGroup,
            CapabilityPolicy policy,
            AuditLog auditLog,
            StateStore stateStore,
            String principal,
            String source,
            ActiveLoggerFloor activeLoggerFloor) {
        this.adapter = Objects.requireNonNull(adapter, "adapter");
        this.baselines = Objects.requireNonNull(baselines, "baselines");
        this.overrides = Objects.requireNonNull(overrides, "overrides");
        this.defaultHandlerGroup = Objects.requireNonNull(defaultHandlerGroup, "defaultHandlerGroup");
        this.policy = Objects.requireNonNull(policy, "policy");
        this.auditLog = Objects.requireNonNull(auditLog, "auditLog");
        this.stateStore = Objects.requireNonNull(stateStore, "stateStore");
        this.principal = Objects.requireNonNull(principal, "principal");
        this.fixedSource = Objects.requireNonNull(source, "source");
        this.activeLoggerFloor = Objects.requireNonNull(activeLoggerFloor, "activeLoggerFloor");
    }

    @Override
    public Optional<HandlerLevelOverride> setHandlerLevel(HandlerRef ref, Level level, SetHandlerLevelOptions options) {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(level, "level");
        SetHandlerLevelOptions opts = options == null ? SetHandlerLevelOptions.defaults() : options;

        if (!adapter.hasHandlerLevels()) {
            return Optional.empty(); // doc/specs/handler-floor-control.md "Logback / none" -- documented no-op
        }
        checkSetHandlerLevelPermitted(ref, level, opts);
        if (isGroupRef(ref)) {
            return Optional.of(applyAndRecordGroupMutation(ref, level, opts));
        }
        return Optional.of(applyAndRecordMutation(ref, level, opts));
    }

    /**
     * Refuses a single-handler ref that a user typed but that names a handler only by an identity
     * that changes on every restart: on WildFly, a handler still on its {@code <class>@<idhash>}
     * token (doc/specs/handler-floor-control.md Decision #1/#2, issue #417). Runs before anything
     * else a set checks, so no baseline is captured and no capability judged for it. Checked here
     * because core knows the ref came from a user: fan-out, resume and {@code doctor} pass the
     * adapter's own real refs to it directly. Public for the aggregate's all-or-nothing pre-check
     * of {@code auto}, whose capability check takes no ref.
     *
     * @throws UnknownHandlerException if {@code ref} is unstable in this context
     */
    public void refuseUnstableRef(HandlerRef ref) {
        if (adapter.hasHandlerLevels() && !isGroupRef(ref) && adapter.isUnstableRef(ref)) {
            throw new UnknownHandlerException(ref);
        }
    }

    /**
     * {@code squelchedByRaise} (doc/specs/handler-floor-control.md "Squelch
     * warning", issue #16) -- read-only, no capability check (nothing is
     * mutated). Not a raise at all (equal or a genuine lower) is always
     * empty, the cheap short-circuit before touching {@link
     * #activeLoggerFloor} mirrors {@link #recomputeAuto}'s own reasoning for
     * the same seam. {@link HandlerRef#ALL_HANDLERS} unions the per-real
     * answer across {@code adapter.realHandlers()}, deduplicated by logger
     * name (a logger squelched by more than one real in the group is
     * reported once, not once per real).
     */
    @Override
    public List<SquelchedLogger> squelchedByRaise(HandlerRef ref, Level newLevel) {
        Objects.requireNonNull(ref, "ref");
        Objects.requireNonNull(newLevel, "newLevel");
        if (!adapter.hasHandlerLevels()) {
            return List.of();
        }
        if (isGroupRef(ref)) {
            Map<String, SquelchedLogger> squelched = new LinkedHashMap<>();
            for (HandlerRef real : membersOf(ref)) {
                for (SquelchedLogger one : squelchedByRaiseForOneRef(real, newLevel)) {
                    squelched.putIfAbsent(one.loggerName(), one);
                }
            }
            return List.copyOf(squelched.values());
        }
        return squelchedByRaiseForOneRef(ref, newLevel);
    }

    private List<SquelchedLogger> squelchedByRaiseForOneRef(HandlerRef ref, Level newLevel) {
        Optional<Level> previousLevel = adapter.handlerLevel(ref);
        if (previousLevel.isEmpty() || !previousLevel.get().isMoreVerboseThan(newLevel)) {
            return List.of(); // no baseline to compare against, or this isn't actually a raise
        }
        List<SquelchedLogger> squelched = new ArrayList<>();
        for (LevelOverride override : activeLoggerFloor.active()) {
            // A handler at exactly a record's own level still passes it (JulLoggingAdapter's
            // real handlerFloorsBelow uses this same strict "handler stricter than record"
            // test, not "at or stricter than") -- so equality is never itself a block, on
            // either side of the raise.
            boolean wasGettingThrough = !override.level().isMoreVerboseThan(previousLevel.get());
            boolean nowBlocked = override.level().isMoreVerboseThan(newLevel);
            if (wasGettingThrough && nowBlocked) {
                squelched.add(new SquelchedLogger(override.loggerName(), override.level()));
            }
        }
        return squelched;
    }

    /**
     * Runs {@code setHandlerLevel}'s capability pre-flight without mutating
     * anything — the {@link LevelControlService#checkSetLevelPermitted}
     * counterpart for handlers. {@link AggregateLevelControl} calls this
     * against every context before broadcasting a {@code setHandlerLevel},
     * for the same "all pass or all fail" reason. A context whose adapter
     * has no handler levels never needs a grant -- there is nothing for it
     * to authorize.
     */
    public void checkSetHandlerLevelPermitted(HandlerRef ref, Level level, SetHandlerLevelOptions options) {
        if (!adapter.hasHandlerLevels()) {
            return;
        }
        refuseUnstableRef(ref);
        SetHandlerLevelOptions opts = options == null ? SetHandlerLevelOptions.defaults() : options;
        if (isGroupRef(ref)) {
            // Decision #5 (issue #13): no invented aggregate "current level"
            // for the group -- direction is judged per real handler with the
            // exact single-ref logic below, and the union of whichever
            // capabilities the reals need must all be granted.
            for (HandlerRef real : membersOf(ref)) {
                requireCapabilityIfNeeded(real, level);
            }
        } else {
            requireCapabilityIfNeeded(ref, level);
        }
        if (opts.tier() != PersistenceTier.SESSION && !policy.isGranted(Capability.PERSIST)) {
            throw new CapabilityDeniedException(Capability.PERSIST);
        }
    }

    /**
     * Empty means this context's adapter doesn't resolve {@code ref} at all
     * -- nothing to authorize here (the actual attempt will no-op/throw
     * {@code UnknownHandlerException} on its own, caught by the broadcast).
     */
    private void requireCapabilityIfNeeded(HandlerRef ref, Level level) {
        Optional<Capability> required = requiredCapabilityFor(ref, level);
        if (required.isPresent() && !policy.isGranted(required.get())) {
            throw new CapabilityDeniedException(required.get());
        }
    }

    // --- DEFAULT_HANDLERS (doc/specs/handler-floor-control.md "Default handler group", issue #28) ---------------

    /** Whether {@code ref} is a group ref (fans out over more than one real handler), not a single addressable one. */
    private boolean isGroupRef(HandlerRef ref) {
        return HandlerRef.ALL_HANDLERS.equals(ref) || HandlerRef.DEFAULT_HANDLERS.equals(ref);
    }

    /**
     * The real handlers {@code ref} fans out over, against this service's
     * own {@link #adapter} -- the common case every group-handling method
     * below uses. A non-group ref fans out over just itself.
     */
    private List<HandlerRef> membersOf(HandlerRef ref) {
        return membersOf(ref, adapter);
    }

    /**
     * {@link #membersOf(HandlerRef)}, against a caller-supplied adapter
     * instead of this service's own -- the shape {@link
     * HandlerOverrideApplier#apply} needs, since it may be re-applying to a
     * fresh post-reconfiguration adapter ({@link #reapplyActiveOverrides}),
     * not necessarily {@link #adapter}. The one seam {@link
     * HandlerRef#ALL_HANDLERS} and {@link HandlerRef#DEFAULT_HANDLERS} share
     * the exact same mutation/reset/audit machinery through, with only their
     * membership source differing.
     */
    private List<HandlerRef> membersOf(HandlerRef ref, LoggingAdapter forAdapter) {
        if (HandlerRef.ALL_HANDLERS.equals(ref)) {
            return forAdapter.realHandlers();
        }
        if (HandlerRef.DEFAULT_HANDLERS.equals(ref)) {
            return resolveDefaultHandlerMembers(forAdapter);
        }
        return List.of(ref);
    }

    /**
     * The members of {@code ref} its override actually decides -- doc/specs/
     * handler-floor-control.md "Overlapping overrides" (issue #135): every
     * member except one a more specific override covers (its own, or for
     * {@code ALL_HANDLERS} a {@code DEFAULT_HANDLERS} override it belongs
     * to). The member resolver for every path that applies, checks or
     * reverts an override already being tracked; only an explicit group set
     * ({@link #applyAndRecordGroupMutation}) still fans out over every
     * member. A non-group ref governs just itself.
     */
    private List<HandlerRef> governedMembersOf(HandlerRef ref) {
        return governedMembersOf(ref, adapter);
    }

    /** {@link #governedMembersOf(HandlerRef)}, against a caller-supplied adapter -- see {@link #membersOf(HandlerRef, LoggingAdapter)}. */
    private List<HandlerRef> governedMembersOf(HandlerRef ref, LoggingAdapter forAdapter) {
        if (!isGroupRef(ref)) {
            return List.of(ref);
        }
        List<HandlerRef> defaultMembers = HandlerRef.ALL_HANDLERS.equals(ref)
                && overrides.get(HandlerRef.DEFAULT_HANDLERS).isPresent()
                ? membersOf(HandlerRef.DEFAULT_HANDLERS, forAdapter)
                : List.of();
        List<HandlerRef> governed = new ArrayList<>();
        for (HandlerRef real : membersOf(ref, forAdapter)) {
            if (overrides.get(real).isEmpty() && !defaultMembers.contains(real)) {
                governed.add(real);
            }
        }
        return governed;
    }

    /**
     * The group override {@code real} falls back to once it has no override
     * of its own -- {@code DEFAULT_HANDLERS} before {@code ALL_HANDLERS}
     * (issue #135) -- or empty when no group covers it.
     */
    private Optional<HandlerLevelOverride> coveringGroupOverride(HandlerRef real) {
        for (HandlerRef group : List.of(HandlerRef.DEFAULT_HANDLERS, HandlerRef.ALL_HANDLERS)) {
            Optional<HandlerLevelOverride> override = overrides.get(group);
            if (override.isPresent() && membersOf(group).contains(real)) {
                return override;
            }
        }
        return Optional.empty();
    }

    /**
     * Where {@code real} lands when an override on it is reset or expires:
     * the level of the group override that now governs it (an {@code AUTO}
     * group's current target), else its baseline -- doc/specs/
     * handler-floor-control.md "Overlapping overrides" (issue #135). Throws
     * {@link IllegalStateException} like {@link HandlerBaselineRegistry#get}
     * when no group covers it and its baseline was never captured.
     */
    private Level handBackLevel(HandlerRef real) {
        Optional<HandlerLevelOverride> group = coveringGroupOverride(real);
        if (group.isEmpty()) {
            return baselines.get(real).orElse(null);
        }
        if (group.get().mode() == HandlerLevelMode.AUTO) {
            Optional<Level> explicit = activeLoggerFloor.lowestActive();
            return explicit.isPresent() ? explicit.get() : baselines.get(real).orElse(null);
        }
        return group.get().level();
    }

    /**
     * {@link DefaultHandlerGroupRegistry#members} plus this service's own
     * responsibility for the side effect it can trigger: a staleness-driven
     * prune or full discard changes what's persisted, not just what's
     * in-memory (doc/specs/handler-floor-control.md "Staleness"). Compares
     * the registry's explicit assignment before/after the call and persists
     * only when it actually changed -- silently, no audit record, matching
     * this method's own "a handler disappearing on its own isn't
     * noise-worthy" bar. {@code forAdapter} lets this run against a fresh
     * post-reconfiguration adapter too (see {@link #membersOf(HandlerRef,
     * LoggingAdapter)}) -- membership itself is adapter-independent state,
     * only its staleness check needs to know which adapter is current.
     *
     * <p>This is invoked from read-only paths too ({@code listHandlers}), so
     * the state-file write is gated on {@link Capability#PERSIST} exactly
     * like {@link #setDefaultHandlerMembers} -- a read must never perform a
     * privileged write just because staleness happened to be discovered
     * during it. The in-memory prune/discard on {@code defaultHandlerGroup}
     * itself still applies either way; only persisting it to disk is gated.
     */
    private List<HandlerRef> resolveDefaultHandlerMembers(LoggingAdapter forAdapter) {
        Optional<Set<HandlerRef>> before = defaultHandlerGroup.explicit();
        List<HandlerRef> result = defaultHandlerGroup.members(forAdapter);
        Optional<Set<HandlerRef>> after = defaultHandlerGroup.explicit();
        if (!after.equals(before) && policy.isGranted(Capability.PERSIST)) {
            if (after.isPresent()) {
                safePersist(() -> stateStore.saveDefaultHandlerMembers(toNames(after.get())));
            } else {
                safePersist(stateStore::removeDefaultHandlerMembers);
            }
        }
        return result;
    }

    /**
     * {@code logctl set default-handler <name>...} -- assigns {@code
     * DEFAULT_HANDLERS}'s explicit membership. {@code logctl reset
     * default-handler} calls this with an empty {@code names} to clear it,
     * reverting to the deterministic rule (doc/specs/
     * handler-floor-control.md "Default handler group", DH-2). Each name
     * must resolve against {@code adapter.realHandlers()}, exactly like a
     * single-handler target -- an unresolved name throws {@code
     * UnknownHandlerException} before anything is changed, so a typo never
     * partially commits. Gated on {@link Capability#PERSIST} alone (DH-6):
     * membership is always persisted once assigned, there is no lower/raise
     * direction to judge the way a level change has. One audit record for
     * the whole change (DH-3), keyed by {@code DEFAULT_HANDLERS} itself
     * rather than any one member.
     *
     * @return the new explicit membership, or empty when cleared
     */
    @Override
    public List<HandlerRef> setDefaultHandlerMembers(List<HandlerRef> names) {
        Objects.requireNonNull(names, "names");
        if (!adapter.hasHandlerLevels()) {
            return List.of(); // doc/specs/handler-floor-control.md "Logback / none" -- same documented no-op
        }
        if (!policy.isGranted(Capability.PERSIST)) {
            throw new CapabilityDeniedException(Capability.PERSIST);
        }
        if (names.isEmpty()) {
            // The pre-doc/specs/reset-to-native.md spelling of `reset default-handler`, which older
            // logctl builds still use: the same plain reset, reported as before (no explicit members).
            resetDefaultHandlerMembers(false);
            return List.of();
        }
        String previousValue = describeMembers(defaultHandlerGroup.explicit());
        Set<HandlerRef> known = Set.copyOf(adapter.realHandlers());
        Set<HandlerRef> resolved = new LinkedHashSet<>();
        for (HandlerRef name : names) {
            if (!known.contains(name) || adapter.isUnstableRef(name)) { // a token never persists (issue #417)
                throw new UnknownHandlerException(name);
            }
            resolved.add(name);
        }
        List<HandlerRef> membersBefore = membersOf(HandlerRef.DEFAULT_HANDLERS);
        defaultHandlerGroup.setExplicit(resolved);
        safePersist(() -> stateStore.saveDefaultHandlerMembers(toNames(resolved)));
        onDefaultHandlerMembersChanged(membersBefore);
        audit(new AuditRecord(Instant.now(), principal, source(), HandlerRef.DEFAULT_HANDLERS.value(),
                previousValue, describeMembers(Optional.of(resolved)), null, AuditRecord.Action.MUTATION));
        return List.copyOf(resolved);
    }

    private static String describeMembers(Optional<Set<HandlerRef>> members) {
        return members.map(HandlerLevelControlService::toNames).map(names -> String.join(", ", names))
                .orElse("<rule-derived>");
    }

    private static List<String> toNames(Set<HandlerRef> refs) {
        return refs.stream().map(HandlerRef::value).toList();
    }

    // --- AUTO handler level (doc/specs/handler-floor-control.md "AUTO handler level", issue #20) ---------------

    /**
     * {@code logctl set handler <name> AUTO} — puts {@code ref} into a
     * self-tracking mode instead of a fixed level: its applied level tracks
     * {@link #activeLoggerFloor} from here on, reactively, until reset or
     * superseded by a fixed {@link #setHandlerLevel}. The initial level is
     * resolved immediately (AUTO-1), exactly as a later {@link
     * #recomputeAuto} tick would.
     */
    @Override
    public Optional<HandlerLevelOverride> setHandlerAuto(HandlerRef ref, SetHandlerLevelOptions options) {
        Objects.requireNonNull(ref, "ref");
        SetHandlerLevelOptions opts = options == null ? SetHandlerLevelOptions.defaults() : options;

        if (!adapter.hasHandlerLevels()) {
            return Optional.empty(); // doc/specs/handler-floor-control.md "Logback / none" -- same documented no-op
        }
        refuseUnstableRef(ref);
        checkSetHandlerAutoPermitted(opts);

        Optional<Level> explicit = activeLoggerFloor.lowestActive();
        Instant now = Instant.now();
        Instant expiresAt = opts.tier() == PersistenceTier.FOR ? MonotonicExpiry.expiresAt(now, opts.expiresIn()) : null;

        if (isGroupRef(ref)) {
            Optional<Level> tracked = applyAutoToGroup(ref, explicit, source(), opts.reason());
            if (tracked.isEmpty()) {
                return Optional.empty(); // no real handler resolved anything to track -- nothing to activate
            }
            HandlerLevelOverride override = new HandlerLevelOverride(
                    ref, tracked.get(), HandlerLevelMode.AUTO, opts.reason(), now, source(),
                    opts.tier(), expiresAt);
            return Optional.of(trackAutoOverride(override));
        }

        Optional<Level> target = applyAutoTarget(ref, explicit, auditSource(opts), opts.reason(), origin(opts));
        if (target.isEmpty()) {
            return Optional.empty(); // no active floor and no baseline to fall back to -- nothing to track
        }
        HandlerLevelOverride override = new HandlerLevelOverride(ref, target.get(), HandlerLevelMode.AUTO,
                opts.reason(), now, source(), opts.tier(), expiresAt, null, recipeId(opts));
        return Optional.of(trackAutoOverride(override));
    }

    /**
     * {@code setHandlerAuto}'s capability pre-flight (AUTO-4): activation
     * always needs {@code handler.lower}, direction-independent -- the same
     * simplification {@link #resetHandler} already makes for reverting to
     * baseline, since AUTO's entire purpose is letting the floor drop to
     * follow a raised logger. Every later reactive {@link #recomputeAuto}
     * checks nothing further, in either direction (doc/specs/
     * handler-floor-control.md "AUTO handler level", "Capability").
     */
    public void checkSetHandlerAutoPermitted(SetHandlerLevelOptions options) {
        if (!adapter.hasHandlerLevels()) {
            return;
        }
        SetHandlerLevelOptions opts = options == null ? SetHandlerLevelOptions.defaults() : options;
        requireCapability(Capability.HANDLER_LOWER);
        if (opts.tier() != PersistenceTier.SESSION && !policy.isGranted(Capability.PERSIST)) {
            throw new CapabilityDeniedException(Capability.PERSIST);
        }
    }

    private HandlerLevelOverride trackAutoOverride(HandlerLevelOverride override) {
        overrides.put(override);
        if (override.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.saveHandler(override));
        } else {
            safePersist(() -> stateStore.removeHandler(override.handlerRef()));
        }
        return override;
    }

    /**
     * Recomputes every {@code AUTO} override this context tracks against
     * {@link #activeLoggerFloor}'s current answer — the reactive seam
     * (doc/specs/handler-floor-control.md "AUTO handler level", "Recompute
     * trigger") that {@link LevelControlService}'s {@link
     * LoggerOverrideChangeListener} drives on every {@code setLogger} /
     * {@code resetLevel} / {@code resetAll} / expiry, and that each
     * container's {@code installContext} / {@link
     * AggregateLevelControl#addContext} drives once after resume /
     * redeploy rebroadcast (AUTO-5). A tick that finds nothing to change
     * mutates nothing and writes no audit record — a quiet system produces
     * no noise, same bar {@link #verifyAndReapply} already holds itself to.
     */
    public void recomputeAuto() {
        if (!adapter.hasHandlerLevels()) {
            return;
        }
        // Cheap short-circuit before touching activeLoggerFloor at all: that
        // supplier does its own defensive-copy-and-reduce over the logger
        // OverrideRegistry (a bigger, busier map than this one), and every
        // setLogger/resetLevel/resetAll/sweep-with-reverts calls this
        // unconditionally whether or not AUTO is even in use.
        reconcileFollowers(); // a follower whose logger changes all ended goes first (doc/specs/default-handlers-follow.md)
        Map<HandlerRef, HandlerLevelOverride> tracked = overrides.all();
        boolean anyOperatorAuto = tracked.values().stream().anyMatch(o -> o.mode() == HandlerLevelMode.AUTO);
        if (!anyOperatorAuto && !hasVendorAuto()) {
            return;
        }
        Optional<Level> explicit = activeLoggerFloor.lowestActive();
        for (Map.Entry<HandlerRef, HandlerLevelOverride> entry : tracked.entrySet()) {
            if (entry.getValue().mode() == HandlerLevelMode.AUTO) {
                recomputeOne(entry.getKey(), entry.getValue(), explicit);
            }
        }
        recomputeVendorAuto(explicit);
    }

    // --- The default handlers follow set logger (doc/specs/default-handlers-follow.md) ---------------

    /** The audit source of a follower ending with the logger changes it followed. */
    static final String FOLLOW_AUDIT_SOURCE = "follow";

    /**
     * {@link HandlerFollowing#follow}: after an operator's {@code set logger} applied {@code
     * changed}, each {@code DEFAULT_HANDLERS} member on a changed logger's path that would drop its
     * records follows the change ("Which handlers follow", H2-H5). A member with no override gets a
     * follower ({@code AUTO}, tagged with the loggers); one with the operator's override, which lets
     * the records through but ends sooner, is tagged to carry on following when it ends; one whose
     * override lets them through for at least as long, or blocks them, is left alone. Every
     * follower or tag already tied to a changed logger lets go of it first: this change replaces
     * that one.
     */
    public HandlerFollowing.Outcome follow(List<LevelOverride> changed, boolean follow) {
        if (!adapter.hasHandlerLevels() || changed.isEmpty()) {
            return HandlerFollowing.Outcome.NONE;
        }
        Set<String> changedNames = new LinkedHashSet<>();
        changed.forEach(change -> changedNames.add(change.loggerName()));
        Map<String, LevelOverride> active = activeLoggerChanges();

        Map<HandlerRef, Set<String>> toFollow = new LinkedHashMap<>();
        Map<HandlerRef, Set<String>> toCarryOn = new LinkedHashMap<>();
        if (follow) {
            List<HandlerRef> defaults = membersOf(HandlerRef.DEFAULT_HANDLERS);
            for (LevelOverride change : changed) {
                for (HandlerRef handler : adapter.handlersOnPath(change.loggerName())) {
                    if (defaults.contains(handler)) {
                        classify(handler, change, toFollow, toCarryOn);
                    }
                }
            }
        }

        String denied = null;
        if (!toFollow.isEmpty() || !toCarryOn.isEmpty()) {
            denied = deniedToFollow(changed);
            if (denied != null) {
                toFollow.clear();
                toCarryOn.clear();
            }
        }

        // This change replaces each earlier one on the same loggers: let go of them first. Under a
        // denial nothing is changed (no persist capability to touch the stored follower); --keep-handlers
        // does let go (spec: setting the same logger again replaces its tie).
        for (HandlerLevelOverride tied : denied == null ? List.copyOf(overrides.all().values()) : List.<HandlerLevelOverride>of()) {
            if (tied.follows().stream().anyMatch(changedNames::contains)
                    || tied.thenFollows().stream().anyMatch(changedNames::contains)) {
                Set<String> follows = new TreeSet<>(tied.follows());
                follows.removeAll(changedNames);
                Set<String> thenFollows = new TreeSet<>(tied.thenFollows());
                thenFollows.removeAll(changedNames);
                if (!tied.isFollower() || !toFollow.containsKey(tied.handlerRef())) {
                    relink(tied, follows, thenFollows, active); // else re-tied just below, with no revert between
                }
            }
        }

        List<FollowedHandler> following = new ArrayList<>();
        for (Map.Entry<HandlerRef, Set<String>> entry : toFollow.entrySet()) {
            Set<String> loggers = new TreeSet<>(entry.getValue());
            Optional<HandlerLevelOverride> earlier = overrides.get(entry.getKey()).filter(HandlerLevelOverride::isFollower);
            if (earlier.isPresent()) { // it keeps following the other changes it followed
                Set<String> others = new TreeSet<>(earlier.get().follows());
                others.removeAll(changedNames);
                loggers.addAll(stillFollowed(entry.getKey(), others, active));
            }
            Level previous = adapter.handlerLevel(entry.getKey()).orElse(null);
            upsertFollower(entry.getKey(), loggers, active).ifPresent(follower -> following.add(
                    new FollowedHandler(follower.handlerRef(), previous, follower.level(), follower.follows(), false,
                            null, null)));
        }
        for (Map.Entry<HandlerRef, Set<String>> entry : toCarryOn.entrySet()) {
            Optional<HandlerLevelOverride> own = overrides.get(entry.getKey());
            if (own.isEmpty()) {
                continue;
            }
            Set<String> thenFollows = new TreeSet<>(own.get().thenFollows());
            thenFollows.addAll(entry.getValue());
            HandlerLevelOverride tagged = own.get().withThenFollows(thenFollows);
            replaceTracked(own.get(), tagged);
            Level now = adapter.handlerLevel(entry.getKey()).orElse(tagged.level());
            following.add(new FollowedHandler(entry.getKey(), now, now, tagged.thenFollows(), true, tagged.tier(),
                    tagged.expiresAt()));
        }
        return new HandlerFollowing.Outcome(following, denied);
    }

    /**
     * Sorts one default handler on {@code change}'s path (H5): blocking with no override of its own
     * follows; one the operator's own override lets the records through for less long carries on
     * (or, for a group override, follows now -- a member-level follower can't leave the group's
     * override "as it is" for its other members); anything else stays as it is.
     */
    private void classify(HandlerRef handler, LevelOverride change, Map<HandlerRef, Set<String>> toFollow,
            Map<HandlerRef, Set<String>> toCarryOn) {
        Optional<Level> current = adapter.handlerLevel(handler);
        boolean blocks = current.isPresent() && current.get().compareTo(change.level()) > 0;
        Optional<HandlerLevelOverride> own = overrides.get(handler);
        if (own.isPresent() && !own.get().isFollower()) {
            if (!blocks && !outlasts(own.get(), change)) {
                toCarryOn.computeIfAbsent(handler, h -> new TreeSet<>()).add(change.loggerName());
            }
            return; // a blocking override was set on purpose: the warning stays
        }
        Optional<HandlerLevelOverride> group = own.isPresent() ? Optional.empty() : coveringGroupOverride(handler);
        if (group.isPresent()) {
            if (!blocks && !outlasts(group.get(), change)) {
                toFollow.computeIfAbsent(handler, h -> new TreeSet<>()).add(change.loggerName());
            }
            return;
        }
        // A follower already: this change joins it only if the handler's own level, which the follower
        // lowered, would still drop the records -- a quieter change lets it go instead.
        boolean followerBlocked = own.isPresent() && baselines.isCaptured(handler)
                && baselines.get(handler).map(base -> base.compareTo(change.level()) > 0).orElse(false);
        if (blocks || followerBlocked) {
            toFollow.computeIfAbsent(handler, h -> new TreeSet<>()).add(change.loggerName());
        }
    }

    /** H7: following lowers a handler, and lasts as long as the change does. */
    private String deniedToFollow(List<LevelOverride> changed) {
        if (!HandlerFollowing.enabled()) {
            return HandlerFollowing.DISABLED_BY;
        }
        if (!policy.isGranted(Capability.HANDLER_LOWER)) {
            return Capability.HANDLER_LOWER.name();
        }
        boolean outlivesSession = changed.stream().anyMatch(change -> change.tier() != PersistenceTier.SESSION);
        if (outlivesSession && !policy.isGranted(Capability.PERSIST)) {
            return Capability.PERSIST.name();
        }
        return null;
    }

    /** Whether {@code override} lasts at least as long as {@code change}: sticky, then session, then the later deadline. */
    static boolean outlasts(HandlerLevelOverride override, LevelOverride change) {
        int own = lifetimeRank(override.tier());
        int theirs = lifetimeRank(change.tier());
        if (own != theirs) {
            return own > theirs;
        }
        return override.tier() != PersistenceTier.FOR || !override.expiresAt().isBefore(change.expiresAt());
    }

    private static int lifetimeRank(PersistenceTier tier) {
        return switch (tier) {
            case FOR -> 0;
            case SESSION -> 1;
            case STICKY -> 2;
        };
    }

    /** This context's active logger overrides, by name. */
    private Map<String, LevelOverride> activeLoggerChanges() {
        Map<String, LevelOverride> byName = new HashMap<>();
        for (LevelOverride override : activeLoggerFloor.active()) {
            byName.put(override.loggerName(), override);
        }
        return byName;
    }

    /**
     * The loggers in {@code loggers} whose change {@code handler} still has a reason to follow: an
     * active override more verbose than the handler's own level. A change replaced by a quieter
     * one, reset or expired is no longer followed (H4).
     */
    private Set<String> stillFollowed(HandlerRef handler, Collection<String> loggers,
            Map<String, LevelOverride> active) {
        Optional<Level> own;
        try {
            own = baselines.isCaptured(handler) ? baselines.get(handler) : Optional.empty();
        } catch (IllegalStateException neverCaptured) {
            own = Optional.empty();
        }
        Set<String> live = new TreeSet<>();
        for (String logger : loggers) {
            LevelOverride change = active.get(logger);
            if (change != null && (own.isEmpty() || change.level().isMoreVerboseThan(own.get()))) {
                live.add(logger);
            }
        }
        return live;
    }

    /**
     * Ties {@code handler} to {@code loggers}' changes as a follower: created ({@code AUTO}, audited
     * with origin {@code follows <loggers>}) or brought up to date -- its tier and deadline the
     * longest of the changes' (H4). Empty if {@code AUTO} has nothing to resolve the handler to.
     */
    private Optional<HandlerLevelOverride> upsertFollower(HandlerRef handler, Set<String> loggers,
            Map<String, LevelOverride> active) {
        PersistenceTier tier = PersistenceTier.FOR;
        Instant expiresAt = null;
        for (String logger : loggers) {
            LevelOverride change = active.get(logger);
            if (change == null) {
                continue;
            }
            if (lifetimeRank(change.tier()) > lifetimeRank(tier)) {
                tier = change.tier();
                expiresAt = null;
            } else if (tier == PersistenceTier.FOR && change.tier() == PersistenceTier.FOR
                    && (expiresAt == null || change.expiresAt().isAfter(expiresAt))) {
                expiresAt = change.expiresAt();
            }
        }
        if (tier == PersistenceTier.FOR && expiresAt == null) {
            return Optional.empty(); // none of them is active any more
        }
        Optional<HandlerLevelOverride> existing = overrides.get(handler);
        if (existing.isPresent() && existing.get().isFollower()) {
            HandlerLevelOverride current = existing.get();
            HandlerLevelOverride updated = new HandlerLevelOverride(handler, current.level(), HandlerLevelMode.AUTO,
                    null, current.appliedAt(), current.source(), tier, expiresAt, current.stateId(), null,
                    List.copyOf(loggers), List.of());
            if (!updated.equals(current)) {
                replaceTracked(current, updated);
            }
            return Optional.of(updated);
        }
        String origin = "follows " + String.join(", ", loggers);
        Optional<Level> target = applyAutoTarget(handler, activeLoggerFloor.lowestActive(), source(), null, origin);
        if (target.isEmpty()) {
            return Optional.empty();
        }
        pendingResume.remove(handler);
        HandlerLevelOverride follower = new HandlerLevelOverride(handler, target.get(), HandlerLevelMode.AUTO, null,
                Instant.now(), source(), tier, expiresAt, null, null, List.copyOf(loggers), List.of());
        existing.ifPresent(replaced -> overrides.removeIfCurrent(handler, replaced));
        return Optional.of(trackAutoOverride(follower));
    }

    /**
     * Brings {@code tied}'s ties to logger changes down to the ones still {@linkplain #stillFollowed
     * followed}: a follower left with none ends, the handler back on its own level, audited; an
     * operator's override just keeps the ones it carries on following.
     */
    private void relink(HandlerLevelOverride tied, Set<String> follows, Set<String> thenFollows,
            Map<String, LevelOverride> active) {
        HandlerRef handler = tied.handlerRef();
        if (tied.isFollower()) {
            Set<String> live = stillFollowed(handler, follows, active);
            if (live.isEmpty()) {
                if (applyReset(handler, tied, FOLLOW_AUDIT_SOURCE)) {
                    safePersist(() -> stateStore.removeHandler(handler));
                }
            } else if (!live.equals(new TreeSet<>(tied.follows()))) {
                upsertFollower(handler, live, active);
            }
            return;
        }
        Set<String> live = stillFollowed(handler, thenFollows, active);
        if (!live.equals(new TreeSet<>(tied.thenFollows()))) {
            replaceTracked(tied, tied.withThenFollows(live));
        }
    }

    /**
     * Part of {@link #recomputeAuto}: every follower and carry-on tag lets go of the logger changes
     * that ended (expired, reset, or replaced with one that no longer needs it), and a follower left
     * with none ends with them -- "expire at the same time" (H4).
     */
    private void reconcileFollowers() {
        Map<String, LevelOverride> active = null;
        for (HandlerLevelOverride tied : List.copyOf(overrides.all().values())) {
            if (!tied.isFollower() && tied.thenFollows().isEmpty()) {
                continue;
            }
            if (active == null) {
                active = activeLoggerChanges();
            }
            relink(tied, new TreeSet<>(tied.follows()), new TreeSet<>(tied.thenFollows()), active);
        }
    }

    /**
     * The expiry sweep's turn for an operator override that carries on following (H5): when it ends
     * while a change it was tagged with is still active, a follower takes its place instead of the
     * handler going back to its own level half-way through. Empty if none of those changes is
     * still followed, and the override reverts as any other does.
     */
    private Optional<HandlerLevelOverride> carryOn(HandlerLevelOverride expiring) {
        if (expiring.thenFollows().isEmpty()) {
            return Optional.empty();
        }
        Map<String, LevelOverride> active = activeLoggerChanges();
        Set<String> live = stillFollowed(expiring.handlerRef(), expiring.thenFollows(), active);
        if (live.isEmpty()) {
            return Optional.empty();
        }
        return upsertFollower(expiring.handlerRef(), live, active);
    }

    /** Swaps {@code current} for {@code replacement} in the registry and state file, unaudited: the same change, re-tied. */
    private void replaceTracked(HandlerLevelOverride current, HandlerLevelOverride replacement) {
        if (!overrides.removeIfCurrent(current.handlerRef(), current)) {
            return; // changed under us -- whatever replaced it wins
        }
        overrides.put(replacement);
        if (replacement.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.saveHandler(replacement));
        } else if (current.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.removeHandler(replacement.handlerRef()));
        }
    }

    /** Vendor-defaulted handlers that haven't resolved since install -- {@code doctor}'s informational finding (Decision M7). */
    public List<HandlerRef> pendingVendorHandlers() {
        return baselines.activeVendorDefaults().stream().map(VendorDefaults.HandlerDefault::ref)
                .filter(pendingVendor::contains).toList();
    }

    private boolean hasVendorAuto() {
        return baselines.activeVendorDefaults().stream().anyMatch(d -> d.mode() == HandlerLevelMode.AUTO);
    }

    /**
     * A vendor {@code AUTO} handler's baseline is AUTO tracking (doc/specs/vendor-defaults.md
     * "Handlers", Decision M3): wherever no operator override covers it, it tracks {@code
     * explicit} exactly as an {@code AUTO} override would, falling back to its native level.
     */
    private void recomputeVendorAuto(Optional<Level> explicit) {
        for (VendorDefaults.HandlerDefault vendor : baselines.activeVendorDefaults()) {
            if (vendor.mode() != HandlerLevelMode.AUTO || pendingVendor.contains(vendor.ref())
                    || coveredByOverride(vendor.ref())) {
                continue;
            }
            applyAutoTarget(vendor.ref(), explicit, "auto-recompute", vendor.reason());
        }
    }

    /** {@link #recomputeVendorAuto} against the current floor -- after a reset hands a handler back to the vendor layer. */
    private void recomputeVendorAutoNow() {
        if (adapter.hasHandlerLevels() && hasVendorAuto()) {
            recomputeVendorAuto(activeLoggerFloor.lowestActive());
        }
    }

    /**
     * Whether an operator override currently decides {@code ref}'s level -- its own, or a group
     * override ({@code ALL_HANDLERS}, {@code DEFAULT_HANDLERS}) it is a member of. The vendor
     * layer only acts where this is {@code false}.
     */
    private boolean coveredByOverride(HandlerRef ref) {
        if (overrides.get(ref).isPresent()) {
            return true;
        }
        for (HandlerRef group : List.of(HandlerRef.ALL_HANDLERS, HandlerRef.DEFAULT_HANDLERS)) {
            if (overrides.get(group).isPresent() && membersOf(group).contains(ref)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Applies the vendor defaults file's handler levels -- doc/specs/vendor-defaults.md
     * "Handlers". Runs once, at composition-root install time, before {@link
     * #resumeFromStateStore}. A handler that doesn't resolve yet is remembered and retried by
     * every {@link #verifyAndReapply} tick until it does. No capability check
     * (vendor-config-epic.md Decision #11).
     */
    public void applyVendorDefaults(Instant now) {
        if (!adapter.hasHandlerLevels()) {
            return; // doc/specs/handler-floor-control.md "Logback / none" -- nothing to set
        }
        for (VendorDefaults.HandlerDefault vendor : baselines.vendorDefaults()) {
            if (!tryApplyVendor(vendor, now)) {
                pendingVendor.add(vendor.ref());
            }
        }
    }

    /**
     * Retries only the vendor handlers still pending, outside the verification sweep -- doc/specs/
     * wildfly-early-handler-names.md E5: a container whose handler names arrive seconds into the
     * boot calls this about once a second until nothing is pending, so a vendor level doesn't wait
     * for the sweep's first tick. Cheap when nothing is pending. Never throws.
     *
     * @return whether some vendor handler is still pending afterwards
     */
    public boolean retryPendingVendorHandlers(Instant now) {
        try {
            if (adapter.hasHandlerLevels() && !pendingVendor.isEmpty()) {
                for (VendorDefaults.HandlerDefault vendor : baselines.activeVendorDefaults()) {
                    if (pendingVendor.contains(vendor.ref()) && tryApplyVendor(vendor, now)) {
                        pendingVendor.remove(vendor.ref());
                    }
                }
            }
        } catch (RuntimeException e) {
            Diagnostics.warn("retrying the pending vendor handlers failed, will retry: " + e);
        }
        return !pendingVendorHandlers().isEmpty();
    }

    /**
     * @return {@code true} if {@code vendor}'s handler resolved and its default is now in effect
     *         (or an override already covers it); {@code false} if it doesn't resolve yet
     */
    private boolean tryApplyVendor(VendorDefaults.HandlerDefault vendor, Instant now) {
        HandlerRef ref = vendor.ref();
        if (coveredByOverride(ref)) {
            return true;
        }
        try {
            // Native first, so the handler's own level is never read back as the vendor's.
            Optional<Level> nativeLevel = baselines.captureIfAbsent(ref, adapter);
            if (nativeLevel.isEmpty()) {
                return false;
            }
            if (adapter.isUnstableRef(ref)) { // after the capture resolved it: a cache read, no second walk
                return false; // a token in a vendor file names this run's handler by chance, not by design (issue #417)
            }
            if (vendor.mode() == HandlerLevelMode.AUTO) {
                // Not audited: the load's one record covers it, as for a fixed level (quieter-output.md Q1).
                applyAutoTarget(ref, activeLoggerFloor.lowestActive(), null, vendor.reason());
                return true;
            }
            Optional<Level> current = adapter.handlerLevel(ref);
            if (current.isPresent() && current.get() == vendor.level()) {
                return true;
            }
            adapter.setHandlerLevel(ref, vendor.level()); // audited once per load (quieter-output.md Q1)
            return true;
        } catch (UnknownHandlerException e) {
            return false;
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to apply the vendor default for handler '" + ref
                    + "', will retry: " + e);
            return false;
        }
    }

    /**
     * The verification sweep's vendor half: applies any pending vendor handler that resolves now,
     * and re-applies a fixed vendor level that drifted on a handler no override covers. {@code
     * AUTO} vendor handlers are re-asserted by {@link #recomputeVendorAuto}.
     */
    private int verifyVendorLayer(Instant now) {
        if (!adapter.hasHandlerLevels()) {
            return 0;
        }
        int reapplied = 0;
        for (VendorDefaults.HandlerDefault vendor : baselines.activeVendorDefaults()) {
            HandlerRef ref = vendor.ref();
            if (pendingVendor.contains(ref)) {
                if (tryApplyVendor(vendor, now)) {
                    pendingVendor.remove(ref);
                    reapplied++;
                }
                continue;
            }
            if (vendor.mode() == HandlerLevelMode.AUTO || coveredByOverride(ref)) {
                continue;
            }
            Optional<Level> current;
            try {
                current = adapter.handlerLevel(ref);
            } catch (RuntimeException e) {
                continue; // gone for now -- try again next tick
            }
            if (current.isEmpty() || current.get() == vendor.level()) {
                continue;
            }
            try {
                adapter.setHandlerLevel(ref, vendor.level());
            } catch (RuntimeException e) {
                continue;
            }
            if (coveredByOverride(ref)) {
                continue; // an override arrived meanwhile -- the override half re-asserts it
            }
            if (baselines.isResetToNative(ref)) {
                // A concurrent reset --to-native won between our check and our write -- undo, since
                // nothing else re-asserts a handler reset to native.
                trySetHandlerLevel(ref, baselines.get(ref).orElse(null), "undo");
                continue;
            }
            audit(new AuditRecord(now, principal, "verification-sweep", ref.value(),
                    current.get().toString(), vendor.level().toString(), vendor.reason(),
                    AuditRecord.Action.MUTATION));
            reapplied++;
        }
        if (hasVendorAuto()) {
            recomputeVendorAuto(activeLoggerFloor.lowestActive());
        }
        return reapplied;
    }

    /**
     * Recomputes one tracked {@code AUTO} override. Races a concurrent
     * {@code setHandlerLevel}/{@code resetHandler}/another {@code
     * recomputeAuto} tick on both ends: skipped outright if {@code current}
     * (the caller's own point-in-time snapshot) has already been superseded
     * before this call even starts, and -- since {@link #applyAutoTarget}/
     * {@link #applyAutoToGroup} mutate the adapter and write an audit record
     * as one step, before the registry can be re-checked -- <em>undone</em>
     * if the race is lost between starting and finishing, so the adapter
     * never ends up disagreeing with whatever won. This is exactly {@link
     * #verifyAndReapply}'s own "undo a re-apply that did not stick"
     * discipline, reused here for the same reason.
     */
    private void recomputeOne(HandlerRef ref, HandlerLevelOverride current, Optional<Level> explicit) {
        if (!overrides.get(ref).map(current::equals).orElse(false)) {
            return; // already superseded before this tick started
        }

        Optional<Level> resolved = isGroupRef(ref)
                ? applyAutoToGroup(ref, explicit, "auto-recompute", current.reason())
                : applyAutoTarget(ref, explicit, "auto-recompute", current.reason());
        Level tracked = resolved.orElse(current.level()); // nothing resolvable this tick -- keep displaying the last known value
        if (tracked == current.level()) {
            return; // nothing moved -- registry entry stays exactly as it was
        }
        // A recompute follows the logger floor; it isn't a change by hand, so a recipe's tag stays (recipes.md #7).
        HandlerLevelOverride updated = new HandlerLevelOverride(ref, tracked, HandlerLevelMode.AUTO,
                current.reason(), current.appliedAt(), current.source(), current.tier(), current.expiresAt(), null,
                current.recipe(), current.follows(), current.thenFollows());

        Optional<HandlerLevelOverride> afterApply = overrides.get(ref);
        if (!afterApply.map(current::equals).orElse(false)) {
            // Lost the race while applying -- undo rather than leave the
            // adapter disagreeing with whatever won; no audit for an apply
            // that did not stick, same as verifyAndReapply's own undo.
            if (afterApply.isPresent()) {
                HandlerOverrideApplier.apply(afterApply.get(), adapter, this::governedMembersOf);
            } else if (isGroupRef(ref)) {
                restoreGroupToBaselinesSilently(ref);
            } else {
                trySetHandlerLevel(ref, handBackLevel(ref), "undo");
            }
            return;
        }

        overrides.put(updated);
        if (updated.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.saveHandler(updated));
        }
    }

    /**
     * Resolves and, if needed, applies {@code ref}'s AUTO target: {@code
     * explicitTarget} if present, else {@code ref}'s own captured baseline.
     * A no-op (no adapter call, no audit) when {@code ref} is already at
     * that level. Empty means neither an explicit target nor a captured
     * baseline exists -- nothing to set.
     */
    private Optional<Level> applyAutoTarget(HandlerRef ref, Optional<Level> explicitTarget, String auditSource,
            String reason) {
        return applyAutoTarget(ref, explicitTarget, auditSource, reason, null);
    }

    /**
     * @param auditSource the audit record's source, or {@code null} to set the level unaudited
     * @param origin the audit record's origin (doc/specs/recipes.md B5), or {@code null}
     */
    private Optional<Level> applyAutoTarget(HandlerRef ref, Optional<Level> explicitTarget, String auditSource,
            String reason, String origin) {
        baselines.captureIfAbsent(ref, adapter);
        Optional<Level> target = explicitTarget.isPresent() ? explicitTarget
                : baselines.isCaptured(ref) ? baselines.get(ref) : Optional.empty();
        if (target.isEmpty()) {
            return Optional.empty();
        }
        Optional<Level> current = adapter.handlerLevel(ref);
        if (current.isPresent() && current.get() == target.get()) {
            return target; // already there
        }
        String previousValue = current.map(Level::toString).orElse("<none>");
        try {
            adapter.setHandlerLevel(ref, target.get());
        } catch (RuntimeException e) {
            Diagnostics.warn("AUTO: failed to set handler '" + ref
                    + "', leaving it unchanged: " + e);
            return Optional.empty();
        }
        if (auditSource != null) {
            audit(new AuditRecord(Instant.now(), principal, auditSource, ref.value(), previousValue,
                    target.get().toString(), reason, AuditRecord.Action.MUTATION, origin));
        }
        return target;
    }

    /**
     * {@code applyAutoTarget}'s {@code ALL_HANDLERS} counterpart: every real
     * handler no more specific override covers ({@link #governedMembersOf}) is moved
     * to {@code explicitTarget} when present, or its own captured baseline
     * otherwise -- reals can genuinely disagree in the baseline case, same
     * as a {@code FIXED} {@code ALL_HANDLERS} reset already allows.
     *
     * <p><strong>Not the same carve-out {@link #applyAndRecordGroupMutation}
     * makes</strong> for a real with its own individual override -- that
     * method (an explicit, one-shot "set everything to X" command)
     * overwrites such a real and then drops its now-stale individual
     * override; this method (a passive, ambient recompute) leaves it alone
     * entirely, deliberately not clobbering an override the operator set on
     * purpose. The two {@code ALL_HANDLERS} paths differ here by design, not
     * by omission -- see {@code allHandlersAuto_fansOutAndSkipsARealHandlerWithItsOwnOverride}
     * for the behavior this locks in.
     *
     * @return the level to display for the group's single tracked-override
     *         row: {@code explicitTarget} when present (every real really is
     *         at that one value); otherwise the <em>strictest</em> (least
     *         verbose) among the reals' own baselines -- a display-only
     *         summary for the one case where there is no single true value,
     *         the same "no invented aggregate level" gap {@code FIXED}
     *         {@code ALL_HANDLERS} already lives with (doc/specs/
     *         handler-floor-control.md "Semantics to pin down", Decision #5).
     *         Empty if no real handler resolved anything at all (every real
     *         individually overridden, or none known yet) -- never a
     *         fabricated placeholder value.
     */
    private Optional<Level> applyAutoToGroup(HandlerRef groupRef, Optional<Level> explicitTarget, String auditSource,
            String reason) {
        Level summary = null;
        for (HandlerRef real : governedMembersOf(groupRef)) { // a more specific override wins -- see the javadoc above
            Optional<Level> applied = applyAutoTarget(real, explicitTarget, auditSource, reason);
            if (applied.isEmpty()) {
                continue;
            }
            summary = (summary == null || applied.get().compareTo(summary) > 0) ? applied.get() : summary;
        }
        return Optional.ofNullable(summary);
    }

    @Override
    public HandlerResetOutcome resetHandler(HandlerRef ref, boolean includeSticky) {
        return resetHandler(ref, includeSticky, false);
    }

    /**
     * doc/specs/reset-to-native.md: a plain reset lands on the baseline, clearing a reset to
     * native along with any override; {@code toNative} lands a vendor-named handler on its native
     * level instead, until restart. On a group ref the vendor-layer change applies to each member.
     */
    @Override
    public HandlerResetOutcome resetHandler(HandlerRef ref, boolean includeSticky, boolean toNative) {
        Objects.requireNonNull(ref, "ref");
        Optional<HandlerLevelOverride> existing = overrides.get(ref);
        List<HandlerRef> layerTargets = layerTargets(ref);
        if (existing.isEmpty() && !vendorLayerWouldChange(layerTargets, toNative)) {
            return HandlerResetOutcome.nothingReset(); // no-op, not an error -- matches resetLogger
        }
        if (existing.isPresent() && existing.get().tier() == PersistenceTier.STICKY && !includeSticky) {
            // Decision #1 (doc/specs/reset-command-surface.md): a single
            // named target refuses outright -- same reasoning and same
            // exception type as LevelControlService.resetLogger's exact-name
            // case, checked ahead of the capability check below.
            throw rejectSticky(ref);
        }
        // Simplification for this slice, matching LevelControlService.resetLogger:
        // every reset requires HANDLER_LOWER, regardless of whether reverting
        // to baseline happens to raise or lower this particular handler.
        requireCapability(Capability.HANDLER_LOWER);
        ResetStep step = resetOne(ref, layerTargets, existing.orElse(null), toNative);
        if (step.overrideRemoved()) {
            safePersist(() -> stateStore.removeHandler(ref));
        }
        recomputeVendorAutoNow(); // a vendor AUTO handler handed back to the vendor layer resumes tracking
        return new HandlerResetOutcome(List.of(ref), List.of());
    }

    @Override
    public HandlerResetOutcome resetAllHandlers(boolean includeSticky) {
        return resetAllHandlers(includeSticky, false);
    }

    /**
     * Reverts every active handler override — the {@link
     * LevelControlService#resetAllLoggers} counterpart for handlers, called
     * by {@link AggregateLevelControl#resetAllHandlers} for {@code logctl
     * reset handlers} (doc/specs/reset-command-surface.md) -- and makes every
     * vendor-layer change a reset would (doc/specs/reset-to-native.md). A
     * {@code STICKY} entry is left alone and reported rather than refused,
     * same as {@link LevelControlService#resetAllLoggers}'s bulk-target
     * reasoning (Decision #1 -- a bulk reset names a set, however large, not
     * one specific thing).
     */
    @Override
    public HandlerResetOutcome resetAllHandlers(boolean includeSticky, boolean toNative) {
        // Unconditional capability check up front, matching this method's
        // pre-existing convention (unlike LevelControlService.resetLogger's
        // pattern branch, which checks lazily).
        requireCapability(Capability.HANDLER_LOWER);
        Set<HandlerRef> candidates = new LinkedHashSet<>(overrides.all().keySet());
        if (toNative) {
            baselines.activeVendorDefaults().forEach(vendor -> candidates.add(vendor.ref()));
        } else {
            candidates.addAll(baselines.resetToNativeRefs());
        }
        List<HandlerRef> reverted = new ArrayList<>();
        List<HandlerRef> skippedSticky = new ArrayList<>();
        List<HandlerRef> removedOverrides = new ArrayList<>();
        for (HandlerRef ref : candidates) {
            Optional<HandlerLevelOverride> current = overrides.get(ref);
            List<HandlerRef> layerTargets = layerTargets(ref);
            if (current.isEmpty() && !vendorLayerWouldChange(layerTargets, toNative)) {
                continue; // nothing left to do -- e.g. a group reset above already covered it
            }
            if (current.isPresent() && current.get().tier() == PersistenceTier.STICKY && !includeSticky) {
                skippedSticky.add(ref);
                continue;
            }
            ResetStep step = resetOne(ref, layerTargets, current.orElse(null), toNative);
            if (step.changed()) {
                reverted.add(ref);
            }
            if (step.overrideRemoved()) {
                removedOverrides.add(ref);
            }
        }
        if (!removedOverrides.isEmpty()) {
            safePersist(() -> stateStore.removeAllHandlers(removedOverrides)); // one rewrite, not one per handler (issue #17)
        }
        if (!reverted.isEmpty()) {
            recomputeVendorAutoNow();
        }
        return new HandlerResetOutcome(reverted, skippedSticky);
    }

    /**
     * {@code logctl reset default-handler [--to-native]}: clears the explicit membership, as
     * {@code setDefaultHandlerMembers(List.of())} always has, and with {@code toNative} ignores
     * the vendor defaults file's list until restart; a plain reset puts that list back
     * (doc/specs/reset-to-native.md).
     */
    @Override
    public List<HandlerRef> resetDefaultHandlerMembers(boolean toNative) {
        if (!adapter.hasHandlerLevels()) {
            return List.of(); // doc/specs/handler-floor-control.md "Logback / none" -- same documented no-op
        }
        if (!policy.isGranted(Capability.PERSIST)) {
            throw new CapabilityDeniedException(Capability.PERSIST);
        }
        String previousValue = describeMembers(defaultHandlerGroup.explicit());
        List<HandlerRef> membersBefore = membersOf(HandlerRef.DEFAULT_HANDLERS);
        boolean layerChanged = toNative
                ? defaultHandlerGroup.markResetToNative()
                : defaultHandlerGroup.clearResetToNative();
        defaultHandlerGroup.clearExplicit();
        safePersist(stateStore::removeDefaultHandlerMembers);
        String newValue = defaultHandlerGroup.vendorMembersInEffect(adapter) ? "<vendor-defaults>" : "<rule-derived>";
        audit(new AuditRecord(Instant.now(), principal, source(), HandlerRef.DEFAULT_HANDLERS.value(),
                previousValue, newValue, ResetStep.reason(layerChanged, toNative), AuditRecord.Action.MUTATION));
        onDefaultHandlerMembersChanged(membersBefore);
        return membersOf(HandlerRef.DEFAULT_HANDLERS);
    }

    /**
     * After {@code DEFAULT_HANDLERS}' membership changed: an active {@code DEFAULT_HANDLERS}
     * override moves with it -- applied to the new members, and each member that left (and no
     * other override covers) goes back to its baseline -- and AUTO tracking is recomputed, since
     * a tracked group's members changed. Nothing to do when the members didn't change.
     */
    private void onDefaultHandlerMembersChanged(List<HandlerRef> membersBefore) {
        List<HandlerRef> membersAfter = membersOf(HandlerRef.DEFAULT_HANDLERS);
        if (membersAfter.equals(membersBefore)) {
            return;
        }
        Optional<HandlerLevelOverride> groupOverride = overrides.get(HandlerRef.DEFAULT_HANDLERS);
        if (groupOverride.isPresent()) {
            captureBaselineFor(HandlerRef.DEFAULT_HANDLERS); // the new members' own levels, before overriding them
            HandlerOverrideApplier.apply(groupOverride.get(), adapter, this::governedMembersOf);
            for (HandlerRef left : membersBefore) {
                if (!membersAfter.contains(left) && overrides.get(left).isEmpty() && baselines.isCaptured(left)) {
                    trySetHandlerLevel(left, handBackLevel(left), "revert"); // ALL_HANDLERS' level, if active (#135)
                }
            }
        }
        recomputeAuto();
    }

    /** The handlers reset to native in this context -- what {@link AggregateLevelControl#addContext} copies to a newcomer. */
    public List<HandlerRef> resetToNativeHandlerRefs() {
        return baselines.resetToNativeRefs();
    }

    /** Whether the vendor default-handler list is reset to native in this context. */
    public boolean defaultHandlersResetToNative() {
        return defaultHandlerGroup.isResetToNative();
    }

    /**
     * Reset to native in this context what another context in the same aggregate already has --
     * the {@link #adoptOverride} counterpart (doc/specs/reset-to-native.md "Multi-context"). No
     * capability check: it reinstates what an already-authorized reset established.
     */
    public void adoptResetToNative(Collection<HandlerRef> refs, boolean defaultHandlerList) {
        for (HandlerRef ref : refs) {
            if (baselines.markResetToNative(ref) && !coveredByOverride(ref)) {
                applyBaseline(ref, VendorDefaults.RESET_TO_NATIVE_REASON);
            }
        }
        if (defaultHandlerList) {
            List<HandlerRef> membersBefore = membersOf(HandlerRef.DEFAULT_HANDLERS);
            if (defaultHandlerGroup.markResetToNative()) {
                onDefaultHandlerMembersChanged(membersBefore);
            }
        }
    }

    /** How many vendor-named handlers, plus the vendor default-handler list, are reset to native -- the {@code status}/{@code env} count. */
    public int resetToNativeCount() {
        return baselines.resetToNativeRefs().size() + (defaultHandlerGroup.isResetToNative() ? 1 : 0);
    }

    /** The handlers a reset of {@code ref} changes the vendor layer of: its members for a group ref, else itself. */
    private List<HandlerRef> layerTargets(HandlerRef ref) {
        return isGroupRef(ref) ? membersOf(ref) : List.of(ref);
    }

    /** Whether a reset would change the vendor layer of any of {@code layerTargets} -- see {@link #resetOne}. */
    private boolean vendorLayerWouldChange(List<HandlerRef> layerTargets, boolean toNative) {
        for (HandlerRef target : layerTargets) {
            boolean changes = toNative
                    ? baselines.vendorDefault(target).isPresent() && !baselines.isResetToNative(target)
                    : baselines.isResetToNative(target);
            if (changes) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resets one handler ref: first the vendor layer of it (or of each member, for a group ref --
     * doc/specs/reset-to-native.md), then its override, if {@code current} is one, landing on
     * the resulting baseline. With no override, each vendor-layer change no other override covers
     * is applied on its own. Capability and sticky checks are the caller's.
     */
    private ResetStep resetOne(HandlerRef ref, List<HandlerRef> layerTargets, HandlerLevelOverride current,
            boolean toNative) {
        Set<HandlerRef> layerChanged = new LinkedHashSet<>();
        for (HandlerRef target : layerTargets) {
            boolean changed = toNative ? baselines.markResetToNative(target) : baselines.clearResetToNative(target);
            if (changed) {
                layerChanged.add(target);
            }
        }
        String reason = ResetStep.reason(!layerChanged.isEmpty(), toNative);
        // Only a handler whose vendor layer actually switched gets the reason -- a group member the
        // vendor file doesn't name simply returned to its baseline.
        Function<HandlerRef, String> reasonFor = target -> layerChanged.contains(target) ? reason : null;
        if (current != null && applyReset(ref, current, source(), reasonFor)) {
            return new ResetStep(true, true); // the reset landed every target on its (new) baseline
        }
        for (HandlerRef target : layerChanged) {
            if (!coveredByOverride(target)) {
                applyBaseline(target, reason);
            }
        }
        return new ResetStep(!layerChanged.isEmpty(), false);
    }

    /**
     * Sets {@code ref} to its baseline with no override involved -- a vendor-layer change on its
     * own. A handler whose baseline was never captured (a vendor handler that hasn't resolved
     * yet) is left alone: nothing was ever applied to it.
     */
    private void applyBaseline(HandlerRef ref, String reason) {
        Level baseline;
        try {
            baseline = baselines.get(ref).orElse(null);
        } catch (IllegalStateException neverCaptured) {
            return;
        }
        String previousValue = adapter.handlerLevel(ref).map(Level::toString).orElse("<none>");
        if (baseline == null || !trySetHandlerLevel(ref, baseline, "revert")) {
            return;
        }
        audit(new AuditRecord(Instant.now(), principal, source(), ref.value(), previousValue,
                baseline.toString(), reason, AuditRecord.Action.REVERSION));
    }

    /** {@link LevelControlService}'s {@code rejectSticky}, mirrored for a {@link HandlerRef} target. */
    private static IllegalArgumentException rejectSticky(HandlerRef ref) {
        return new IllegalArgumentException(
                "'" + ref.value() + "' is STICKY -- reset refused without --include-sticky.");
    }

    /**
     * Re-applies every currently-tracked handler override to {@code
     * targetAdapter} -- the {@link HandlerOverrideApplier} counterpart to
     * {@link LevelControlService#reapplyActiveOverrides}, called after a
     * WildFly reconfiguration (doc/specs/handler-floor-control.md
     * "Reconfiguration re-application" -- the ref is re-resolved by the
     * adapter itself, since the live handler instance may be new).
     */
    public void reapplyActiveOverrides(LoggingAdapter targetAdapter) {
        // The vendor layer first, where no override covers it -- doc/specs/vendor-defaults.md
        // "Reconfiguration and the verification sweep".
        for (VendorDefaults.HandlerDefault vendor : baselines.activeVendorDefaults()) {
            if (vendor.mode() == HandlerLevelMode.FIXED && !pendingVendor.contains(vendor.ref())
                    && !coveredByOverride(vendor.ref())) {
                try {
                    targetAdapter.setHandlerLevel(vendor.ref(), vendor.level());
                    if (baselines.isResetToNative(vendor.ref())) {
                        // a concurrent reset --to-native won -- put its native level back
                        targetAdapter.setHandlerLevel(vendor.ref(), baselines.nativeLevel(vendor.ref()).orElseThrow());
                    }
                } catch (RuntimeException e) {
                    Diagnostics.warn("failed to re-apply the vendor default for handler '"
                            + vendor.ref() + "', leaving it for the verification sweep: " + e);
                }
            }
        }
        for (HandlerLevelOverride override : overrides.all().values()) {
            HandlerOverrideApplier.apply(override, targetAdapter, this::governedMembersOf);
        }
        recomputeVendorAutoNow();
    }

    /**
     * The composition root's {@link LoggingAdapter#onHandlerRenamed} target
     * (doc/specs/handler-floor-control.md "Resume resilience and
     * baseline-key migration", issue #29): {@code oldRef}'s baseline and
     * override, if either is tracked, move to {@code newRef} rather than
     * staying orphaned once the adapter itself only recognises {@code
     * newRef} as current -- otherwise a baseline captured (via an {@code
     * ALL_HANDLERS} fan-out) before the handler's name resolved would sit
     * under the pre-resolution identity token forever, and a later baseline
     * capture against the now-current friendly ref would wrongly mint a
     * second one by reading back whatever level is active right now.
     */
    public void migrateHandlerRef(HandlerRef oldRef, HandlerRef newRef) {
        baselines.migrateKey(oldRef, newRef);
        overrides.migrateKey(oldRef, newRef);
        if (pendingResume.remove(oldRef)) {
            pendingResume.add(newRef);
        }
        // DEFAULT_HANDLERS' explicit membership needs the same treatment
        // (issue #28) -- otherwise a rename looks identical to the member
        // vanishing, and the next resolution silently prunes a handler the
        // user explicitly chose.
        boolean wasExplicitMember = defaultHandlerGroup.explicit().map(m -> m.contains(oldRef)).orElse(false);
        if (wasExplicitMember) {
            defaultHandlerGroup.migrateMember(oldRef, newRef);
            defaultHandlerGroup.explicit().ifPresent(
                    updated -> safePersist(() -> stateStore.saveDefaultHandlerMembers(toNames(updated))));
        }
    }

    /**
     * The verification sweep — the {@link LevelControlService#verifyAndReapply}
     * counterpart for handlers, closing the gap doc/specs/
     * handler-floor-control.md's "Reconfiguration re-application" flagged: for
     * every active handler override, compare the adapter's current handler
     * level against the override's level, and re-apply where they disagree —
     * a WildFly {@code /subsystem=logging} change, an XML edit + {@code
     * :reload}, JBoss LogManager having no reconfiguration event of its own
     * (§4.3). Idempotent, and follows the same concurrency discipline: iterate
     * a snapshot of refs, re-read the registry entry per iteration, and
     * re-check it after applying so a concurrent reset or supersede is
     * honoured rather than clobbered. Expired {@code FOR} overrides are left
     * to {@link #sweepExpiredOverrides}. A handler that has vanished (adapter
     * throws resolving it) is dropped from tracking with a diagnostic, same
     * as {@link #sweepExpiredOverrides}'s failure-handling story.
     *
     * @return how many handler overrides had drifted and were re-applied
     */
    public int verifyAndReapply(Instant now) {
        int reapplied = 0;
        for (HandlerRef ref : List.copyOf(overrides.all().keySet())) {
            HandlerLevelOverride override = overrides.get(ref).orElse(null);
            if (override == null) {
                continue; // reset out from under this sweep between snapshot and now
            }
            if (override.tier() == PersistenceTier.FOR && MonotonicExpiry.isDue(override.expiresAt(), now)) {
                continue; // expired -- the expiry sweep owns this one
            }

            String currentDescription;
            boolean drifted;
            Map<HandlerRef, String> groupPreviousValues = null;
            if (isGroupRef(ref)) {
                // Decision #1/#2 (issue #13): a group ref isn't itself a
                // live handler, so there is no single adapter.handlerLevel(ref)
                // to compare -- drift means *any* real handler disagreeing
                // with the tracked group level.
                DriftCheck check = checkGroupDrift(ref, override.level());
                drifted = check.drifted();
                currentDescription = check.description();
                groupPreviousValues = check.perRealCurrent();
            } else {
                Optional<Level> current;
                try {
                    current = adapter.handlerLevel(ref);
                } catch (UnknownHandlerException e) {
                    if (pendingResume.contains(ref)) {
                        // Resumed but never yet resolved (#29) -- not "gone",
                        // just not here yet. Leave it for the next tick
                        // rather than reaping a resume that hasn't had its
                        // first chance to apply.
                        continue;
                    }
                    Diagnostics.warn("verification sweep: handler '" + ref
                            + "' no longer resolves, dropping it from tracking: " + e);
                    overrides.removeIfCurrent(ref, override);
                    continue;
                } catch (RuntimeException e) {
                    Diagnostics.warn("verification sweep: failed to read handler '"
                            + ref + "', leaving it for the next tick: " + e);
                    continue;
                }
                if (pendingResume.contains(ref)) {
                    // First time it resolves: resumeOne couldn't record the handler's own level, and
                    // the re-apply below is about to overwrite it. Record it now, or the override's
                    // level would be taken as the native one and a reset would "revert" to it.
                    baselines.captureIfAbsent(ref, adapter);
                }
                drifted = current.isEmpty() || current.get() != override.level();
                currentDescription = current.map(Level::toString).orElse("<none>");
            }
            if (!drifted) {
                continue; // still in force
            }

            try {
                HandlerOverrideApplier.apply(override, adapter, this::governedMembersOf);
            } catch (UnknownHandlerException e) {
                if (pendingResume.contains(ref)) {
                    // Same "not yet, not gone" guard as the drift check above
                    // -- a resumed override's very first apply attempt can
                    // land here too, once resolution starts returning a
                    // handler for handlerLevel() but setHandlerLevel() still
                    // races it, or for an adapter whose handlerLevel() never
                    // throws in the first place (JulLoggingAdapter).
                    continue;
                }
                // The handler itself is gone (context torn down, config
                // dropped it) -- not a transient failure, so don't leave a
                // permanently-undead override that fails every future tick.
                Diagnostics.warn("verification sweep: handler '" + ref
                        + "' no longer resolves, dropping it from tracking: " + e);
                overrides.removeIfCurrent(ref, override);
                continue;
            } catch (RuntimeException e) {
                Diagnostics.warn("verification sweep: failed to re-apply handler '"
                        + ref + "', leaving it drifted for the next tick: " + e);
                continue;
            }
            pendingResume.remove(ref); // resolved and applied -- no longer pending

            Optional<HandlerLevelOverride> afterApply = overrides.get(ref);
            if (!afterApply.map(override::equals).orElse(false)) {
                // A concurrent resetHandler/setHandlerLevel won the race
                // between our read and our apply -- undo rather than leave
                // the adapter disagreeing with the registry, no audit for a
                // re-apply that did not stick.
                if (afterApply.isPresent()) {
                    HandlerOverrideApplier.apply(afterApply.get(), adapter, this::governedMembersOf);
                } else if (isGroupRef(ref)) {
                    restoreGroupToBaselinesSilently(ref);
                } else {
                    adapter.setHandlerLevel(ref, handBackLevel(ref));
                }
                continue;
            }

            if (isGroupRef(ref)) {
                // Decision #3 (issue #13): the audit trail stays as granular
                // as ever, one row per real handler re-applied -- never a
                // single group-keyed row standing in for the whole group
                // (code-review finding: this used to write exactly one row
                // here, unlike every other group mutation path in this
                // class).
                // Only members whose level actually changed -- a member that
                // was already right gets no X -> X row (issue #135).
                String target = override.level().toString();
                for (Map.Entry<HandlerRef, String> entry : groupPreviousValues.entrySet()) {
                    if (entry.getValue().equals(target)) {
                        continue;
                    }
                    audit(new AuditRecord(now, principal, "verification-sweep", entry.getKey().value(),
                            entry.getValue(), override.level().toString(), override.reason(),
                            AuditRecord.Action.MUTATION));
                }
            } else {
                audit(new AuditRecord(now, principal, "verification-sweep", ref.value(),
                        currentDescription, override.level().toString(), override.reason(),
                        AuditRecord.Action.MUTATION));
            }
            reapplied++;
        }
        return reapplied + verifyVendorLayer(now);
    }

    /** One iteration's read of "what does the adapter say right now, and does it disagree with the tracked override". */
    private record DriftCheck(boolean drifted, String description, Map<HandlerRef, String> perRealCurrent) {
    }

    /**
     * ALL_HANDLERS has no single current level to compare -- drifted if
     * *any* real handler disagrees with {@code overrideLevel}. {@code
     * description} joins every real handler's own current value for a
     * single-ref-style log line; {@code perRealCurrent} is the same data,
     * structured, so a successful re-apply can still audit one row per real
     * handler (Decision #3) instead of one row for the whole group (issue
     * #13, Decisions #1/#2).
     */
    private DriftCheck checkGroupDrift(HandlerRef groupRef, Level overrideLevel) {
        Map<HandlerRef, String> perReal = new LinkedHashMap<>();
        List<String> currentValues = new ArrayList<>();
        boolean drifted = false;
        for (HandlerRef real : governedMembersOf(groupRef)) {
            Optional<Level> current = adapter.handlerLevel(real);
            String value = current.map(Level::toString).orElse("<none>");
            perReal.put(real, value);
            currentValues.add(real.value() + "=" + value);
            if (current.isEmpty() || current.get() != overrideLevel) {
                drifted = true;
            }
        }
        return new DriftCheck(drifted, String.join(", ", currentValues), perReal);
    }

    /** Every handler override this context currently tracks. */
    @Override
    public List<HandlerLevelOverride> listHandlerOverrides() {
        return List.copyOf(overrides.all().values());
    }

    /**
     * doc/specs/handler-floor-control.md "The handler catalog" (issue #15).
     * One row per addressable handler ({@code adapter.knownHandlers()}), each
     * with its own current level, the static facts {@code doctor} already
     * reads ({@code handlerDiagnostics}), and any active override. {@code
     * ALL_HANDLERS} is included as a row with no level of its own.
     * {@code DEFAULT_HANDLERS} (issue #28) is always advertised here too,
     * even though it never comes from {@code adapter.knownHandlers()} --
     * membership is {@code core}'s own concept, not the adapter's, unlike
     * {@code ALL_HANDLERS}.
     */
    @Override
    public List<HandlerInfo> listHandlers() {
        if (!adapter.hasHandlerLevels()) {
            return List.of(); // Logback / none: handlers have no level -- nothing to catalogue
        }
        List<HandlerInfo> rows = new ArrayList<>();
        for (HandlerRef ref : adapter.knownHandlers()) {
            Level current = adapter.handlerLevel(ref).orElse(null);
            HandlerDiagnostics diag = adapter.handlerDiagnostics(ref);
            HandlerLevelOverride override = overrides.get(ref).orElse(null);
            rows.add(new HandlerInfo(
                    ref.value(),
                    current,
                    diag.isPersistent(),
                    diag.targetPath() == null ? null : diag.targetPath().toString(),
                    diag.autoFlush(),
                    override != null,
                    override == null ? null : override.level(),
                    override == null ? null : override.mode(),
                    override == null ? null : override.tier(),
                    override == null ? null : override.expiresAt(),
                    null,
                    null,
                    baselines.vendorDefault(ref).map(HandlerLevelControlService::describeVendor).orElse(null),
                    baselines.isResetToNative(ref),
                    override == null ? null : override.recipe(),
                    override == null ? List.of() : override.follows(),
                    override == null ? List.of() : override.thenFollows()));
        }
        HandlerLevelOverride defaultHandlersOverride = overrides.get(HandlerRef.DEFAULT_HANDLERS).orElse(null);
        rows.add(new HandlerInfo(
                HandlerRef.DEFAULT_HANDLERS.value(),
                null, // not a live handler, same as ALL_HANDLERS
                false,
                null,
                null,
                defaultHandlersOverride != null,
                defaultHandlersOverride == null ? null : defaultHandlersOverride.level(),
                defaultHandlersOverride == null ? null : defaultHandlersOverride.mode(),
                defaultHandlersOverride == null ? null : defaultHandlersOverride.tier(),
                defaultHandlersOverride == null ? null : defaultHandlersOverride.expiresAt(),
                defaultHandlersMembersSummary()));
        return List.copyOf(rows);
    }

    /** The {@code VENDOR} column: the fixed level's name, or {@code AUTO}. */
    private static String describeVendor(VendorDefaults.HandlerDefault vendor) {
        return vendor.mode() == HandlerLevelMode.AUTO ? "AUTO" : vendor.level().name();
    }

    /**
     * The {@code DEFAULT_HANDLERS} catalog row's {@code membersSummary} --
     * doc/specs/handler-floor-control.md "Data model": a comma-joined name
     * list for an explicit assignment, or {@code "(auto: <name>)"} for the
     * deterministic rule's current pick, so an operator can tell at a glance
     * whether today's default is a deliberate choice or just where the rule
     * landed. Calls {@link #membersOf} first so an empty-adapter edge case
     * and an explicit-vs-rule-derived read are both taken from the exact
     * same, freshly-resolved state (staleness pruning/discarding, if any,
     * has already happened by the time {@link
     * DefaultHandlerGroupRegistry#explicit} is checked below).
     */
    private String defaultHandlersMembersSummary() {
        List<HandlerRef> members = membersOf(HandlerRef.DEFAULT_HANDLERS);
        boolean explicit = defaultHandlerGroup.explicit().isPresent();
        if (members.isEmpty()) {
            return explicit ? "(none)" : "(auto -- no handlers yet)";
        }
        String names = members.stream().map(HandlerRef::value).collect(Collectors.joining(", "));
        if (explicit) {
            return names;
        }
        return defaultHandlerGroup.vendorMembersInEffect(adapter) ? "(vendor: " + names + ")" : "(auto: " + names + ")";
    }

    /**
     * Applies a handler override another context in the same aggregate
     * already holds, onto this context -- the {@link
     * LevelControlService#adoptOverride} counterpart for handlers. Unlike
     * the logger version, this context's adapter may simply not have this
     * handler at all (a per-app logging profile with a different handler
     * set, say) -- a failure here is caught and logged rather than thrown,
     * so it doesn't abort {@link AggregateLevelControl#addContext}'s
     * rebroadcast of every other still-live override onto the same new
     * context.
     */
    public void adoptOverride(HandlerLevelOverride override) {
        Objects.requireNonNull(override, "override");
        captureBaselineFor(override.handlerRef());
        boolean group = isGroupRef(override.handlerRef());
        List<HandlerRef> reals = group ? governedMembersOf(override.handlerRef()) : null;
        List<String> previousValues = group ? previousValuesOf(reals) : null;
        try {
            HandlerOverrideApplier.apply(override, adapter, this::governedMembersOf);
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to adopt handler override for '"
                    + override.handlerRef() + "' onto this context, skipping it: " + e);
            return;
        }
        overrides.put(override);
        if (group) {
            // Decision #3 (issue #13): one audit row per real handler, not
            // one for the group (code-review finding).
            recordGroupMutationAudit("resume", reals, previousValues, override.level(), override.reason(),
                    Instant.now());
        } else {
            audit(new AuditRecord(
                    Instant.now(), principal, "resume", override.handlerRef().value(), null,
                    override.level().toString(), override.reason(), AuditRecord.Action.MUTATION));
        }
    }

    /**
     * Runs once, at composition-root install time -- the {@link
     * LevelControlService#resumeFromStateStore} counterpart for handlers.
     *
     * @param now injected so tests can simulate "time has passed since the
     *            override was persisted" without a real sleep
     */
    public int resumeFromStateStore(Instant now) {
        List<String> savedMembers = stateStore.loadDefaultHandlerMembers();
        if (!savedMembers.isEmpty()) {
            // Loaded first, before any persisted handler override, so a
            // sticky override keyed by DEFAULT_HANDLERS (resumed below)
            // fans out over the right membership from the start (doc/specs/
            // handler-floor-control.md "Default handler group", issue #28).
            defaultHandlerGroup.setExplicit(
                    savedMembers.stream().map(HandlerRef::new).collect(Collectors.toCollection(LinkedHashSet::new)));
        }
        int resumed = 0;
        for (HandlerLevelOverride persisted : stateStore.loadAllHandlers()) {
            try {
                if (resumeOne(persisted, now)) {
                    resumed++;
                }
            } catch (RuntimeException e) {
                Diagnostics.warn("failed to resume persisted handler override for '"
                        + persisted.handlerRef() + "', skipping it: " + e);
            }
        }
        return resumed;
    }

    /**
     * @return whether {@code persisted} is now in force, or tracked to apply once it resolves; the
     *         resume is audited once, by the composition root (doc/specs/quieter-output.md Q2)
     */
    private boolean resumeOne(HandlerLevelOverride persisted, Instant now) {
        captureBaselineFor(persisted.handlerRef());

        if (persisted.tier() == PersistenceTier.FOR && MonotonicExpiry.isDue(persisted.expiresAt(), now)) {
            recordReversionForNeverApplied(persisted, now);
            safePersist(() -> stateStore.removeHandler(persisted.handlerRef()));
            return false;
        }

        if (isGroupRef(persisted.handlerRef())) {
            HandlerOverrideApplier.apply(persisted, adapter, this::governedMembersOf);
            overrides.put(persisted);
            return true;
        }

        try {
            HandlerOverrideApplier.apply(persisted, adapter, this::governedMembersOf);
        } catch (UnknownHandlerException e) {
            // Name resolution hasn't happened yet (#29) -- track it anyway,
            // as pending, so the verification sweep applies it once the ref
            // resolves, instead of silently dropping it the way the old
            // catch-all in resumeFromStateStore used to. No audit record:
            // nothing was actually applied.
            overrides.put(persisted);
            pendingResume.add(persisted.handlerRef());
            return true;
        }
        overrides.put(persisted);
        return true;
    }

    /** Every real handler's own current level, right now, in the same order as {@code reals}. */
    private List<String> previousValuesOf(List<HandlerRef> reals) {
        List<String> values = new ArrayList<>(reals.size());
        for (HandlerRef real : reals) {
            values.add(adapter.handlerLevel(real).map(Level::toString).orElse("<none>"));
        }
        return values;
    }

    /**
     * Writes one MUTATION audit row per real handler for an ALL_HANDLERS
     * group override that was just applied elsewhere (resume, adopt) --
     * {@code reals}/{@code previousValues} are the pre-mutation snapshot
     * taken before {@link HandlerOverrideApplier#apply} ran, paired by
     * index (issue #13, Decision #3).
     */
    private void recordGroupMutationAudit(String auditSource, List<HandlerRef> reals, List<String> previousValues,
            Level newLevel, String reason, Instant now) {
        for (int i = 0; i < reals.size(); i++) {
            audit(new AuditRecord(now, principal, auditSource, reals.get(i).value(),
                    previousValues.get(i), newLevel.toString(), reason, AuditRecord.Action.MUTATION));
        }
    }

    /**
     * Reverts every {@code FOR} handler override whose {@code expiresAt} is
     * at or before {@code now} -- the {@link
     * LevelControlService#sweepExpiredOverrides} counterpart for handlers.
     */
    public void sweepExpiredOverrides(Instant now) {
        List<HandlerRef> reverted = new ArrayList<>();
        for (HandlerRef ref : overrides.all().keySet()) {
            Consumer<HandlerLevelOverride> revertIfExpired = override -> {
                if (override.tier() != PersistenceTier.FOR || !MonotonicExpiry.isDue(override.expiresAt(), now)) {
                    return;
                }
                if (carryOn(override).isPresent()) {
                    return; // a follower took its place (doc/specs/default-handlers-follow.md H5)
                }
                if (applyReset(ref, override, "expiry-sweep")) {
                    reverted.add(ref);
                }
            };
            overrides.get(ref).ifPresent(revertIfExpired);
        }
        if (!reverted.isEmpty()) {
            safePersist(() -> stateStore.removeAllHandlers(reverted)); // one rewrite per sweep tick (issue #17)
            recomputeVendorAutoNow();
        }
    }

    /**
     * @return the capability the requested change needs in this context, or
     *         empty if the handler doesn't resolve here at all -- nothing to
     *         authorize when there is nothing to mutate (doc/specs/
     *         handler-floor-control.md "Multi-context (WildFly)"). Returning
     *         a direction guessed from {@code newLevel} itself in that case
     *         would silently demand the wrong capability for every other
     *         context in a broadcast's pre-check.
     */
    private Optional<Capability> requiredCapabilityFor(HandlerRef ref, Level newLevel) {
        Optional<Level> current = baselines.captureIfAbsent(ref, adapter);
        if (current.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(newLevel.isMoreVerboseThan(current.get()) ? Capability.HANDLER_LOWER : Capability.HANDLER_RAISE);
    }

    /**
     * Captures the baseline(s) an override for {@code ref} needs before it's
     * tracked. For {@link HandlerRef#ALL_HANDLERS} (issue #13) that means
     * every real handler in {@code adapter.realHandlers()} -- the group ref
     * itself never resolves to a live handler, so capturing a baseline
     * "for" it directly would capture nothing and leave every real handler
     * unable to be reverted later ({@link #applyGroupReset} needs each
     * real's own captured value).
     */
    private void captureBaselineFor(HandlerRef ref) {
        if (isGroupRef(ref)) {
            for (HandlerRef real : membersOf(ref)) {
                baselines.captureIfAbsent(real, adapter);
            }
        } else {
            baselines.captureIfAbsent(ref, adapter);
        }
    }

    /**
     * ALL_HANDLERS fan-out (issue #13, Decision #2): applies {@code level}
     * to every real handler in {@code adapter.realHandlers()}, reusing the
     * same baseline-capture/apply/audit steps {@link #applyAndRecordMutation}
     * uses for a single ref, once per real handler -- then tracks the whole
     * group as ONE {@link HandlerLevelOverride} keyed by the reserved
     * ALL_HANDLERS ref (Decision #3): {@code logctl status}, resume, and the
     * expiry sweep all key off that single entry, while the audit trail
     * still gets one record per real handler actually mutated, named by its
     * own real ref. A real handler whose mutation throws is logged and
     * skipped, same "one bad target doesn't abort the rest" discipline
     * {@link AggregateLevelControl#setHandlerLevel} uses across contexts --
     * applied here across the real handlers within one context instead.
     */
    private HandlerLevelOverride applyAndRecordGroupMutation(HandlerRef groupRef, Level level,
            SetHandlerLevelOptions opts) {
        Instant now = Instant.now();
        int mutated = 0;
        List<HandlerRef> reals = membersOf(groupRef);
        for (HandlerRef real : reals) {
            baselines.captureIfAbsent(real, adapter);
            String previousValue = adapter.handlerLevel(real).map(Level::toString).orElse("<none>");
            try {
                adapter.setHandlerLevel(real, level); // mutation
            } catch (RuntimeException e) {
                Diagnostics.warn(groupRef + ": failed to set handler '" + real
                        + "', leaving it unchanged: " + e);
                continue;
            }
            mutated++;
            // An individually-tracked override on this same real handler
            // (plain JUL, where a real ref stays addressable alongside the
            // group) is now stale: the group mutation just applied a new
            // value directly to it, and the row below already audits that
            // change. Drop it so `logctl status` doesn't show two overrides
            // disagreeing about the same handler's level (code-review
            // finding). The reverse ordering -- an individual override set
            // *after* the group, deliberately peeling one handler off it --
            // is left alone: that override is more specific, so the group's
            // own sweep/reapply/reset skips that handler (governedMembersOf,
            // issue #135).
            if (overrides.get(real).isPresent()) {
                overrides.remove(real);
                safePersist(() -> stateStore.removeHandler(real));
            }
            audit(new AuditRecord(
                    now, principal, source(), real.value(), previousValue, level.toString(), opts.reason(),
                    AuditRecord.Action.MUTATION));
        }
        if (mutated == 0 && !reals.isEmpty()) {
            throw new IllegalStateException("setHandlerLevel(" + groupRef + ") failed for every real handler");
        }
        if (HandlerRef.ALL_HANDLERS.equals(groupRef) && overrides.get(HandlerRef.DEFAULT_HANDLERS).isPresent()) {
            // Same reasoning as the per-handler drop above: "every handler at
            // this level" just overwrote DEFAULT_HANDLERS' members too, and a
            // DEFAULT_HANDLERS override left active is more specific, so the
            // next sweep would put them straight back (issue #135).
            overrides.remove(HandlerRef.DEFAULT_HANDLERS);
            safePersist(() -> stateStore.removeHandler(HandlerRef.DEFAULT_HANDLERS));
        }

        Instant expiresAt = opts.tier() == PersistenceTier.FOR ? MonotonicExpiry.expiresAt(now, opts.expiresIn()) : null;
        HandlerLevelOverride override = HandlerLevelOverride.fixed(
                groupRef, level, opts.reason(), now, source(), opts.tier(), expiresAt);
        overrides.put(override); // one tracked entry for the whole group
        if (opts.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.saveHandler(override));
        } else {
            safePersist(() -> stateStore.removeHandler(groupRef));
        }
        return override;
    }

    /** The recipe id a change made by applying a recipe carries (doc/specs/recipes.md B4), else {@code null}. */
    private static String recipeId(SetHandlerLevelOptions opts) {
        return opts.recipe() == null ? null : opts.recipe().id();
    }

    /** A recipe's change is audited as source {@code recipe} (doc/specs/recipes.md #13). */
    private String auditSource(SetHandlerLevelOptions opts) {
        return opts.recipe() == null ? source() : LevelControlService.RECIPE_AUDIT_SOURCE;
    }

    private static String origin(SetHandlerLevelOptions opts) {
        return opts.recipe() == null ? null : opts.recipe().origin();
    }

    private HandlerLevelOverride applyAndRecordMutation(HandlerRef ref, Level level, SetHandlerLevelOptions opts) {
        baselines.captureIfAbsent(ref, adapter);
        String previousValue = adapter.handlerLevel(ref).map(Level::toString).orElse("<none>");

        Instant now = Instant.now();
        Instant expiresAt = opts.tier() == PersistenceTier.FOR ? MonotonicExpiry.expiresAt(now, opts.expiresIn()) : null;
        HandlerLevelOverride override = new HandlerLevelOverride(ref, level, HandlerLevelMode.FIXED, opts.reason(),
                now, source(), opts.tier(), expiresAt, null, recipeId(opts));
        HandlerOverrideApplier.apply(override, adapter, this::governedMembersOf); // mutation: the point of no return
        pendingResume.remove(ref); // a direct, successful apply proves ref resolves now, if it was ever pending

        overrides.put(override); // commit
        if (opts.tier() != PersistenceTier.SESSION) {
            safePersist(() -> stateStore.saveHandler(override));
        } else {
            safePersist(() -> stateStore.removeHandler(ref));
        }
        audit(new AuditRecord(
                now, principal, auditSource(opts), ref.value(), previousValue, level.toString(), opts.reason(),
                AuditRecord.Action.MUTATION, origin(opts)));

        return override;
    }

    /**
     * @return {@code true} if this call actually dropped {@code ref} from tracking
     *         (registry entry removed) -- {@code false} if a concurrent change already
     *         superseded {@code toRevert}, nothing to do. {@code true} regardless of
     *         whether the adapter mutation itself succeeded: an adapter failure still
     *         drops tracking (see the catch below), so the state-store write always
     *         follows a {@code true} return. The write is the caller's responsibility --
     *         a single-target caller persists immediately; a batch caller like {@link
     *         #resetAllHandlers} or {@link #sweepExpiredOverrides} collects every {@code
     *         true} ref and makes one {@code removeAllHandlers} call after its loop
     *         (doc/specs/persistence.md "Batch removal", issue #17).
     */
    private boolean applyReset(HandlerRef ref, HandlerLevelOverride toRevert, String auditSource) {
        return applyReset(ref, toRevert, auditSource, target -> null);
    }

    /** {@link #applyReset(HandlerRef, HandlerLevelOverride, String)}, each handler's record audited with {@code reasonFor} it. */
    private boolean applyReset(HandlerRef ref, HandlerLevelOverride toRevert, String auditSource,
            Function<HandlerRef, String> reasonFor) {
        if (!overrides.removeIfCurrent(ref, toRevert)) {
            return false; // a concurrent setHandlerLevel already replaced it
        }
        boolean neverApplied = pendingResume.remove(ref); // untracked either way -- pending status is moot now

        if (isGroupRef(ref)) {
            applyGroupReset(ref, auditSource, reasonFor);
            return true;
        }
        if (neverApplied) {
            // Resumed, but its handler never resolved: nothing was applied, so there is nothing to
            // revert and no baseline to revert to -- it just stops being tracked.
            return true;
        }

        String previousValue = toRevert.level().toString();
        Level baseline;
        try {
            // Always captured -- applyAndRecordMutation/adoptOverride/resumeOne
            // all capture a real baseline before an override is ever tracked,
            // so this should never actually be empty. Guarded anyway: a
            // handler that has since vanished, or any other adapter failure,
            // must not abort whatever else is being reset or swept alongside
            // it (doc/specs/handler-floor-control.md "Failure handling").
            baseline = handBackLevel(ref); // the group now governing ref, if any, else its baseline (issue #135)
            if (baseline != null) {
                adapter.setHandlerLevel(ref, baseline); // mutation
            }
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to revert handler '" + ref
                    + "', dropping it from tracking without reverting it: " + e);
            return true;
        }

        String newValue = baseline == null ? "<none>" : baseline.toString();
        audit(new AuditRecord(
                Instant.now(), principal, auditSource, ref.value(), previousValue, newValue, reasonFor.apply(ref),
                AuditRecord.Action.REVERSION));
        return true;
    }

    /**
     * ALL_HANDLERS reset (issue #13, Decision #4): reverts every real
     * handler to its OWN captured baseline, never to the group override's
     * single {@code level} field -- if CONSOLE started at INFO and FILE at
     * DEBUG, both go back to their own prior value. One REVERSION audit
     * record per real handler actually reverted, symmetric with the N
     * mutation records {@link #applyAndRecordGroupMutation} wrote (Decision
     * #3). A real handler that has since vanished, or any other adapter
     * failure, is logged and skipped rather than aborting the rest of the
     * group (doc/specs/handler-floor-control.md "Failure handling").
     */
    private void applyGroupReset(HandlerRef groupRef, String auditSource, Function<HandlerRef, String> reasonFor) {
        Instant now = Instant.now();
        for (HandlerRef real : governedMembersOf(groupRef)) {
            if (!baselines.isCaptured(real)) {
                continue; // never touched by the group mutation -- nothing to revert
            }
            Level baseline = handBackLevel(real);
            String previousValue = adapter.handlerLevel(real).map(Level::toString).orElse("<none>");
            if (!trySetHandlerLevel(real, baseline, "revert")) {
                continue;
            }
            String newValue = baseline == null ? "<none>" : baseline.toString();
            audit(new AuditRecord(
                    now, principal, auditSource, real.value(), previousValue, newValue, reasonFor.apply(real),
                    AuditRecord.Action.REVERSION));
        }
    }

    /**
     * Undoes a verification-sweep re-apply of an ALL_HANDLERS override that
     * lost a race with a concurrent reset -- every real handler with a
     * captured baseline is silently set back to it, no audit record, same
     * as the single-ref undo in {@link #verifyAndReapply} ("no audit for a
     * re-apply that did not stick").
     */
    private void restoreGroupToBaselinesSilently(HandlerRef groupRef) {
        for (HandlerRef real : governedMembersOf(groupRef)) {
            if (baselines.isCaptured(real)) {
                trySetHandlerLevel(real, handBackLevel(real), "undo");
            }
        }
    }

    /** @return {@code true} unless the adapter call threw (nothing to set counts as success -- there was no baseline to restore) */
    private boolean trySetHandlerLevel(HandlerRef ref, Level level, String action) {
        try {
            if (level != null) {
                adapter.setHandlerLevel(ref, level);
            }
            return true;
        } catch (RuntimeException e) {
            Diagnostics.warn("group reset: failed to " + action + " handler '" + ref
                    + "', leaving it unchanged: " + e);
            return false;
        }
    }

    /** Every record this service writes names a handler (or the DEFAULT_HANDLERS membership) -- issue #137. */
    private void audit(AuditRecord record) {
        auditLog.record(record.withTarget(AuditRecord.Target.HANDLER));
    }

    private void safePersist(Runnable stateStoreCall) {
        try {
            stateStoreCall.run();
        } catch (RuntimeException e) {
            Diagnostics.warn("state store operation failed, continuing in-memory only: " + e);
        }
    }

    private void recordReversionForNeverApplied(HandlerLevelOverride persisted, Instant now) {
        if (isGroupRef(persisted.handlerRef())) {
            // One record per real handler, symmetric with every other
            // group audit trail (Decision #3) -- captureBaselineFor already
            // populated a baseline for each real handler, above.
            for (HandlerRef real : membersOf(persisted.handlerRef())) {
                String newValue = baselines.isCaptured(real)
                        ? baselines.get(real).map(Level::toString).orElse("<none>")
                        : "<none>";
                audit(new AuditRecord(
                        now, principal, "resume", real.value(), persisted.level().toString(), newValue,
                        "expired while stopped", AuditRecord.Action.REVERSION));
            }
            return;
        }
        Optional<Level> baseline = baselines.get(persisted.handlerRef());
        String newValue = baseline.map(Level::toString).orElse("<none>");
        audit(new AuditRecord(
                now, principal, "resume", persisted.handlerRef().value(), persisted.level().toString(), newValue,
                "expired while stopped", AuditRecord.Action.REVERSION));
    }

    /**
     * The handlers {@code logctl export vendor-defaults} writes -- doc/specs/vendor-defaults-export.md
     * "What goes into the export": the vendor file's entries (unless reset to native, X4), then
     * each {@code sticky} group override expanded to its members ({@code ALL_HANDLERS} before the
     * more specific {@code DEFAULT_HANDLERS}), then each handler's own {@code sticky} override,
     * which wins over a group's. A sticky {@code AUTO} override exports as {@code AUTO}. Sorted by
     * name. An entry from a sticky override carries that override's state id -- a group's on each
     * member it expands to -- and an entry from the vendor file carries none (doc/specs/
     * export-round-trip.md "The export writes the id into the file").
     */
    public List<VendorDefaults.HandlerDefault> exportHandlers() {
        requireCapability(Capability.VIEW);
        Map<HandlerRef, String> stateIds = new java.util.HashMap<>();
        for (HandlerLevelOverride persisted : stateStore.loadAllHandlers()) {
            if (persisted.stateId() != null) {
                stateIds.put(persisted.handlerRef(), persisted.stateId());
            }
        }
        Map<String, VendorDefaults.HandlerDefault> exported = new java.util.TreeMap<>();
        for (VendorDefaults.HandlerDefault vendor : baselines.vendorDefaults()) {
            if (!baselines.isResetToNative(vendor.ref())) {
                exported.put(vendor.ref().value(), vendor.withStateId(null));
            }
        }
        for (HandlerRef group : List.of(HandlerRef.ALL_HANDLERS, HandlerRef.DEFAULT_HANDLERS)) {
            Optional<HandlerLevelOverride> override = overrides.get(group);
            if (override.isPresent() && override.get().tier() == PersistenceTier.STICKY) {
                for (HandlerRef member : membersOf(group)) {
                    exported.put(member.value(), exportEntry(member, override.get(), stateIds.get(group)));
                }
            }
        }
        for (HandlerLevelOverride override : overrides.all().values()) {
            // A follower exists only for its logger changes: written as AUTO it would follow on every server
            // the file goes to, forever (doc/specs/default-handlers-follow.md H11).
            if (!isGroupRef(override.handlerRef()) && override.tier() == PersistenceTier.STICKY
                    && !override.isFollower()) {
                exported.put(override.handlerRef().value(),
                        exportEntry(override.handlerRef(), override, stateIds.get(override.handlerRef())));
            }
        }
        return List.copyOf(exported.values());
    }

    private static VendorDefaults.HandlerDefault exportEntry(HandlerRef ref, HandlerLevelOverride override,
            String stateId) {
        return override.mode() == HandlerLevelMode.AUTO
                ? new VendorDefaults.HandlerDefault(ref, null, HandlerLevelMode.AUTO, override.reason(), stateId)
                : new VendorDefaults.HandlerDefault(ref, override.level(), HandlerLevelMode.FIXED, override.reason(),
                        stateId);
    }

    /**
     * The {@code defaultHandlers} list the export writes: the membership set with {@code logctl set
     * default-handler} (always persisted), sorted by name; otherwise the vendor file's list unless
     * it is reset to native (X4); otherwise {@code null}, leaving it out.
     */
    public List<HandlerRef> exportDefaultHandlers() {
        requireCapability(Capability.VIEW);
        Optional<Set<HandlerRef>> explicit = defaultHandlerGroup.explicit();
        if (explicit.isPresent()) {
            return explicit.get().stream().sorted(java.util.Comparator.comparing(HandlerRef::value)).toList();
        }
        if (!defaultHandlerGroup.vendorMembers().isEmpty() && !defaultHandlerGroup.isResetToNative()) {
            return defaultHandlerGroup.vendorMembers();
        }
        return null;
    }

    /**
     * The state ids of the sticky {@code ALL_HANDLERS}/{@code DEFAULT_HANDLERS} overrides {@link
     * #exportHandlers()} expanded to at least one member -- written as the file's {@code
     * handlerGroupStateIds}, since a member's own setting can replace the group's id on every
     * entry it expanded to (doc/specs/export-round-trip.md "Settled during implementation").
     */
    public List<String> exportHandlerGroupStateIds() {
        requireCapability(Capability.VIEW);
        List<String> stateIds = new ArrayList<>();
        for (HandlerLevelOverride persisted : stateStore.loadAllHandlers()) {
            HandlerRef group = persisted.handlerRef();
            Optional<HandlerLevelOverride> live = overrides.get(group);
            if (isGroupRef(group) && persisted.stateId() != null && live.isPresent()
                    && live.get().tier() == PersistenceTier.STICKY && !membersOf(group).isEmpty()) {
                stateIds.add(persisted.stateId());
            }
        }
        return stateIds;
    }

    /**
     * The state id written beside {@link #exportDefaultHandlers()}' list: the persisted explicit
     * membership's, when that is what the export writes; otherwise {@code null} (doc/specs/
     * export-round-trip.md).
     */
    public String exportDefaultHandlersStateId() {
        requireCapability(Capability.VIEW);
        if (defaultHandlerGroup.explicit().isEmpty()) {
            return null;
        }
        return stateStore.defaultHandlerMembersStateId().orElse(null);
    }

    private void requireCapability(Capability capability) {
        if (!policy.isGranted(capability)) {
            throw new CapabilityDeniedException(capability);
        }
    }

    /** The source of a change made now: the caller's {@link CallOrigin}, else the fixed one. */
    private String source() {
        return CallOrigin.source(fixedSource);
    }
}
