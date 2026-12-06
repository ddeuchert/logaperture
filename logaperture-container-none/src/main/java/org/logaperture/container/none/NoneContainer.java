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
package org.logaperture.container.none;

import org.logaperture.bridge.Diagnostics;
import org.logaperture.core.ActiveLoggerFloor;
import org.logaperture.core.AggregateLevelControl;
import org.logaperture.core.AggregateLevelControl.ContextControl;
import org.logaperture.core.AuditLog;
import org.logaperture.core.BaselineRegistry;
import org.logaperture.core.CapabilityPolicy;
import org.logaperture.core.DefaultHandlerGroupRegistry;
import org.logaperture.core.DoctorService;
import org.logaperture.core.EnvironmentReportService;
import org.logaperture.core.FileStateStore;
import org.logaperture.core.HandlerBaselineRegistry;
import org.logaperture.core.HandlerFollowing;
import org.logaperture.core.HandlerLevelControlService;
import org.logaperture.core.HandlerOverrideRegistry;
import org.logaperture.core.LevelControlService;
import org.logaperture.core.LoggerOverrideChangeListener;
import org.logaperture.core.OverrideRegistry;
import org.logaperture.core.ResetEffect;
import org.logaperture.core.RuleService;
import org.logaperture.core.StormDetectionSwitch;
import org.logaperture.core.StormService;
import org.logaperture.core.SweepPolicy;
import org.logaperture.core.TopService;
import org.logaperture.core.VendorDefaults;
import org.logaperture.core.VendorStateTakeover;
import org.logaperture.core.spi.ContextHandle;
import org.logaperture.core.spi.LoggingAdapter;
import org.logaperture.core.spi.StateStore;

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Composition root for the plain {@code java -jar} container — "the
 * baseline, built first" (doc/logaperture-spec.md §4.6). Since
 * doc/specs/wildfly-support.md (Slice 1) it is multi-context aware: it owns
 * one {@link AggregateLevelControl}, the shared {@link StateStore}, and the
 * single expiry-sweep thread, and installs level control <em>per context</em>
 * ({@link #installContext}). For {@code none} there is only ever one context
 * ({@code "system"}); the machinery is shared with the container
 * integrations to come.
 *
 * <p>Per-context install does what it always did: capture baseline for every
 * known logger, resume this JVM's persisted state, wire the framework's own
 * reset event back into {@link LevelControlService#reapplyActiveOverrides},
 * and register the resulting service with the aggregate. Scheduling of the
 * expiry sweep lives here, not in {@code core} (per the spec, {@code core}
 * has no opinion about "when").
 */
public final class NoneContainer implements AutoCloseable {

    private final CapabilityPolicy policy;
    private final AuditLog auditLog;
    private final StateStore stateStore;
    private final AggregateLevelControl aggregate;
    private final ScheduledExecutorService sweeper;
    private final VendorDefaults vendorDefaults;

    public NoneContainer(CapabilityPolicy policy, AuditLog auditLog) {
        this(policy, auditLog, SweepPolicy.interval());
    }

    /** Package-visible so tests can use a short sweep interval instead of waiting on the real 30s one. */
    NoneContainer(CapabilityPolicy policy, AuditLog auditLog, Duration sweepInterval) {
        this(policy, auditLog, sweepInterval, VendorDefaults.none());
    }

    /**
     * @param vendorDefaults applied by every {@link #installContext} -- doc/specs/vendor-defaults.md
     */
    public NoneContainer(CapabilityPolicy policy, AuditLog auditLog, Duration sweepInterval,
            VendorDefaults vendorDefaults) {
        this(policy, auditLog, sweepInterval, vendorDefaults, true);
    }

    /**
     * @param stormDetectionEnabled storm detection's starting position, from the agent's
     *                              {@code --storm-detection} argument (doc/specs/
     *                              storm-detection-toggle.md T1, T2). The shorter constructors start
     *                              it enabled, as before, for the tests that use them.
     */
    public NoneContainer(CapabilityPolicy policy, AuditLog auditLog, Duration sweepInterval,
            VendorDefaults vendorDefaults, boolean stormDetectionEnabled) {
        this.policy = policy;
        this.auditLog = auditLog;
        this.vendorDefaults = Objects.requireNonNull(vendorDefaults, "vendorDefaults");
        this.stateStore = openStateStore();
        // doc/specs/export-round-trip.md: before any context resumes, the state entries this
        // vendor defaults file was exported from are handed over to it -- once per JVM, since
        // every context shares this one state file.
        takeOverExportedState();
        // No container to name -- the none baseline -- but the state file
        // fact is universal (doc/specs/environment-report.md "State file").
        this.aggregate = new AggregateLevelControl(null, Optional::empty,
                stateStore.location().map(Path::toString).orElse(null), () -> true, vendorDefaults,
                new StormDetectionSwitch(stormDetectionEnabled, policy, auditLog, principal(), stateStore));
        // doc/specs/storm-detection-toggle.md "Restart": a saved 'for'/'sticky' storm setting wins over
        // the agent argument (T14), applied once here, before any context installs. Never throws.
        aggregate.stormDetectionSwitch().resume(Instant.now());

        this.sweeper = Executors.newSingleThreadScheduledExecutor(NoneContainer::newDaemonThread);
        long intervalMillis = sweepInterval.toMillis();
        // The sweep runs on real time, so expiry counts down on the monotonic clock (doc/specs/hub.md #6).
        org.logaperture.core.MonotonicExpiry.enable();
        sweeper.scheduleAtFixedRate(this::sweepTick, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * One periodic tick: expire timed overrides, then re-apply any that a
     * framework reconfiguration overwrote (§15.5). Logback fires its own
     * reset event so the verification sweep is belt-and-suspenders here, but
     * §15.5 makes it a core invariant, not a per-container special case.
     */
    private void sweepTick() {
        Instant now = Instant.now();
        aggregate.sweepExpiredOverrides(now);
        aggregate.verificationSweep(now);
        // doc/specs/drop-rule.md "Periodic summary line" -- reuses this same tick rather than a
        // thread of its own.
        aggregate.reportDueDropSummaries(now);
    }

    /** The surface a control plane (JMX) binds to. */
    public AggregateLevelControl operations() {
        return aggregate;
    }

    /**
     * Builds, wires, and registers level control for one logging context:
     * eager baseline capture, resume of this JVM's persisted state,
     * reconfiguration re-application wiring, then {@link
     * AggregateLevelControl#register}.
     */
    public void installContext(ContextHandle handle) {
        install(handle, false);
    }

    /**
     * {@link #installContext}, for a context that appears <em>after</em> the container's own: one
     * the class-loader detector bound (doc/specs/class-loader-detector.md C6). It registers through
     * {@link AggregateLevelControl#addContext}, so every override already in force is re-broadcast
     * onto it and a redeployed webapp gets its overrides back without being asked.
     */
    public void adoptContext(ContextHandle handle) {
        install(handle, true);
    }

    /** Drops a context the detector bound (its framework shut down, or its webapp went away). */
    public void releaseContext(String stableKey) {
        aggregate.removeContext(stableKey);
    }

    private void install(ContextHandle handle, boolean late) {
        LoggingAdapter adapter = handle.adapter();

        BaselineRegistry baselines =
                new BaselineRegistry(vendorDefaults.loggerLevels(), vendorDefaults.loggerReasons());
        for (String name : adapter.knownLoggerNames()) {
            baselines.captureIfAbsent(name, adapter);
        }

        // Handler-side registries and service are built first, and the
        // logger-side OverrideRegistry before the LevelControlService that
        // owns it, so a LoggerOverrideChangeListener closing over both can
        // be constructed before LevelControlService itself needs one
        // (doc/specs/handler-floor-control.md "AUTO handler level",
        // "Recompute trigger" -- this container is the composition root that
        // wires the two services together; neither references the other's
        // type).
        OverrideRegistry overrides = new OverrideRegistry();
        HandlerBaselineRegistry handlerBaselines = new HandlerBaselineRegistry(vendorDefaults.handlers());
        HandlerOverrideRegistry handlerOverrides = new HandlerOverrideRegistry();
        DefaultHandlerGroupRegistry defaultHandlerGroup =
                new DefaultHandlerGroupRegistry(vendorDefaults.defaultHandlers().orElse(List.of()));
        ActiveLoggerFloor activeLoggerFloor = () -> List.copyOf(overrides.all().values());
        HandlerLevelControlService handlerService = new HandlerLevelControlService(
                adapter, handlerBaselines, handlerOverrides, defaultHandlerGroup, policy, auditLog, stateStore,
                principal(), "jmx", activeLoggerFloor);

        LoggerOverrideChangeListener autoRecomputeListener = handlerService::recomputeAuto;
        // doc/specs/default-handlers-follow.md: the same pairing, for set logger's followers.
        HandlerFollowing defaultHandlersFollow = handlerService::follow;
        LevelControlService service = new LevelControlService(
                adapter, baselines, overrides, policy, auditLog, stateStore, principal(), "jmx",
                autoRecomputeListener, defaultHandlersFollow);
        RuleService ruleService = new RuleService(adapter, policy, auditLog, stateStore, handle.stableKey(),
                principal(), "jmx");
        // doc/specs/drop-rule.md "Persistence" -- the first real caller of this primitive; a
        // persisted STICKY/unexpired-FOR Drop now actually resumes instead of being left "not
        // resumed" the way rule-pipeline-foundation.md's own slice always reported it.
        ruleService.registerDropSupport();
        // doc/specs/trim-rule.md "Persistence" -- same primitive, for a persisted Trim.
        ruleService.registerTrimSupport();

        // doc/specs/vendor-defaults.md "Install order": the vendor layer goes on after native
        // baseline capture (above) and before persisted state resumes on top of it (below).
        service.applyVendorDefaults(Instant.now());
        handlerService.applyVendorDefaults(Instant.now());
        ruleService.attachVendorRules(vendorDefaults.rules(),
                vendorDefaults.status() == VendorDefaults.Status.LOADED, Instant.now());

        try {
            // Per-entry failures are already isolated inside
            // resumeFromStateStore; this outer guard is defense in depth
            // against a StateStore whose loadAll() itself throws -- fail-open
            // (doc/logaperture-spec.md §9).
            int loggers = service.resumeFromStateStore(Instant.now());
            int handlers = handlerService.resumeFromStateStore(Instant.now());
            // doc/specs/drop-rule.md/trim-rule.md "Persistence" -- a persisted STICKY/unexpired-FOR
            // Drop or Trim now resumes as a live rule (both factories were registered just above).
            int rules = ruleService.resumeFromStateStore(Instant.now());
            aggregate.recordResume(auditLog, principal(), stateStore.location().map(Path::toString).orElse("state store"),
                    loggers, handlers, rules);
            // One AUTO recompute pass now that both halves have resumed --
            // doc/specs/handler-floor-control.md "AUTO handler level",
            // AUTO-5: an AUTO override's persisted level is a cache, never
            // trusted as current until this runs against the also-just-resumed
            // logger overrides.
            handlerService.recomputeAuto();
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to resume persisted overrides, continuing without them", e);
        }

        // What a reset would land on, for the fix `doctor` suggests for a level left on
        // (doc/specs/doctor-verbosity-fix.md D1).
        DoctorService doctorService = new DoctorService(adapter, policy, List::of,
                ResetEffect.resolver(overrides, baselines));
        TopService topService = new TopService(adapter, policy);
        StormService stormService = new StormService(adapter, policy, aggregate.stormDetectionSwitch());
        EnvironmentReportService environmentReportService = new EnvironmentReportService(adapter, policy);

        // doc/specs/persistence.md "Reconfiguration re-application": Logback's
        // own reset event (scan="true", JMXConfigurator, an explicit
        // context.reset()) is independent of which container hosts it.
        // doc/specs/handler-floor-control.md "Reconfiguration re-application"
        // extends the same hook to handler overrides. doc/specs/top.md
        // "Reconfiguration and lifecycle" extends it again, to re-confirm the
        // byte-counting wrap on whatever handler now exists.
        Runnable reapplyOnReset = () -> {
            for (String name : adapter.knownLoggerNames()) {
                baselines.captureIfAbsent(name, adapter);
            }
            service.reapplyActiveOverrides(adapter);
            handlerService.reapplyActiveOverrides(adapter);
            // Must run before topService.startMeasuring() below -- doc/specs/trim-rule.md
            // "Interaction with top": trim's formatter wrap installs inside top's, so top
            // measures the bytes actually written post-trim.
            ruleService.installTrimRendering();
            topService.startMeasuring();
            stormService.startDetection();
            ruleService.installPipeline();
        };
        adapter.onReset(reapplyOnReset);
        // doc/specs/log4j2-adapter.md A1, A2: a level changed natively against an active override (Spring's
        // logging.level, Actuator) is put back when it happens, audited, rebased as the logger's native
        // baseline, and warned about once a minute. Only the override check: not the whole re-apply (the
        // gate and wrappers are untouched by a level change) and not the vendor layer (the application's
        // own value wins over a vendor default).
        Runnable verifyOnNativeChange = () -> service.reassertAfterNativeChange(Instant.now());
        adapter.onNativeChange(verifyOnNativeChange);

        // doc/specs/trim-rule.md: same always-on-from-install discipline as top/storm/the rule
        // pipeline below, and must run first -- see the reapplyOnReset lambda's own comment.
        try {
            ruleService.installTrimRendering();
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to install trim rendering for this context, continuing without it", e);
        }
        // doc/specs/top.md: always-on from the moment this context comes up --
        // by the time an operator runs `logctl top`, the volume that mattered
        // already happened, so measurement can't start on demand.
        topService.startMeasuring();
        // doc/specs/storm-detection.md: same "always-on from context-install" discipline -- installed
        // whether or not storm detection is enabled, inert while it isn't (storm-detection-toggle.md T5). Guarded,
        // unlike topService.startMeasuring() above: this runs before aggregate.register() below, so
        // an uncaught throw here would drop this entire context's registration -- levels, handlers,
        // doctor and top included, not just storm tracking.
        try {
            stormService.startDetection();
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to arm storm detection for this context, continuing without it", e);
        }
        // doc/specs/rule-pipeline-foundation.md: same always-on-from-install discipline, same guard
        // -- an uncaught throw here would drop this entire context's registration otherwise.
        try {
            ruleService.installPipeline();
        } catch (RuntimeException e) {
            Diagnostics.warn("failed to install the rule pipeline for this context, continuing without it", e);
        }

        ContextControl control = new ContextControl(handle, service, handlerService, doctorService, topService,
                stormService, ruleService, environmentReportService);
        if (late) {
            aggregate.addContext(control);
        } else {
            aggregate.register(control);
        }
    }

    /**
     * Opens this JVM's {@link FileStateStore}, degrading to {@link
     * StateStore#noOp()} for this JVM's entire lifetime on any failure to
     * do so — fail-open, per doc/logaperture-spec.md §9.
     */
    private static StateStore openStateStore() {
        if (org.logaperture.core.ManagedMode.isManaged()) {
            // doc/specs/hub.md S6, #15: a managed node's settings come only from its hub; any state file is left alone.
            return StateStore.noOp();
        }
        try {
            return FileStateStore.open();
        } catch (FileStateStore.InstanceLockedException e) {
            Diagnostics.warn(
                    "this JVM's working-directory identity is already locked by live process pid="
                            + e.holderPid() + " -- degrading to session-only persistence for this JVM's lifetime. "
                            + "Set -Dlogaperture.instanceId=<unique-id> to disambiguate.", e);
            return StateStore.noOp();
        } catch (IOException e) {
            Diagnostics.warn(
                    "failed to open the persistent state store, degrading to session-only "
                            + "persistence for this JVM's lifetime", e);
            return StateStore.noOp();
        }
    }

    private static Thread newDaemonThread(Runnable task) {
        Thread thread = new Thread(task, "logaperture-expiry-sweep");
        thread.setDaemon(true); // never blocks JVM shutdown -- production never explicitly stops this
        return thread;
    }

    /** §9.7's principal for this slice — the JVM's own account name, matching the audit-trail field this feeds. */
    private void takeOverExportedState() {
        try {
            VendorStateTakeover.run(vendorDefaults, stateStore, auditLog, principal(), Instant.now());
        } catch (RuntimeException e) {
            // Fail-open (doc/logaperture-spec.md §9): the state file then resumes in full, as before.
            Diagnostics.warn("failed to hand exported sticky settings over to the vendor defaults "
                    + "file, resuming them as usual", e);
        }
    }

    private static String principal() {
        return System.getProperty("user.name", "unknown");
    }

    /**
     * Stops the expiry sweep, unregisters every context's reset listener,
     * and releases the state store's lock. Production keeps a {@code
     * NoneContainer} for the JVM's lifetime and never calls this; tests use
     * it to tear down cleanly between cases.
     */
    @Override
    public void close() {
        // Plain shutdown(), not shutdownNow(): an in-flight sweep is left to
        // finish its current persist() undisturbed rather than interrupted
        // mid-write.
        sweeper.shutdown();
        try {
            sweeper.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        for (ContextControl context : aggregate.contexts()) {
            context.handle().adapter().clearResetListener();
            context.handle().adapter().clearNativeChangeListener();
        }

        if (stateStore instanceof Closeable closeable) {
            try {
                closeable.close();
            } catch (IOException e) {
                // Best effort -- the OS releases the lock at process exit regardless.
            }
        }
    }
}
