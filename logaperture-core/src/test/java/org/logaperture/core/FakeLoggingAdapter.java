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

import org.logaperture.api.BackendInfo;
import org.logaperture.api.DoctorFinding;
import org.logaperture.api.HandlerDiagnostics;
import org.logaperture.api.HandlerFloor;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.Level;
import org.logaperture.api.LoggerByteCount;
import org.logaperture.core.spi.LoggingAdapter;
import org.logaperture.core.spi.RuleUnavailable;
import org.logaperture.core.spi.UnknownHandlerException;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A hand-written {@link LoggingAdapter} test double, with no Logback or
 * agent involvement — this is what proves {@code core} is genuinely
 * framework-agnostic, per the implementation plan's build sequencing.
 *
 * <p>Models a simple dot-hierarchy, mimicking Logback's own resolution:
 * {@code effectiveLevel} walks up from the queried name to {@code ROOT},
 * returning the nearest explicit level.
 */
final class FakeLoggingAdapter implements LoggingAdapter {

    private final Map<String, Level> explicitLevels = new LinkedHashMap<>();
    private final Set<String> knownNames = new LinkedHashSet<>();
    private String throwOnApplyFor;
    private String throwOnConfiguredLevelFor;
    private String runOnEffectiveLevelFor;
    private Runnable runOnEffectiveLevel;

    // --- native-level tokens (doc/specs/native-level-baseline.md) -----------------------------------
    private final Map<String, Object> nativeTokens = new LinkedHashMap<>();
    /** The token each {@link #restoreLevel} call carried, by logger, last call wins. */
    private final Map<String, Object> lastRestoreToken = new LinkedHashMap<>();
    private final Set<String> restoredBaselines = new LinkedHashSet<>();

    // --- handler support (doc/specs/handler-floor-control.md) --------------------------------------
    private final Map<HandlerRef, Level> handlerLevels = new LinkedHashMap<>();
    private final Set<HandlerRef> registeredHandlers = new LinkedHashSet<>();
    private final Map<String, List<HandlerRef>> handlersOnPath = new LinkedHashMap<>();
    private final Set<HandlerRef> vanishedHandlers = new LinkedHashSet<>();
    /** Real and resolvable, but unstable and so not advertised -- WildFly's identity tokens (issue #417). */
    private final Set<HandlerRef> unstableHandlers = new LinkedHashSet<>();
    /** Insertion-ordered -- doc/specs/handler-floor-control.md "Deterministic initial-membership rule" needs real attachment order. */
    private final Set<HandlerRef> handlersOnRoot = new LinkedHashSet<>();
    /** Per-(loggerName, ref) level, checked before the shared handlerLevels entry -- see addHandlerWithPerTargetLevel. */
    private final Map<String, Map<HandlerRef, Level>> perTargetHandlerLevel = new LinkedHashMap<>();
    private final Map<String, Level> pinnedEffective = new LinkedHashMap<>();
    private HandlerRef throwOnSetHandlerLevelFor;
    private boolean hasHandlerLevels = true; // this fake models a JUL-like framework by default
    private HandlerRef runOnHandlerLevelFor;
    private String runOnConfiguredLevelFor;
    private Runnable runOnConfiguredLevel;
    private Runnable runOnHandlerLevel;

    FakeLoggingAdapter(Level rootLevel) {
        knownNames.add("ROOT");
        explicitLevels.put("ROOT", rootLevel);
    }

    void addKnownLogger(String name) {
        knownNames.add(name);
    }

    void setConfiguredLevel(String name, Level level) {
        knownNames.add(name);
        explicitLevels.put(name, level);
    }

    /** Makes {@link #effectiveLevel} answer {@code level} for this logger whatever it is configured to. */
    void pinEffectiveLevel(String name, Level level) {
        pinnedEffective.put(name, level);
    }

    /** Someone removes the logger's own level (it inherits again), as an Actuator POST of null does. */
    void clearConfiguredLevel(String name) {
        explicitLevels.remove(name);
    }

    /** Makes {@link #configuredLevel} throw for this logger from now on. */
    void throwOnConfiguredLevel(String loggerName) {
        this.throwOnConfiguredLevelFor = loggerName;
    }

    /** Makes the next {@link #applyLevel} call for this logger throw, to exercise chaos-case behavior. */
    void throwOnApply(String loggerName) {
        this.throwOnApplyFor = loggerName;
    }

    /**
     * Runs {@code action} once, the next time {@link #effectiveLevel} is
     * called for {@code loggerName} — a deterministic seam for simulating a
     * concurrent control-plane mutation landing mid-sweep.
     */
    void runOnEffectiveLevel(String loggerName, Runnable action) {
        this.runOnEffectiveLevelFor = loggerName;
        this.runOnEffectiveLevel = action;
    }

    /** {@link #runOnEffectiveLevel}'s counterpart for {@link #configuredLevel}, which the vendor half of the sweep reads. */
    void runOnConfiguredLevel(String loggerName, Runnable action) {
        this.runOnConfiguredLevelFor = loggerName;
        this.runOnConfiguredLevel = action;
    }

    @Override
    public List<String> knownLoggerNames() {
        return List.copyOf(knownNames);
    }

    @Override
    public Optional<Level> configuredLevel(String loggerName) {
        if (loggerName.equals(throwOnConfiguredLevelFor)) {
            throw new RuntimeException("simulated adapter failure for configuredLevel(" + loggerName + ")");
        }
        if (loggerName.equals(runOnConfiguredLevelFor)) {
            Runnable action = runOnConfiguredLevel;
            runOnConfiguredLevelFor = null; // one-shot
            runOnConfiguredLevel = null;
            action.run();
        }
        knownNames.add(loggerName); // matches Logback's getLogger()-creates-as-side-effect behavior
        return Optional.ofNullable(explicitLevels.get(loggerName));
    }

    @Override
    public Level effectiveLevel(String loggerName) {
        if (loggerName.equals(runOnEffectiveLevelFor)) {
            Runnable action = runOnEffectiveLevel;
            runOnEffectiveLevelFor = null; // one-shot
            runOnEffectiveLevel = null;
            action.run();
        }
        if (pinnedEffective.containsKey(loggerName)) {
            return pinnedEffective.get(loggerName);
        }
        String name = loggerName;
        while (true) {
            Level explicit = explicitLevels.get(name);
            if (explicit != null) {
                return explicit;
            }
            int dot = name.lastIndexOf('.');
            if (dot < 0) {
                break;
            }
            name = name.substring(0, dot);
        }
        return explicitLevels.get("ROOT");
    }

    private Level floor; // null: no floor, as on Logback and plain JUL
    private String floorHint;

    /** Models a backend that emits nothing more verbose than {@code lowest} (a Quarkus min-level). */
    void setFloor(Level lowest, String hint) {
        this.floor = lowest;
        this.floorHint = hint;
    }

    @Override
    public Optional<org.logaperture.core.spi.LevelFloorInfo> levelFloor(String loggerName) {
        if (floor == null || !effectiveLevel(loggerName).isMoreVerboseThan(floor)) {
            return Optional.empty();
        }
        return Optional.of(new org.logaperture.core.spi.LevelFloorInfo(floor, floorHint));
    }

    @Override
    public void applyLevel(String loggerName, Level level) {
        knownNames.add(loggerName);
        if (loggerName.equals(throwOnApplyFor)) {
            throwOnApplyFor = null; // one-shot
            throw new RuntimeException("simulated adapter failure for " + loggerName);
        }
        if (level == null) {
            explicitLevels.remove(loggerName);
        } else {
            explicitLevels.put(loggerName, level);
        }
    }

    /** Gives {@code name} a native-level token, as an adapter whose framework has a level the API cannot name. */
    void setNativeToken(String name, Object token) {
        nativeTokens.put(name, token);
    }

    @Override
    public Object nativeLevelToken(String loggerName) {
        return nativeTokens.get(loggerName);
    }

    @Override
    public void restoreLevel(String loggerName, Level level, Object token) {
        restoredBaselines.add(loggerName);
        lastRestoreToken.put(loggerName, token);
        applyLevel(loggerName, level);
    }

    /** Whether a baseline write-back (not an {@link #applyLevel}) reached this logger. */
    boolean wasRestored(String loggerName) {
        return restoredBaselines.contains(loggerName);
    }

    /** The token the last baseline write-back for this logger carried, or null. */
    Object lastRestoreToken(String loggerName) {
        return lastRestoreToken.get(loggerName);
    }

    // --- handler support (doc/specs/handler-floor-control.md) --------------------------------------

    /** Registers {@code ref} at {@code level}, on the path of every logger listed. */
    void addHandler(HandlerRef ref, Level level, String... loggerNamesOnItsPath) {
        handlerLevels.put(ref, level);
        registeredHandlers.add(ref);
        for (String loggerName : loggerNamesOnItsPath) {
            handlersOnPath.computeIfAbsent(loggerName, n -> new ArrayList<>()).add(ref);
        }
    }

    /**
     * Registers {@code ref} on {@code loggerName}'s path with a level that's
     * only in force for <em>that</em> logger, distinct from {@code ref}'s
     * shared {@link #addHandler} entry (if any) or another logger's own
     * per-target level for the same ref -- models WildFly's ALL_HANDLERS
     * collapse, where the same ref can legitimately report a different
     * {@code currentLevel} depending on which logger's real handlers backed
     * a particular {@code handlerFloorsBelow} call (issue #13 code-review
     * finding: the merge that used to dedupe these by ref alone silently
     * kept whichever level was seen first).
     */
    void addHandlerWithPerTargetLevel(HandlerRef ref, Level level, String loggerName) {
        registeredHandlers.add(ref);
        handlersOnPath.computeIfAbsent(loggerName, n -> new ArrayList<>()).add(ref);
        perTargetHandlerLevel.computeIfAbsent(loggerName, n -> new LinkedHashMap<>()).put(ref, level);
    }

    /** Makes the next {@link #setHandlerLevel} call for this ref throw, to exercise chaos-case behavior. */
    void throwOnSetHandlerLevel(HandlerRef ref) {
        this.throwOnSetHandlerLevelFor = ref;
    }

    /**
     * Marks an already-{@link #addHandler}ed ref as directly attached to the
     * root logger, in the order this is called -- doc/specs/
     * handler-floor-control.md "Deterministic initial-membership rule",
     * issue #28. Not implied by {@link #addHandler} itself: most tests
     * don't care about root attachment specifically, only real membership.
     */
    void attachToRoot(HandlerRef ref) {
        handlersOnRoot.add(ref);
    }

    @Override
    public List<HandlerRef> handlersOnRoot() {
        return List.copyOf(handlersOnRoot);
    }

    /** Models a framework whose handlers have no level of their own (Logback, {@code none}). */
    void disableHandlerLevels() {
        this.hasHandlerLevels = false;
    }

    @Override
    public boolean hasHandlerLevels() {
        return hasHandlerLevels;
    }

    @Override
    public List<HandlerRef> handlersOnPath(String loggerName) {
        return List.copyOf(handlersOnPath.getOrDefault(loggerName, List.of()));
    }

    @Override
    public List<HandlerFloor> handlerFloorsBelow(String loggerName, Level target) {
        if (target == null) {
            return List.of();
        }
        List<HandlerFloor> floors = new ArrayList<>();
        for (HandlerRef ref : handlersOnPath.getOrDefault(loggerName, List.of())) {
            Level current = perTargetHandlerLevel.getOrDefault(loggerName, Map.of()).getOrDefault(ref, handlerLevels.get(ref));
            if (current != null && current.compareTo(target) > 0) {
                floors.add(new HandlerFloor(ref, current));
            }
        }
        return List.copyOf(floors);
    }

    /**
     * Simulates a handler that no longer exists (context torn down, config
     * dropped it) -- persistently, unlike {@link #throwOnSetHandlerLevel},
     * since a genuinely vanished handler doesn't come back on the next call.
     */
    void vanishHandler(HandlerRef ref) {
        vanishedHandlers.add(ref);
        handlerLevels.remove(ref);
    }

    /**
     * Runs {@code action} once, the next time {@link #handlerLevel} is
     * called for {@code ref} — the handler-side counterpart to {@link
     * #runOnEffectiveLevel}, a deterministic seam for simulating a
     * concurrent write (e.g. a competing {@code setHandlerLevel}) landing
     * between {@code recomputeAuto}'s own read and its adapter mutation.
     */
    void runOnHandlerLevel(HandlerRef ref, Runnable action) {
        this.runOnHandlerLevelFor = ref;
        this.runOnHandlerLevel = action;
    }

    @Override
    public Optional<Level> handlerLevel(HandlerRef ref) {
        if (ref.equals(runOnHandlerLevelFor)) {
            Runnable action = runOnHandlerLevel;
            runOnHandlerLevelFor = null; // one-shot
            runOnHandlerLevel = null;
            action.run();
        }
        // Mirrors JulLoggingAdapter's real contract: handlerLevel never
        // throws for an unresolvable ref (vanished, or never registered) --
        // it just returns empty, same as "don't know". Only setHandlerLevel
        // throws UnknownHandlerException for that case.
        if (!isResolvable(ref)) {
            return Optional.empty();
        }
        return Optional.ofNullable(handlerLevels.get(ref));
    }

    @Override
    public Optional<Level> setHandlerLevel(HandlerRef ref, Level level) {
        if (!isResolvable(ref)) {
            throw new UnknownHandlerException(ref);
        }
        if (ref.equals(throwOnSetHandlerLevelFor)) {
            throwOnSetHandlerLevelFor = null; // one-shot
            throw new RuntimeException("simulated adapter failure for " + ref);
        }
        Level previous = handlerLevels.get(ref);
        if (level == null) {
            handlerLevels.remove(ref);
        } else {
            handlerLevels.put(ref, level);
        }
        return Optional.ofNullable(previous);
    }

    /**
     * Makes an already-{@link #addHandler}ed ref an unstable one: still real and resolvable, in
     * {@link #realHandlers()}, but out of {@link #knownHandlers()} and reported by {@link
     * #isUnstableRef} -- how the JUL adapter treats a WildFly handler still on its identity token
     * (issue #417).
     */
    void markUnstable(HandlerRef ref) {
        unstableHandlers.add(ref);
    }

    @Override
    public boolean isUnstableRef(HandlerRef ref) {
        return unstableHandlers.contains(ref);
    }

    @Override
    public List<HandlerRef> knownHandlers() {
        List<HandlerRef> known = new ArrayList<>(realHandlers());
        known.removeAll(unstableHandlers);
        return List.copyOf(known);
    }

    @Override
    public List<HandlerRef> realHandlers() {
        List<HandlerRef> real = new ArrayList<>(registeredHandlers);
        real.removeAll(vanishedHandlers);
        return List.copyOf(real);
    }

    /** Whether {@code ref} resolves to a live handler in this fake -- registered, and never vanished. */
    private boolean isResolvable(HandlerRef ref) {
        return registeredHandlers.contains(ref) && !vanishedHandlers.contains(ref);
    }

    // --- doctor support (doc/specs/doctor.md) -------------------------------------------------

    private final Map<HandlerRef, HandlerDiagnostics> handlerDiagnostics = new LinkedHashMap<>();

    /** What {@link #doctorFindings()} answers; empty by default, as for the real adapters that have none. */
    final List<DoctorFinding> adapterFindings = new ArrayList<>();

    @Override
    public List<DoctorFinding> doctorFindings() {
        return List.copyOf(adapterFindings);
    }

    /** Registers static configuration facts for an already-{@link #addHandler}ed ref -- doc/specs/doctor.md "Adapter SPI". */
    void setHandlerDiagnostics(HandlerRef ref, HandlerDiagnostics diagnostics) {
        handlerDiagnostics.put(ref, diagnostics);
    }

    @Override
    public HandlerDiagnostics handlerDiagnostics(HandlerRef ref) {
        return handlerDiagnostics.getOrDefault(ref, HandlerDiagnostics.EMPTY);
    }

    // --- top support (doc/specs/top.md) -------------------------------------------------------

    private List<LoggerByteCount> byteCountsToReturn = List.of();
    private int installByteCountingCalls;

    /** What {@link #byteCounts()} returns from now on -- doc/specs/top.md "Adapter SPI". */
    void setByteCounts(List<LoggerByteCount> counts) {
        this.byteCountsToReturn = counts;
    }

    int installByteCountingCallCount() {
        return installByteCountingCalls;
    }

    @Override
    public void installByteCounting() {
        handlerInstallOrder.add("top");
        installByteCountingCalls++;
        if (throwOnInstallByteCounting) {
            throw new RuntimeException("simulated adapter failure for installByteCounting()");
        }
    }

    @Override
    public List<LoggerByteCount> byteCounts() {
        return byteCountsToReturn;
    }

    // --- environment report support (doc/specs/environment-report.md) ------------------------

    private BackendInfo backendInfoToReturn = BackendInfo.EMPTY;
    private boolean throwOnBackendInfo;

    /** What {@link #backendInfo()} returns from now on -- default {@link BackendInfo#EMPTY}. */
    void setBackendInfo(BackendInfo backendInfo) {
        this.backendInfoToReturn = backendInfo;
    }

    /** Makes every subsequent {@link #backendInfo()} call throw, to exercise chaos-case behavior. */
    void throwOnBackendInfo() {
        this.throwOnBackendInfo = true;
    }

    @Override
    public BackendInfo backendInfo() {
        if (throwOnBackendInfo) {
            throw new RuntimeException("simulated adapter failure for backendInfo()");
        }
        return backendInfoToReturn;
    }

    // --- storm detection support (doc/specs/storm-detection.md) -------------------------------

    private int installStormDetectionCalls;

    int installStormDetectionCallCount() {
        return installStormDetectionCalls;
    }

    @Override
    public void installStormDetection(StormObserver detector) {
        handlerInstallOrder.add("storm");
        installStormDetectionCalls++;
    }

    // --- handler-level install order (doc/specs/wildfly-deferred-handler-install.md) --------------

    private final List<String> handlerInstallOrder = new ArrayList<>();
    private boolean throwOnInstallByteCounting;

    /** The handler-level installs this adapter has been asked for, in call order: trim, top, storm, pipeline. */
    List<String> handlerInstallOrder() {
        return List.copyOf(handlerInstallOrder);
    }

    /** Makes every subsequent {@link #installByteCounting()} call throw, to exercise chaos-case behavior. */
    void throwOnInstallByteCounting() {
        this.throwOnInstallByteCounting = true;
    }

    @Override
    public void installTrimRendering(RuleGate gate) {
        handlerInstallOrder.add("trim");
    }

    /** Rule actions this fake refuses, with why -- doc/specs/rules-need-support.md R1. Empty: it applies both. */
    private final Map<String, RuleUnavailable> unavailableRuleActions = new LinkedHashMap<>();

    /** Makes this fake a framework that can't apply {@code action}, for {@code reason}. */
    void refuseRuleAction(String action, String reason) {
        unavailableRuleActions.put(action, new RuleUnavailable(reason));
    }

    @Override
    public Optional<RuleUnavailable> ruleUnavailable(String action) {
        return Optional.ofNullable(unavailableRuleActions.get(action));
    }

    @Override
    public void installRulePipeline(RuleGate gate) {
        handlerInstallOrder.add("pipeline");
    }
}
