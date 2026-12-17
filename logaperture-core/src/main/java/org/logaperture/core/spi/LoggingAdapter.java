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
package org.logaperture.core.spi;

import org.logaperture.api.BackendInfo;
import org.logaperture.api.DoctorFinding;
import org.logaperture.api.HandlerDiagnostics;
import org.logaperture.api.HandlerFloor;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.Level;
import org.logaperture.api.LoggerByteCount;
import org.logaperture.api.Storm;
import org.logaperture.core.RuleGate;
import org.logaperture.core.StormObserver;

import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;

/**
 * The one extension point {@code core} defines into a real logging
 * framework — see doc/logaperture-spec.md §4.6. Everything in {@code
 * logaperture-core} is written and tested against this interface alone;
 * {@code logaperture-adapter-logback} and {@code logaperture-adapter-jul}
 * are the modules allowed to implement it with real framework calls.
 *
 * <p>Deliberately four logger methods, no {@code includeChildren} parameter
 * here: a caller targeting a logger and its descendants does so with a
 * trailing-wildcard pattern (doc/specs/pattern-level-targeting.md), resolved
 * against already-known names by {@code core}'s own {@code NameFilter} —
 * pure string logic, not the adapter's job. Keeps the adapter a dumb
 * per-logger getter/setter. The handler methods
 * below (doc/specs/handler-floor-control.md "Adapter SPI") follow the same
 * discipline: no tier/reason/lifetime knowledge here, that's {@code core}'s.
 */
public interface LoggingAdapter {

    /** Every logger name the underlying framework currently knows about. */
    List<String> knownLoggerNames();

    /**
     * The framework's own configured level for this logger, as a
     * side-effecting "observe" (matching frameworks like Logback, where
     * asking about a logger by name creates it if it doesn't exist yet —
     * see doc/specs/level-control.md's "Known" state).
     *
     * @return the explicit level, or empty if the logger inherits (has no
     *         explicit level of its own)
     */
    Optional<Level> configuredLevel(String loggerName);

    /** The level actually in effect right now, after hierarchy resolution. */
    Level effectiveLevel(String loggerName);

    /**
     * Applies a level to this logger. {@code null} clears back to
     * inherited. Must be safely re-invokable — see the re-appliability note
     * in doc/specs/level-control.md.
     */
    void applyLevel(String loggerName, Level level);

    /**
     * An opaque handle on the framework's own configured level for this logger, for a level the
     * API cannot name (Log4j 2's {@code FATAL}, a custom level): read by {@code core} together with
     * {@link #configuredLevel} when it captures a baseline, and handed back only to
     * {@link #restoreLevel} (doc/specs/native-level-baseline.md N1). Default {@code null}: the API level
     * says it all, as on Logback and JUL.
     */
    default Object nativeLevelToken(String loggerName) {
        return null;
    }

    /**
     * Puts a baseline back: {@code level} is what {@code core} captured from {@link #configuredLevel}
     * and {@code token} what it captured from {@link #nativeLevelToken} (or {@code null}). Called only
     * where a baseline is written back (reset, expiry, undo, stop), never for an override or a vendor
     * level, so an adapter may use the token to restore the exact native level. It must apply
     * {@code level} when the token no longer matches it (N2). Default: {@link #applyLevel}.
     */
    default void restoreLevel(String loggerName, Level level, Object token) {
        applyLevel(loggerName, level);
    }

    /**
     * Registers {@code listener} to run after this adapter's underlying
     * framework completes a reconfiguration that may have discarded
     * previously-applied levels (doc/specs/persistence.md's "Reconfiguration
     * re-application"; doc/logaperture-spec.md §4.3's "Reconfiguration
     * hook" row). Default no-op — the {@code none} container's own baseline
     * has no such event of its own (confirmed by the M0 spike), and a
     * future adapter for a framework with no reconfiguration hook of its
     * own (e.g. JUL, per §4.3) can rely on this default rather than
     * throwing.
     *
     * <p>Callers may register at most one listener; a second call replaces
     * the first rather than fanning out to both, since this slice has
     * exactly one caller (the composition root, once, at install time).
     */
    default void onReset(Runnable listener) {
        // no-op by default
    }

    /**
     * Unregisters the listener most recently passed to {@link #onReset}, if
     * any. Default no-op. Called by the composition root when an {@code
     * Installation} is closed, so a torn-down installation's listener
     * doesn't keep firing against a shared static context that a later
     * {@code install()} call reuses (doc/specs/persistence.md's review:
     * repeated install()/close() cycles must not accumulate listeners).
     */
    default void clearResetListener() {
        // no-op by default
    }

    /**
     * Registers {@code listener} to run when something other than this adapter changed a level in the
     * underlying framework without reconfiguring it: Spring Boot's {@code logging.level} applied after
     * its configuration swap, an Actuator {@code POST /actuator/loggers/...}, application code calling the
     * framework's own level API (doc/specs/log4j2-adapter.md A1, spike SB6, SB7). The caller compares each
     * active override with the level now in force and puts back any that differ, so an override holds until
     * it is reset or expires (§5, §15.5) at the moment of the change, not at the next sweep.
     *
     * <p>Must not run for the adapter's own {@link #applyLevel}, and must not run once the framework is
     * stopping. Default no-op: a framework with no event for this (Logback, JUL) is covered by the periodic
     * verification sweep alone. At most one listener; a second call replaces the first, like {@link #onReset}.
     */
    default void onNativeChange(Runnable listener) {
        // no-op by default
    }

    /** Unregisters the listener most recently passed to {@link #onNativeChange}, if any. Default no-op. */
    default void clearNativeChangeListener() {
        // no-op by default
    }

    /**
     * Registers {@code listener} to run whenever this adapter renames a live
     * handler's {@link HandlerRef} in place — today, only {@code
     * JulLoggingAdapter} promoting an identity-token ref to a resolved
     * configured name (doc/specs/handler-floor-control.md "Resume resilience
     * and baseline-key migration", issue #29). The listener is called with
     * {@code (oldRef, newRef)} after the adapter's own bookkeeping has moved
     * on to {@code newRef}, so a caller that keys anything by {@link
     * HandlerRef} (a baseline, an override) can migrate that key in the same
     * step rather than being left pointing at a ref the adapter no longer
     * recognises as current. Default no-op — an adapter whose refs never
     * change after minting (Logback, {@code none}, and JUL itself when no
     * name resolver is in play) never fires this.
     *
     * <p>Callers may register at most one listener; a second call replaces
     * the first, same discipline as {@link #onReset} (one composition root,
     * once, at install time).
     */
    default void onHandlerRenamed(BiConsumer<HandlerRef, HandlerRef> listener) {
        // no-op by default
    }

    /**
     * Unregisters the listener most recently passed to {@link
     * #onHandlerRenamed}, if any. Default no-op, mirroring {@link
     * #clearResetListener}.
     */
    default void clearHandlerRenameListener() {
        // no-op by default
    }

    /**
     * Whether this adapter's handlers have a level of their own at all —
     * doc/specs/handler-floor-control.md "Logback / none": {@code false}
     * (the default) makes {@code logctl handler} a documented no-op rather
     * than silently tracking an override against a name that means nothing
     * to this framework. {@code true} for the JBoss LogManager / JUL
     * adapter; Logback and {@code none} keep the default.
     */
    default boolean hasHandlerLevels() {
        return false;
    }

    /**
     * Set when the backend will not emit this logger's effective level because it enforces a floor
     * less verbose than it (doc/specs/quarkus-support.md, "Min-level honesty"): the most verbose
     * level it will emit, and where known what to change to lower the floor. Empty when there is no
     * such floor, which is every backend but JBoss LogManager under a framework that sets one, and
     * the default.
     */
    default Optional<LevelFloorInfo> levelFloor(String loggerName) {
        return Optional.empty();
    }

    /**
     * The handlers on {@code loggerName}'s path to the root whose own level
     * is stricter than {@code target} — doc/specs/handler-floor-control.md
     * "Adapter SPI". Default empty, for a framework whose handlers have no
     * level of their own (Logback, {@code none}). A {@code null} {@code
     * target} ("back to inherited") is not a raise, so it yields an empty
     * list.
     */
    default List<HandlerFloor> handlerFloorsBelow(String loggerName, Level target) {
        return List.of();
    }

    /**
     * The identified handler's current level, or empty if this adapter's
     * handlers have no level of their own, or {@code ref} no longer resolves
     * to a live handler. Default empty.
     */
    default Optional<Level> handlerLevel(HandlerRef ref) {
        return Optional.empty();
    }

    /**
     * Sets the identified handler's level, returning its prior level —
     * empty if it had none, or if this adapter's handlers have no level of
     * their own (in which case nothing is changed). Default no-op.
     *
     * @throws UnknownHandlerException if {@code ref} does not resolve to a
     *                                 live handler in any managed context,
     *                                 for an adapter whose handlers do have
     *                                 a level
     */
    default Optional<Level> setHandlerLevel(HandlerRef ref, Level level) {
        return Optional.empty();
    }

    /**
     * Every handler currently <em>addressable</em> by a user. Used to
     * validate a {@code logctl handler <name>} argument and list known
     * names on a mismatch. Default empty. May include the reserved {@link
     * HandlerRef#ALL_HANDLERS} as a member, or — WildFly under JBoss
     * LogManager — return {@code List.of(HandlerRef.ALL_HANDLERS)} alone,
     * suppressing the real handlers entirely (doc/specs/
     * handler-floor-control.md "Adapter SPI", issue #13 Decision #1).
     */
    default List<HandlerRef> knownHandlers() {
        return List.of();
    }

    /**
     * Whether {@code ref} names a live handler only by an identity that changes on every restart
     * -- WildFly's {@code <class>@<idhash>} token for a handler its configuration doesn't name.
     * Such a ref still resolves (fan-out and {@code doctor} pass it back), but a user must not
     * type it (doc/specs/handler-floor-control.md, issue #417): core refuses it as unknown before
     * a set checks anything else. Default false, for an adapter whose every ref is stable.
     */
    default boolean isUnstableRef(HandlerRef ref) {
        return false;
    }

    /**
     * Every real handler this adapter can act on right now — what {@link
     * HandlerRef#ALL_HANDLERS} fans out over, and what a per-handler
     * baseline is captured against (doc/specs/handler-floor-control.md
     * "Adapter SPI", issue #13 Decision #1). Unlike {@link
     * #knownHandlers()}, never collapsed or suppressed: an adapter that
     * hides its reals from the user still needs this list internally.
     * Default: same as {@link #knownHandlers()}.
     */
    default List<HandlerRef> realHandlers() {
        return knownHandlers();
    }

    /**
     * The subset of {@link #realHandlers()} directly attached to the root
     * logger — doc/specs/handler-floor-control.md "Deterministic
     * initial-membership rule", issue #28: one of the facts {@code
     * DEFAULT_HANDLERS}'s selection rule needs and only the adapter can
     * answer (root attachment is a hierarchy fact, not a per-handler
     * diagnostic). Default empty, for a framework this adapter can't
     * introspect at all.
     */
    default List<HandlerRef> handlersOnRoot() {
        return List.of();
    }

    /**
     * The real handlers a record from {@code loggerName} reaches: those attached to it and to each
     * parent up to the root, stopping where a logger doesn't pass records to its parent's handlers.
     * Never collapsed to {@link HandlerRef#ALL_HANDLERS}, unlike {@link #handlerFloorsBelow} -- what
     * {@code set logger} asks to find the default handlers on a raised logger's path (doc/specs/
     * default-handlers-follow.md "Which handlers follow"). Default empty, for a framework whose
     * handlers have no level of their own.
     */
    default List<HandlerRef> handlersOnPath(String loggerName) {
        return List.of();
    }

    /**
     * Best-effort static facts about {@code ref}'s own configuration — file
     * size caps, backup counts, autoflush, target path — for {@code
     * doctor}'s checks (doc/specs/doctor.md "Adapter SPI"). Never a level;
     * only called when {@code ref} resolves to a live handler. Default:
     * {@link HandlerDiagnostics#EMPTY}, for an adapter/handler this concept
     * doesn't apply to at all.
     */
    default HandlerDiagnostics handlerDiagnostics(HandlerRef ref) {
        return HandlerDiagnostics.EMPTY;
    }

    /**
     * Findings only this adapter can make, appended to {@code doctor}'s own for this context (doc/specs/
     * log4j2-adapter.md Slice 7, D7-5): a backend limit that is not about any handler or logger. Default
     * none. Called on every {@code doctor} run, so it must be cheap and must not change anything.
     */
    default List<DoctorFinding> doctorFindings() {
        return List.of();
    }

    /**
     * Installs render-stage byte counting on every persistent handler this
     * adapter can act on right now, attributing each counted record's bytes
     * to its originating logger name — doc/specs/top.md "Adapter SPI".
     * Idempotent: safe to call again (a context-install retry, or {@code
     * core}'s periodic re-verification standing in for a reconfiguration
     * hook this framework doesn't have — doc/specs/top.md "Reconfiguration
     * and lifecycle") without double-counting or losing prior totals for a
     * handler that's already wrapped. Default no-op, for a framework this
     * slice doesn't instrument (Logback, {@code none}).
     */
    default void installByteCounting() {
        // no-op by default
    }

    /**
     * Byte-count totals accumulated since {@link #installByteCounting()} was
     * first called, one entry per logger name that has emitted at least one
     * counted byte. Default empty.
     */
    default List<LoggerByteCount> byteCounts() {
        return List.of();
    }

    /**
     * Best-effort name/version of the logging backend this adapter fronts —
     * for {@code logctl env} (doc/specs/environment-report.md "Adapter /
     * container SPI"). Never a level. Default {@link BackendInfo#EMPTY}; a
     * real adapter overrides with what it can cheaply resolve (a manifest
     * attribute or a well-known class's package version), never by loading a
     * class it wouldn't otherwise touch.
     */
    default BackendInfo backendInfo() {
        return BackendInfo.EMPTY;
    }

    /**
     * Installs an always-on gate-stage observer on every context this
     * adapter can act on right now, feeding each candidate log event to
     * {@code detector} reduced to a framework-independent observation —
     * doc/specs/storm-detection.md "Adapter SPI". The observer MUST NOT deny
     * any event: it returns exactly the result the framework would have
     * produced without it, chaining to any filter already installed.
     * Idempotent: safe to call again (context-install retry, or {@code
     * core}'s periodic re-verification standing in for a reconfiguration
     * hook this framework doesn't have) without installing a second observer
     * or losing state -- judged over the whole chain of LogAperture's own
     * filters, not just the outermost one, since {@link #installRulePipeline}'s
     * filter shares the attach point (doc/specs/rule-pipeline-foundation.md
     * "Canonical filter layering", issue #145). Default no-op, for a
     * framework this slice doesn't instrument (Logback, {@code none}).
     */
    default void installStormDetection(StormObserver detector) {
        // no-op by default
    }

    /**
     * Everything the detector has accumulated — one entry per fingerprint
     * that reached storm state. Default empty.
     */
    default List<Storm> storms() {
        return List.of();
    }

    /**
     * Installs the gate-stage rule filter on every handler this adapter can
     * act on right now, evaluating each candidate event against {@code
     * gate} — doc/specs/rule-pipeline-foundation.md "Relationship to the
     * storm-detection filter", doc/specs/drop-rule.md "Evaluation" (which
     * gives this filter its first real, denying verdict via {@link Drop}).
     * A deliberately <b>separate</b> filter from {@link
     * #installStormDetection}'s. Chains any filter that isn't LogAperture's
     * own; the two LogAperture filters are instead kept in one canonical
     * layering, this one outermost so a denied event never reaches storm
     * detection's counters (doc/specs/drop-rule.md Decision #3), whatever
     * order the two are installed in (doc/specs/rule-pipeline-foundation.md
     * "Canonical filter layering", issue #145). Idempotent, re-armed the same
     * way {@link #installStormDetection} is. Default no-op, for a framework
     * this slice doesn't instrument (Logback, {@code none}).
     */
    default void installRulePipeline(RuleGate gate) {
        // no-op by default
    }

    /**
     * Installs the render-stage trim seam on every persistent handler this
     * adapter can act on right now, applying whatever {@link
     * org.logaperture.core.TrimDecision} {@code gate}'s cached verdict
     * carries for a given record — doc/specs/trim-rule.md "Evaluation".
     * Text formatters only in this slice; a structured formatter is left
     * untouched (doc/specs/trim-rule.md "Text formatters only",
     * <a href="https://github.com/ddeuchert/logaperture/issues/83">#83</a>).
     * Never mutates the shared framework record — a matching event is
     * formatted from a private copy, or, if no safe copy can be made, this
     * fails open and formats the record untouched (doc/spikes/
     * rule-pipeline.md "Design consequences" #5). Must be installed
     * <em>before</em> {@link #installByteCounting()} on every call site so
     * {@code top} measures the bytes actually written post-trim (doc/specs/
     * trim-rule.md "Interaction with top"); idempotent either way. Default
     * no-op, for a framework this slice doesn't instrument (Logback, {@code
     * none}).
     */
    default void installTrimRendering(RuleGate gate) {
        // no-op by default
    }

    /**
     * Whether this adapter applies rules of {@code action} ({@code drop}, {@code trim}): empty when it does, else
     * why not -- doc/specs/rules-need-support.md R1. Asked before a rule is accepted, so {@code add rule} refuses a
     * rule nothing can apply instead of storing one that does nothing. Default: no rule is applied, which is right
     * for any adapter that keeps {@link #installRulePipeline}'s and {@link #installTrimRendering}'s no-op defaults;
     * an adapter that overrides them overrides this too.
     */
    default Optional<RuleUnavailable> ruleUnavailable(String action) {
        return Optional.of(new RuleUnavailable("this logging framework doesn't apply rules"));
    }
}
