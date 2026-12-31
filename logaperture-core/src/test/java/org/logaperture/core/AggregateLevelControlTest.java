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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.logaperture.api.BackendInfo;
import org.logaperture.api.CompiledMatchers;
import org.logaperture.api.DoctorFinding;
import org.logaperture.api.EnvironmentReport;
import org.logaperture.api.HandlerLevelOverride;
import org.logaperture.api.HandlerRef;
import org.logaperture.api.Level;
import org.logaperture.api.LevelOverride;
import org.logaperture.api.LogRule;
import org.logaperture.api.LoggerByteCount;
import org.logaperture.api.LoggerInfo;
import org.logaperture.api.RuleAttachOptions;
import org.logaperture.api.RuleResetOutcome;
import org.logaperture.api.SetHandlerLevelOptions;
import org.logaperture.api.SetLevelOptions;
import org.logaperture.api.SetLevelResult;
import org.logaperture.api.Severity;
import org.logaperture.core.AggregateLevelControl.ContextControl;
import org.logaperture.core.spi.ContextHandle;
import org.logaperture.core.spi.StateStore;
import org.logaperture.core.spi.UnknownHandlerException;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The multi-context fan-out logic — see doc/specs/wildfly-support.md, Slice
 * 1's "Testing". Exercised with fake contexts even though {@code none}
 * never produces more than one.
 */
class AggregateLevelControlTest {

    private StateStore sharedStore;
    private InMemoryAuditLog auditLog;
    private AggregateLevelControl aggregate;

    @BeforeEach
    void setUp() {
        sharedStore = new InMemoryStateStore();
        auditLog = new InMemoryAuditLog();
        aggregate = new AggregateLevelControl();
        org.logaperture.core.loader.BindFailuresFixture.clear();
        // The test JVM's own -javaagent entries are not what these tests are about.
        aggregate.useAgentOrderCheck(agentOrderCheck());
    }

    @Test
    void recordResume_namesTheStateFileAsAFile() {
        // Issue #137: printed as file=<path>, not logger=<path>.
        aggregate.recordResume(auditLog, "alice", "/work/state.yaml", 2, 1, 0);

        assertEquals(1, auditLog.records().size());
        AuditRecord record = auditLog.records().get(0);
        assertEquals("/work/state.yaml", record.loggerName());
        assertEquals(AuditRecord.Target.FILE, record.target());
    }

    private static AgentOrderCheck agentOrderCheck(String... arguments) {
        return new AgentOrderCheck(() -> List.of(arguments), Optional.empty(), Path.of("/work"));
    }

    private final class Ctx {
        final FakeLoggingAdapter adapter = new FakeLoggingAdapter(Level.INFO);
        final LevelControlService service;
        final HandlerLevelControlService handlerService;
        final DoctorService doctorService;
        final TopService topService;
        final StormDetector stormDetector = new StormDetector(3, Duration.ofSeconds(10), Duration.ofSeconds(60),
                4_000, 100, 8 * 1024);
        final StormService stormService;
        final RuleService ruleService;
        final EnvironmentReportService environmentReportService;
        final ContextControl control;

        Ctx(String key) {
            this(key, CapabilityPolicy.allowAll());
        }

        Ctx(String key, CapabilityPolicy policy) {
            this(key, policy, "jmx");
        }

        Ctx(String key, CapabilityPolicy policy, String source) {
            this(key, policy, source, false);
        }

        /** @param wired the two services wired together as a container wires them (AUTO, following) */
        Ctx(String key, CapabilityPolicy policy, String source, boolean wired) {
            OverrideRegistry overrides = new OverrideRegistry();
            ActiveLoggerFloor activeLoggerFloor = () -> List.copyOf(overrides.all().values());
            handlerService = new HandlerLevelControlService(adapter, new HandlerBaselineRegistry(),
                    new HandlerOverrideRegistry(), new DefaultHandlerGroupRegistry(), policy, auditLog, sharedStore,
                    "alice", "jmx", activeLoggerFloor);
            LoggerOverrideChangeListener recompute = wired ? handlerService::recomputeAuto
                    : LoggerOverrideChangeListener.NONE;
            HandlerFollowing follow = wired ? handlerService::follow : HandlerFollowing.NONE;
            service = new LevelControlService(adapter, new BaselineRegistry(), overrides,
                    policy, auditLog, sharedStore, "alice", source, recompute, follow);
            doctorService = new DoctorService(adapter, policy);
            topService = new TopService(adapter, policy);
            stormService = new StormService(adapter, policy, stormDetector);
            ruleService = new RuleService(adapter, policy, auditLog, sharedStore, key, "alice", "jmx");
            environmentReportService = new EnvironmentReportService(adapter, policy);
            control = new ContextControl(ContextHandle.of(key, key, adapter), service, handlerService,
                    doctorService, topService, stormService, ruleService, environmentReportService);
        }

        void stormBurst(String loggerName, int times) {
            for (int i = 0; i < times; i++) {
                stormDetector.observe(new StormObservation(loggerName, Level.ERROR, null, "boom " + loggerName,
                        false, null, () -> "rendered", Instant.now()));
            }
        }
    }

    // --- the default handlers follow set logger (doc/specs/default-handlers-follow.md) ----------

    @Test
    void setLogger_followHandlers_eachContextFollowsOnItsOwn_reportedOnceByName() {
        Ctx system = new Ctx("system", CapabilityPolicy.allowAll(), "jmx", true);
        Ctx app = new Ctx("myapp.war", CapabilityPolicy.allowAll(), "jmx", true);
        HandlerRef console = new HandlerRef("CONSOLE");
        for (Ctx ctx : List.of(system, app)) {
            ctx.adapter.addKnownLogger("com.acme");
            ctx.adapter.addHandler(console, Level.INFO, "com.acme");
            ctx.adapter.attachToRoot(console);
        }
        aggregate.addContext(system.control);
        aggregate.addContext(app.control);

        SetLevelResult result = aggregate.setLogger("com.acme", Level.DEBUG,
                SetLevelOptions.defaults().withFollowHandlers(true));

        assertEquals(List.of(console), result.following().stream().map(f -> f.handlerRef()).toList());
        assertTrue(result.blockingHandlers().isEmpty());
        assertEquals(Optional.of(Level.DEBUG), system.adapter.handlerLevel(console));
        assertEquals(Optional.of(Level.DEBUG), app.adapter.handlerLevel(console));

        aggregate.resetLogger("com.acme", false);
        assertEquals(Optional.of(Level.INFO), system.adapter.handlerLevel(console));
        assertEquals(Optional.of(Level.INFO), app.adapter.handlerLevel(console));
    }

    // --- set logger --force (doc/specs/set-logger-force.md) -------------------------------------

    @Test
    void setLogger_force_eachContextForcesItsOwnDescendants_reportedOnceByName() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.setConfiguredLevel("com.acme.other", Level.INFO);
        app.adapter.setConfiguredLevel("com.acme.other", Level.WARN);
        app.adapter.setConfiguredLevel("com.acme.appOnly", Level.ERROR);
        aggregate.addContext(system.control);
        aggregate.addContext(app.control);

        SetLevelResult result = aggregate.setLogger("com.acme", Level.TRACE,
                SetLevelOptions.defaults().withForce(true));

        List<String> reported = result.overrides().stream().map(LevelOverride::loggerName).toList();
        assertEquals("com.acme", reported.get(0), "the target first");
        assertEquals(java.util.Set.of("com.acme", "com.acme.other", "com.acme.appOnly"), java.util.Set.copyOf(reported));
        assertEquals(3, reported.size(), "com.acme.other once, though both contexts forced it");
        assertEquals(Level.TRACE, system.adapter.effectiveLevel("com.acme.other"));
        assertEquals(Level.TRACE, app.adapter.effectiveLevel("com.acme.appOnly"));

        aggregate.resetLogger("com.acme", false);
        assertEquals(Level.WARN, app.adapter.effectiveLevel("com.acme.other"), "each context back to its own level");
    }

    // --- listLoggers ------------------------------------------------------------------------------

    @Test
    void listLoggers_concatenatesEveryContext_taggedWithItsContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.addKnownLogger("com.shared.Util");
        system.adapter.addKnownLogger("org.jboss.as.server");
        app.adapter.addKnownLogger("com.shared.Util");
        app.adapter.addKnownLogger("com.myapp.Worker");
        aggregate.register(system.control);
        aggregate.register(app.control);

        List<LoggerInfo> rows = aggregate.listLoggers(null);

        assertEquals(2, rows.stream().filter(r -> r.name().equals("com.shared.Util")).count(),
                "a name present in both contexts produces two rows");
        assertTrue(rows.stream().anyMatch(r -> r.name().equals("org.jboss.as.server") && r.context().equals("system")));
        assertTrue(rows.stream().anyMatch(r -> r.name().equals("com.myapp.Worker") && r.context().equals("myapp.war")));
        assertTrue(rows.stream().allMatch(r -> r.context() != null), "every row is tagged with its context");
    }

    // --- setLogger / resetLevel / resetAll broadcast --------------------------------------------

    @Test
    void setLevel_broadcastsToEveryContext_creatingTheLoggerWhereAbsent() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.addKnownLogger("com.shared.Util"); // known only in system
        aggregate.register(system.control);
        aggregate.register(app.control);

        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.defaults());

        assertEquals(Level.DEBUG, system.adapter.effectiveLevel("com.shared.Util"));
        assertEquals(Level.DEBUG, app.adapter.effectiveLevel("com.shared.Util"),
                "broadcast created and set the logger in the context that did not know it");
    }

    @Test
    void setLevel_blockingHandlers_keepsTheStricterFloorAcrossContextsSharingARef() {
        // Code-review finding: two contexts collapsing to the same
        // ALL_HANDLERS ref (doc/specs/handler-floor-control.md Decision #7)
        // can legitimately report different currentLevels -- the old
        // putIfAbsent-based union silently dropped whichever context wasn't
        // first, understating the real block.
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.addKnownLogger("com.shared.Util");
        app.adapter.addKnownLogger("com.shared.Util");
        system.adapter.addHandlerWithPerTargetLevel(HandlerRef.ALL_HANDLERS, Level.INFO, "com.shared.Util");
        app.adapter.addHandlerWithPerTargetLevel(HandlerRef.ALL_HANDLERS, Level.WARN, "com.shared.Util"); // stricter
        aggregate.register(system.control);
        aggregate.register(app.control);

        var result = aggregate.setLogger("com.shared.Util", Level.TRACE, SetLevelOptions.defaults());

        assertEquals(1, result.blockingHandlers().size());
        assertEquals(Level.WARN, result.blockingHandlers().get(0).currentLevel(),
                "the stricter of the two contexts' readings, not whichever was registered first");
    }

    @Test
    void resetLevel_revertsInEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.defaults());

        aggregate.resetLogger("com.shared.Util", false);

        assertEquals(Level.INFO, system.adapter.effectiveLevel("com.shared.Util"));
        assertEquals(Level.INFO, app.adapter.effectiveLevel("com.shared.Util"));
    }

    @Test
    void resetAllLoggers_revertsEveryOverrideInEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setLogger("com.a.One", Level.DEBUG, SetLevelOptions.defaults());
        aggregate.setLogger("com.b.Two", Level.TRACE, SetLevelOptions.defaults());

        aggregate.resetAllLoggers(false);

        for (Ctx c : List.of(system, app)) {
            assertEquals(Level.INFO, c.adapter.effectiveLevel("com.a.One"));
            assertEquals(Level.INFO, c.adapter.effectiveLevel("com.b.Two"));
        }
    }

    // --- a typed handler ref the broadcast can't use (issue #417) ------------------------------

    @Test
    void setHandlerLevel_anUnstableRef_isUnknown_evenWithoutTheGrant_andCapturesNoBaseline() {
        HandlerRef token = new HandlerRef("ConsoleHandler@1a2b3c");
        Ctx system = new Ctx("system", CapabilityPolicy.denyAll());
        Ctx app = new Ctx("myapp.war", CapabilityPolicy.denyAll());
        system.adapter.addHandler(token, Level.INFO);
        system.adapter.markUnstable(token);
        aggregate.register(system.control);
        aggregate.register(app.control);

        assertThrows(UnknownHandlerException.class,
                () -> aggregate.setHandlerLevel(token, Level.TRACE, SetHandlerLevelOptions.defaults()));
        assertThrows(UnknownHandlerException.class,
                () -> aggregate.setHandlerAuto(token, SetHandlerLevelOptions.defaults()),
                "auto too, though the other context, which doesn't have it, would just do nothing");

        assertEquals(Level.INFO, system.adapter.handlerLevel(token).orElseThrow());
    }

    @Test
    void resetAllLoggersAndResetAllHandlers_revertBothInEveryContext() {
        // doc/specs/reset-command-surface.md drops the combined resetAll() --
        // logctl reset loggers and logctl reset handlers are two separate
        // calls now, so this exercises both rather than one combined one.
        Ctx system = new Ctx("system");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.setLogger("com.a.One", Level.DEBUG, SetLevelOptions.defaults());
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());

        aggregate.resetAllLoggers(false);
        aggregate.resetAllHandlers(false);

        assertEquals(Level.INFO, system.adapter.effectiveLevel("com.a.One"));
        assertEquals(Level.INFO, system.adapter.handlerLevel(console).orElseThrow());
    }

    // --- diagnose (doc/specs/doctor.md) --------------------------------------------------------

    @Test
    void diagnose_concatenatesEveryContext_taggedWithItsContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);

        List<DoctorFinding> findings = aggregate.diagnose();

        assertTrue(findings.stream().anyMatch(f -> "system".equals(f.context())));
        assertTrue(findings.stream().anyMatch(f -> "myapp.war".equals(f.context())));
        assertTrue(findings.stream().allMatch(f -> f.context() != null), "every row is tagged with its context");
    }

    @Test
    void diagnose_frameworksFoundButNotBound_appearWithNoContext() {
        aggregate.register(new Ctx("system").control);
        org.logaperture.core.loader.BindFailuresFixture.record();

        List<DoctorFinding> findings = aggregate.diagnose();

        DoctorFinding row = findings.stream().filter(f -> "log4j2.version".equals(f.check())).findFirst().orElseThrow();
        assertEquals(null, row.context());
        assertTrue(findings.stream().anyMatch(f -> "system".equals(f.context())), "the contexts' own rows are still there");
        org.logaperture.core.loader.BindFailuresFixture.clear();
    }

    // --- diagnose: -javaagent ordering (doc/specs/doctor-agent-order.md) ------------------------

    @Test
    void diagnose_agentOrderRows_appearOnce_withNoContext_acrossSeveralContexts() {
        aggregate.useAgentOrderCheck(agentOrderCheck("-javaagent:/opt/destiny-agent.jar",
                "-javaagent:/opt/logaperture-agent.jar"));
        aggregate.register(new Ctx("system").control);
        aggregate.register(new Ctx("myapp.war").control);

        List<DoctorFinding> order = aggregate.diagnose().stream()
                .filter(f -> f.check().equals("agent.order")).toList();

        assertEquals(1, order.size(), "process-wide -- once, not once per context");
        assertNull(order.get(0).context());
        assertEquals(Severity.INFO, order.get(0).severity());
    }

    @Test
    void diagnose_agentArgumentsUnreadable_noAgentRows_restOfDiagnoseUnaffected() {
        java.util.function.Supplier<List<String>> refusing = () -> {
            throw new SecurityException("denied");
        };
        aggregate.useAgentOrderCheck(new AgentOrderCheck(refusing, Optional.empty(), Path.of("/work")));
        aggregate.register(new Ctx("system").control);

        List<DoctorFinding> findings = aggregate.diagnose();

        assertTrue(findings.stream().noneMatch(f -> f.check().startsWith("agent.")), findings.toString());
        assertTrue(findings.stream().anyMatch(f -> "system".equals(f.context())), "per-context checks still ran");
    }

    // --- environmentReport (doc/specs/environment-report.md) -----------------------------------

    @Test
    void environmentReport_noRegisteredContext_stillCarriesProcessWideFacts() {
        EnvironmentReport report = aggregate.environmentReport();

        assertNotNull(report.agentVersion());
        assertEquals(System.getProperty("java.version"), report.javaVersion());
        assertEquals(System.getProperty("java.vendor"), report.javaVendor());
        assertEquals(System.getProperty("os.name"), report.osName());
        assertNull(report.backendName(), "no context registered -- nothing to ask for a backend");
        assertNull(report.containerName(), "the no-arg constructor -- no container to report");
    }

    @Test
    void environmentReport_containerNameVersionAndStateFilePath_fromConstructor() {
        AggregateLevelControl wildfly = new AggregateLevelControl(
                "WildFly", () -> Optional.of("34.0.1.Final"), "/opt/jboss/.logaperture/instances/abc.state.yaml");

        EnvironmentReport report = wildfly.environmentReport();

        assertEquals("WildFly", report.containerName());
        assertEquals("34.0.1.Final", report.containerVersion());
        assertEquals("/opt/jboss/.logaperture/instances/abc.state.yaml", report.stateFilePath());
    }

    @Test
    void environmentReport_noStateFilePath_isAbsentNotAFailure() {
        // The no-arg constructor's own case -- a StateStore with no single
        // filesystem location to name (doc/specs/environment-report.md
        // "State file"), same "absent, never a failure" contract as every
        // other unresolved fact.
        assertNull(aggregate.environmentReport().stateFilePath());
    }

    @Test
    void environmentReport_containerVersionSupplier_reinvokedOnEveryCall_notCachedAtConstruction() {
        // doc/specs/environment-report.md: the real-WildFly finding that
        // motivated the supplier in the first place -- a fact genuinely
        // unresolvable at construction time (jboss.home.dir not yet visible
        // to System.getProperty) can still resolve later, once the server
        // finishes its own bootstrap. A one-shot resolve-at-construction
        // would bake in "no version" forever; the supplier must not be
        // memoised.
        java.util.concurrent.atomic.AtomicReference<Optional<String>> version =
                new java.util.concurrent.atomic.AtomicReference<>(Optional.empty());
        AggregateLevelControl wildfly = new AggregateLevelControl("WildFly", version::get, null);

        assertNull(wildfly.environmentReport().containerVersion(), "not yet resolvable, same as real premain timing");

        version.set(Optional.of("26.1.3.Final"));

        assertEquals("26.1.3.Final", wildfly.environmentReport().containerVersion(),
                "re-invoked fresh, not cached from the first call");
    }

    @Test
    void environmentReport_containerVersionSupplierThrows_containerVersionIsAbsentNotAFailure() {
        AggregateLevelControl wildfly = new AggregateLevelControl("WildFly", () -> {
            throw new RuntimeException("simulated jboss.home.dir resolution failure");
        }, null);

        assertNull(wildfly.environmentReport().containerVersion());
    }

    @Test
    void environmentReport_backendInfo_fromFirstContextThatResolvesOne() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        app.adapter.setBackendInfo(new BackendInfo("JBoss LogManager", "3.1.1.Final"));
        aggregate.register(system.control); // default EMPTY -- nothing to resolve
        aggregate.register(app.control);

        EnvironmentReport report = aggregate.environmentReport();

        assertEquals("JBoss LogManager", report.backendName());
        assertEquals("3.1.1.Final", report.backendVersion());
    }

    @Test
    void environmentReport_oneContextThrowsOnBackendInfo_stillReturnsUsingTheOtherContext() {
        // doc/specs/environment-report.md "Failure handling": a misbehaving
        // adapter must degrade that one fact, never fail the whole command.
        // Keys chosen so the throwing context sorts (and so is tried) first --
        // sortedByKey() is alphabetical -- genuinely exercising the catch,
        // rather than the healthy context's break short-circuiting first.
        Ctx broken = new Ctx("a-broken");
        Ctx healthy = new Ctx("z-healthy");
        broken.adapter.throwOnBackendInfo();
        healthy.adapter.setBackendInfo(new BackendInfo("JBoss LogManager", "3.1.1.Final"));
        aggregate.register(broken.control);
        aggregate.register(healthy.control);

        EnvironmentReport report = aggregate.environmentReport();

        assertEquals("JBoss LogManager", report.backendName());
        assertEquals("3.1.1.Final", report.backendVersion());
    }

    @Test
    void environmentReport_everyContextThrowsOnBackendInfo_backendIsAbsentNotAFailure() {
        Ctx broken = new Ctx("system");
        broken.adapter.throwOnBackendInfo();
        aggregate.register(broken.control);

        EnvironmentReport report = aggregate.environmentReport();

        assertNull(report.backendName());
        assertNull(report.backendVersion());
    }

    @Test
    void environmentReport_diagnosticsLevelProperty_surfacedWhenSet() {
        System.setProperty("logaperture.diagnostics.level", "DEBUG");
        try {
            assertEquals("DEBUG", aggregate.environmentReport().diagnosticsLevel());
        } finally {
            System.clearProperty("logaperture.diagnostics.level");
        }
    }

    // --- topLoggers (doc/specs/top.md) -----------------------------------------------------------

    @Test
    void topLoggers_mergesEveryContext_taggedWithItsContext_sortedWorstFirst() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.setByteCounts(List.of(new LoggerByteCount("org.apache.http", 1_000L, 0L)));
        app.adapter.setByteCounts(List.of(new LoggerByteCount("com.myapp.Worker", 5_000L, 0L)));
        aggregate.register(system.control);
        aggregate.register(app.control);

        List<LoggerByteCount> rows = aggregate.topLoggers(0).loggers();

        assertEquals(2, rows.size());
        assertEquals("com.myapp.Worker", rows.get(0).loggerName(), "worst offender across every context comes first");
        assertEquals("myapp.war", rows.get(0).context());
        assertEquals("system", rows.get(1).context());
    }

    @Test
    void topLoggers_limitAppliesToTheMergedSet_notPerContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.setByteCounts(List.of(new LoggerByteCount("a", 300L, 0L), new LoggerByteCount("b", 100L, 0L)));
        app.adapter.setByteCounts(List.of(new LoggerByteCount("c", 200L, 0L)));
        aggregate.register(system.control);
        aggregate.register(app.control);

        TopReport report = aggregate.topLoggers(2);

        assertEquals(List.of("a", "c"), report.loggers().stream().map(LoggerByteCount::loggerName).toList());
        assertEquals(3, report.trackedCount(), "the true count across both contexts, unaffected by --limit");
    }

    @Test
    void topLoggers_measurementStartedAt_isTheEarliestAcrossContexts() throws InterruptedException {
        Ctx early = new Ctx("system");
        early.topService.startMeasuring();
        Thread.sleep(5);
        Ctx late = new Ctx("myapp.war");
        late.topService.startMeasuring();
        aggregate.register(early.control);
        aggregate.register(late.control);

        assertEquals(early.topService.topLoggers(0).measurementStartedAt(),
                aggregate.topLoggers(0).measurementStartedAt());
    }

    // --- activeStorms (doc/specs/storm-detection.md) ----------------------------------------------

    @Test
    void activeStorms_mergesEveryContext_taggedWithItsContext_reSortedAndTruncatedOverTheMergedSet() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.stormBurst("quiet.Logger", 3);
        app.stormBurst("loud.Logger", 9);
        aggregate.register(system.control);
        aggregate.register(app.control);

        var report = aggregate.activeStorms(1);

        assertEquals(1, report.storms().size());
        assertEquals("loud.Logger", report.storms().get(0).fingerprint().loggerName());
        assertEquals("myapp.war", report.storms().get(0).context());
        assertEquals(2, report.trackedCount(), "the true count across both contexts, unaffected by --limit");
    }

    @Test
    void activeStorms_trackedAndOngoingCounts_areSummedAcrossContexts_preTruncation() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.stormBurst("a.Logger", 3);
        app.stormBurst("b.Logger", 3);
        aggregate.register(system.control);
        aggregate.register(app.control);

        var report = aggregate.activeStorms(1);

        assertEquals(1, report.storms().size());
        assertEquals(2, report.trackedCount());
        assertEquals(2, report.ongoingCount());
    }

    // --- listRules/resetRule (doc/specs/rule-pipeline-foundation.md) -----------------------------

    @Test
    void listRules_mergesEveryContext_eachRuleOnce_systemWide() {
        // doc/specs/rule-multi-context.md M7: one row per rule, and `context` is always "system".
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        LogRule systemRule = system.ruleService.attach("com.acme.Worker", CompiledMatchers.matchAll(),
                RuleAttachOptions.defaults(), TestRule.FACTORY, null, "r1");
        LogRule appRule = app.ruleService.attach("com.acme.Other", CompiledMatchers.matchAll(),
                RuleAttachOptions.defaults(), TestRule.FACTORY, null, "r2");
        aggregate.register(system.control);
        aggregate.register(app.control);

        List<RuleView> views = aggregate.listRules();
        assertEquals(2, views.size());
        assertTrue(views.stream().anyMatch(v -> v.rule().id().equals(systemRule.id()) && "system".equals(v.context())));
        assertTrue(views.stream().anyMatch(v -> v.rule().id().equals(appRule.id()) && "system".equals(v.context())));
    }

    @Test
    void sweepExpiredOverrides_alsoExpiresForRulesInEveryContext() { // issue #95
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        RuleAttachOptions shortFor = RuleAttachOptions.forDuration(java.time.Duration.ofMinutes(1));
        system.ruleService.attach("com.acme.Worker", CompiledMatchers.matchAll(), shortFor, TestRule.FACTORY);
        app.ruleService.attach("com.acme.Other", CompiledMatchers.matchAll(), shortFor, TestRule.FACTORY);
        aggregate.register(system.control);
        aggregate.register(app.control);

        aggregate.sweepExpiredOverrides(Instant.now().plus(java.time.Duration.ofMinutes(2)));

        assertTrue(aggregate.listRules().isEmpty());
    }

    @Test
    void resetRule_findsAndRemovesFromWhicheverContextActuallyHoldsIt() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        LogRule appRule = app.ruleService.attach("com.acme.Other", CompiledMatchers.matchAll(),
                RuleAttachOptions.defaults(), TestRule.FACTORY);
        aggregate.register(system.control);
        aggregate.register(app.control);

        Optional<RuleView> removed = aggregate.resetRule(appRule.id(), false);
        assertTrue(removed.isPresent());
        assertEquals("system", removed.get().context(), "a rule is system-wide: the context field says so");
        assertTrue(aggregate.listRules().isEmpty());
    }

    @Test
    void resetRule_refusesWhenTheOnlyMatchAnywhereIsSticky() {
        Ctx system = new Ctx("system");
        LogRule sticky = system.ruleService.attach("com.acme.Sticky", CompiledMatchers.matchAll(),
                RuleAttachOptions.sticky(), TestRule.FACTORY);
        aggregate.register(system.control);

        assertThrows(IllegalArgumentException.class, () -> aggregate.resetRule(sticky.id(), false));
    }

    @Test
    void resetAllRules_mergesRemovedAndSkippedStickyAcrossContexts() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        LogRule sessionRule = system.ruleService.attach("com.acme.a", CompiledMatchers.matchAll(),
                RuleAttachOptions.defaults(), TestRule.FACTORY);
        LogRule stickyRule = app.ruleService.attach("com.acme.b", CompiledMatchers.matchAll(),
                RuleAttachOptions.sticky(), TestRule.FACTORY);
        aggregate.register(system.control);
        aggregate.register(app.control);

        RuleResetOutcome outcome = aggregate.resetAllRules(false);
        assertEquals(List.of(sessionRule.id()), outcome.removedIds());
        assertEquals(List.of(stickyRule.id()), outcome.skippedStickyIds());
    }

    @Test
    void setLevel_withNoContextRegistered_throws() {
        assertThrows(IllegalStateException.class,
                () -> aggregate.setLogger("com.x.Y", Level.DEBUG, SetLevelOptions.defaults()));
    }

    @Test
    void setLevel_deniedInOneContext_mutatesNoContext() {
        // Raise-vs-lower is judged per context: "com.shared.Util" -> DEBUG is
        // a RAISE in `system` (currently INFO) but a no-op/LOWER in `app`
        // (already DEBUG). Policy denies RAISE, grants LOWER -- so `app`'s
        // pre-check passes and `system`'s fails. The broadcast must mutate
        // neither.
        CapabilityPolicy noRaise = capability -> capability != Capability.LEVEL_RAISE;
        Ctx system = new Ctx("system", noRaise);
        Ctx app = new Ctx("myapp.war", noRaise);
        app.adapter.setConfiguredLevel("com.shared.Util", Level.DEBUG);
        aggregate.register(system.control);
        aggregate.register(app.control);

        assertThrows(CapabilityDeniedException.class,
                () -> aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.defaults()));

        assertTrue(system.service.activeOverrides().isEmpty());
        assertTrue(app.service.activeOverrides().isEmpty(),
                "the context whose pre-check passed must not have been mutated");
    }

    @Test
    void setLevel_exactName_reportsOneOverride_notOneParContext() {
        // Code-review finding: an exact-name target broadcast across every
        // registered context used to report every context's own override in
        // the result, so a 2-node WildFly deployment's setLogger appeared to
        // create two overrides for one logger. Every other broadcast
        // operation here reports one representative (preferring SYSTEM).
        Ctx system = new Ctx("system", CapabilityPolicy.allowAll(), "system-jmx");
        Ctx app = new Ctx("myapp.war", CapabilityPolicy.allowAll(), "app-jmx");
        aggregate.register(system.control);
        aggregate.register(app.control);

        var result = aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.defaults());

        assertEquals(1, result.overrides().size(),
                "one representative override, not one per context");
        assertEquals("system-jmx", result.overrides().get(0).source(),
                "the SYSTEM context's override is preferred as the representative");
    }

    @Test
    void setLevel_pattern_unconfirmed_mergesMatchesFromEveryContext() {
        // Code-review finding: an unconfirmed pattern used to throw from the
        // first context whose pre-check ran, so ConfirmationRequiredException
        // carried only that one context's matches -- a two-node deployment's
        // preview silently omitted every match that only existed on the
        // second node.
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        system.adapter.addKnownLogger("system.Shared");
        app.adapter.addKnownLogger("app.Shared");
        aggregate.register(system.control);
        aggregate.register(app.control);

        ConfirmationRequiredException ex = assertThrows(ConfirmationRequiredException.class,
                () -> aggregate.setLogger("*.Shared", Level.DEBUG, SetLevelOptions.defaults()));

        assertTrue(ex.matches().contains("system.Shared"));
        assertTrue(ex.matches().contains("app.Shared"),
                "matches from every context are merged into the one exception, not just the first context checked");
        assertTrue(system.service.activeOverrides().isEmpty(), "unconfirmed preview must not mutate anything");
        assertTrue(app.service.activeOverrides().isEmpty(), "unconfirmed preview must not mutate anything");
    }

    // --- lifecycle: addContext / removeContext ------------------------------------------------

    @Test
    void addContext_reBroadcastsActiveOverridesOntoTheNewcomer() {
        Ctx system = new Ctx("system");
        aggregate.register(system.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.sticky());

        Ctx redeployed = new Ctx("myapp.war");
        aggregate.addContext(redeployed.control);

        assertEquals(Level.DEBUG, redeployed.adapter.effectiveLevel("com.shared.Util"),
                "a level set before this context existed is present immediately after it registers");
        assertTrue(redeployed.service.activeOverrides().stream()
                .anyMatch(o -> o.loggerName().equals("com.shared.Util")));
    }

    @Test
    void addContext_doesNotReBroadcastAnAlreadyExpiredForOverride() throws InterruptedException {
        Ctx system = new Ctx("system");
        aggregate.register(system.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.forDuration(Duration.ofMillis(1)));
        Thread.sleep(10); // the FOR override elapses, but no sweep has run to revert it

        Ctx redeployed = new Ctx("myapp.war");
        aggregate.addContext(redeployed.control);

        assertEquals(Level.INFO, redeployed.adapter.effectiveLevel("com.shared.Util"),
                "an already-elapsed --for override is not re-applied to a fresh context");
        assertTrue(redeployed.service.activeOverrides().isEmpty());
    }

    @Test
    void removeContext_dropsItButLeavesOverridesInTheStore() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.sticky());
        assertFalse(sharedStore.loadAll().isEmpty());

        aggregate.removeContext("myapp.war");

        assertEquals(1, aggregate.contextCount());
        assertFalse(aggregate.hasContext("myapp.war"));
        assertFalse(sharedStore.loadAll().isEmpty(), "an undeploy is not a reset");
    }

    // --- handler-level install gate (doc/specs/wildfly-deferred-handler-install.md) ----------------

    @Test
    void installHandlerLevel_isHeldBackUntilTheGateOpens_thenInstallsInTheFixedOrder() {
        AtomicBoolean gate = new AtomicBoolean(false);
        AggregateLevelControl gated = new AggregateLevelControl(null, Optional::empty, null, gate::get);
        Ctx ctx = new Ctx("system");
        gated.register(ctx.control);

        assertFalse(gated.installHandlerLevel(), "held back while the gate is closed");
        assertEquals(List.of(), ctx.adapter.handlerInstallOrder());
        assertFalse(gated.isHandlerLevelInstalled());

        gate.set(true);
        assertTrue(gated.installHandlerLevel());

        assertEquals(List.of("trim", "top", "storm", "pipeline"), ctx.adapter.handlerInstallOrder());
        assertTrue(gated.isHandlerLevelInstalled());
    }

    @Test
    void verificationSweep_doesNotInstallHandlerLevelWhileTheGateIsClosed_butStillReappliesLevels() {
        AtomicBoolean gate = new AtomicBoolean(false);
        AggregateLevelControl gated = new AggregateLevelControl(null, Optional::empty, null, gate::get);
        Ctx ctx = new Ctx("system");
        gated.register(ctx.control);
        gated.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.sticky());
        ctx.adapter.applyLevel("com.shared.Util", Level.INFO); // drift

        int reapplied = gated.verificationSweep(Instant.now());

        assertEquals(1, reapplied, "level re-application is phase 1 and is never held back");
        assertEquals(List.of(), ctx.adapter.handlerInstallOrder());

        gate.set(true);
        gated.verificationSweep(Instant.now());

        assertEquals(List.of("trim", "top", "storm", "pipeline"), ctx.adapter.handlerInstallOrder());
    }

    @Test
    void verificationSweep_runsWhatItWasGiven_afterTheHandlerLevelInstall() {
        AggregateLevelControl gated = new AggregateLevelControl(null, Optional::empty, null, () -> true);
        Ctx ctx = new Ctx("system");
        gated.register(ctx.control);
        List<List<String>> installedByThen = new java.util.ArrayList<>();
        gated.afterVerificationSweep(() -> installedByThen.add(List.copyOf(ctx.adapter.handlerInstallOrder())));

        gated.verificationSweep(Instant.now());

        assertEquals(List.of(List.of("trim", "top", "storm", "pipeline")), installedByThen);
    }

    @Test
    void installHandlerLevel_aStepThatThrowsDoesNotStopTheRemainingSteps() {
        AggregateLevelControl gated = new AggregateLevelControl(null, Optional::empty, null, () -> true);
        Ctx ctx = new Ctx("system");
        ctx.adapter.throwOnInstallByteCounting();
        gated.register(ctx.control);

        assertTrue(gated.installHandlerLevel(), "a failing step must not propagate");

        assertEquals(List.of("trim", "top", "storm", "pipeline"), ctx.adapter.handlerInstallOrder());
        assertFalse(gated.isHandlerLevelInstalled(), "a swallowed failure must not count as installed");
    }

    @Test
    void anAggregateWithNoGate_installsHandlerLevelFromTheSweepAsBefore() {
        Ctx ctx = new Ctx("system");
        aggregate.register(ctx.control);

        aggregate.verificationSweep(Instant.now());

        assertEquals(List.of("trim", "top", "storm", "pipeline"), ctx.adapter.handlerInstallOrder());
    }

    // --- expiry sweep fan-out ---------------------------------------------------------------------

    @Test
    void verificationSweep_fansOutToEveryContext_andReturnsTheReAppliedCount() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.sticky());

        // drift in both contexts
        system.adapter.applyLevel("com.shared.Util", Level.INFO);
        app.adapter.applyLevel("com.shared.Util", Level.INFO);

        int reapplied = aggregate.verificationSweep(Instant.now());

        assertEquals(2, reapplied);
        assertEquals(Level.DEBUG, system.adapter.effectiveLevel("com.shared.Util"));
        assertEquals(Level.DEBUG, app.adapter.effectiveLevel("com.shared.Util"));
    }

    @Test
    void verificationSweep_coversHandlerOverridesToo() {
        Ctx system = new Ctx("system");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.sticky());

        system.adapter.setHandlerLevel(console, Level.INFO); // drifted

        int reapplied = aggregate.verificationSweep(Instant.now());

        assertEquals(1, reapplied);
        assertEquals(Level.TRACE, system.adapter.handlerLevel(console).orElseThrow());
    }

    @Test
    void sweepExpiredOverrides_fansOutToEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.forDuration(Duration.ofMillis(1)));

        aggregate.sweepExpiredOverrides(Instant.now().plusSeconds(60));

        assertEquals(Level.INFO, system.adapter.effectiveLevel("com.shared.Util"));
        assertEquals(Level.INFO, app.adapter.effectiveLevel("com.shared.Util"));
    }

    /**
     * doc/specs/quarkus-extension.md #4: stopping while the JVM runs on puts every changed logger back
     * to its own level, so the next engine captures true baselines. Session overrides are reverted for
     * good (audited as {@code stop}); {@code for} and {@code sticky} ones stay registered and saved for
     * the next engine to resume.
     */
    @Test
    void restoreNativeLevelsForStop_restoresEveryChangedLogger_keepsWhatTheNextEngineResumes() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setLogger("com.acme.Session", Level.DEBUG, SetLevelOptions.defaults());
        aggregate.setLogger("com.acme.Timed", Level.DEBUG, SetLevelOptions.forDuration(Duration.ofMinutes(5)));
        aggregate.setLogger("com.acme.Sticky", Level.DEBUG, SetLevelOptions.sticky());

        assertEquals(2, aggregate.restoreNativeLevelsForStop(), "one session override, in each of two contexts");

        for (Ctx ctx : List.of(system, app)) {
            assertEquals(Level.INFO, ctx.adapter.effectiveLevel("com.acme.Session"));
            assertEquals(Level.INFO, ctx.adapter.effectiveLevel("com.acme.Timed"), "back to its own level");
            assertEquals(Level.INFO, ctx.adapter.effectiveLevel("com.acme.Sticky"), "back to its own level");
            assertEquals(2, ctx.service.activeOverrides().size(), "for and sticky stay registered");
        }
        assertEquals(2, sharedStore.loadAll().size(), "the state file still holds for and sticky");
        assertTrue(auditLog.records().stream().anyMatch(r -> "stop".equals(r.source())
                && "com.acme.Session".equals(r.loggerName()) && r.action() == AuditRecord.Action.REVERSION));
        assertTrue(auditLog.records().stream().noneMatch(r -> "stop".equals(r.source())
                && !"com.acme.Session".equals(r.loggerName())), "only the session revert is audited");
    }

    // --- setHandlerLevel / resetHandler broadcast (doc/specs/handler-floor-control.md) -----------

    @Test
    void setHandlerLevel_broadcastsToEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);

        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());

        assertEquals(Level.TRACE, system.adapter.handlerLevel(console).orElseThrow());
        assertEquals(Level.TRACE, app.adapter.handlerLevel(console).orElseThrow());
    }

    // --- setDefaultHandlerMembers broadcast (doc/specs/handler-floor-control.md "Default handler group", issue #28) --

    @Test
    void setDefaultHandlerMembers_broadcastsToEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);

        aggregate.setDefaultHandlerMembers(List.of(console));

        assertEquals("CONSOLE", system.handlerService.listHandlers().stream()
                .filter(h -> h.ref().equals("DEFAULT_HANDLERS")).findFirst().orElseThrow().membersSummary());
        assertEquals("CONSOLE", app.handlerService.listHandlers().stream()
                .filter(h -> h.ref().equals("DEFAULT_HANDLERS")).findFirst().orElseThrow().membersSummary());
    }

    @Test
    void setDefaultHandlerMembers_oneContextLacksTheHandler_theOtherStillSucceeds() {
        Ctx system = new Ctx("system"); // does NOT have CONSOLE
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);

        List<HandlerRef> result = aggregate.setDefaultHandlerMembers(List.of(console));

        assertEquals(List.of(console), result, "the app context's answer, since system's failed");
        assertEquals("CONSOLE", app.handlerService.listHandlers().stream()
                .filter(h -> h.ref().equals("DEFAULT_HANDLERS")).findFirst().orElseThrow().membersSummary());
    }

    @Test
    void setDefaultHandlerMembersWhereKnown_eachContextGetsTheNamesItHas() {
        // doc/specs/hub-more-commands.md M10: a fleet's names, where one JVM's command would leave app unchanged
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        Ctx other = new Ctx("other.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        HandlerRef file = new HandlerRef("FILE");
        system.adapter.addHandler(console, Level.INFO);
        system.adapter.addHandler(file, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        other.adapter.addHandler(new HandlerRef("AUDIT"), Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.register(other.control);

        List<String> unchanged = aggregate.setDefaultHandlerMembersWhereKnown(List.of(console, file));

        assertEquals(List.of("other.war"), unchanged);
        assertEquals(java.util.Set.of("CONSOLE", "FILE"), java.util.Set.of(system.handlerService.listHandlers().stream()
                .filter(h -> h.ref().equals("DEFAULT_HANDLERS")).findFirst().orElseThrow().membersSummary()
                .split(", ")));
        assertEquals("CONSOLE", app.handlerService.listHandlers().stream()
                .filter(h -> h.ref().equals("DEFAULT_HANDLERS")).findFirst().orElseThrow().membersSummary());
    }

    @Test
    void squelchedByRaise_prefersTheSystemContextsAnswerOverAnotherContexts() {
        // doc/specs/handler-floor-control.md "Squelch warning" (issue #16) --
        // same representative-answer preference setHandlerLevel/setHandlerAuto
        // already use, since a handler's pre-raise level can genuinely differ
        // per context.
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.TRACE);
        app.adapter.addHandler(console, Level.TRACE);
        system.service.setLogger("com.acme.SystemWorker", Level.DEBUG, SetLevelOptions.defaults());
        app.service.setLogger("com.acme.AppWorker", Level.DEBUG, SetLevelOptions.defaults());
        aggregate.register(app.control);
        aggregate.register(system.control);

        List<org.logaperture.api.SquelchedLogger> squelched = aggregate.squelchedByRaise(console, Level.INFO);

        assertEquals(1, squelched.size());
        assertEquals("com.acme.SystemWorker", squelched.get(0).loggerName(),
                "the system context's own answer, not myapp.war's");
    }

    @Test
    void squelchedByRaise_readOnly_neverMutatesTheHandler() {
        Ctx system = new Ctx("system");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.TRACE);
        system.service.setLogger("com.acme.Worker", Level.DEBUG, SetLevelOptions.defaults());
        aggregate.register(system.control);

        aggregate.squelchedByRaise(console, Level.INFO);

        assertEquals(Level.TRACE, system.adapter.handlerLevel(console).orElseThrow());
    }

    @Test
    void resetHandler_revertsInEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());

        aggregate.resetHandler(console, false);

        assertEquals(Level.INFO, system.adapter.handlerLevel(console).orElseThrow());
        assertEquals(Level.INFO, app.adapter.handlerLevel(console).orElseThrow());
    }

    // --- setHandlerAuto (doc/specs/handler-floor-control.md "AUTO handler level", issue #20) -------

    @Test
    void setHandlerAuto_broadcastsToEveryContext() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);

        HandlerLevelOverride result = aggregate.setHandlerAuto(console, SetHandlerLevelOptions.defaults())
                .orElseThrow();

        assertEquals(org.logaperture.api.HandlerLevelMode.AUTO, result.mode());
        assertTrue(system.handlerService.listHandlerOverrides().stream()
                .anyMatch(o -> o.handlerRef().equals(console) && o.mode() == org.logaperture.api.HandlerLevelMode.AUTO));
        assertTrue(app.handlerService.listHandlerOverrides().stream()
                .anyMatch(o -> o.handlerRef().equals(console) && o.mode() == org.logaperture.api.HandlerLevelMode.AUTO));
    }

    @Test
    void setHandlerAuto_capabilityWithheld_deniesInEveryContextBeforeMutatingAny() {
        Ctx system = new Ctx("system", CapabilityPolicy.denyAll());
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);

        assertThrows(CapabilityDeniedException.class,
                () -> aggregate.setHandlerAuto(console, SetHandlerLevelOptions.defaults()));
        assertEquals(Level.INFO, system.adapter.handlerLevel(console).orElseThrow());
    }

    @Test
    void listHandlerOverrides_unionsAcrossContexts_dedupingASharedRef() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        HandlerRef appOnly = new HandlerRef("APP-FILE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(appOnly, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);
        assertTrue(aggregate.listHandlerOverrides().isEmpty());

        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());
        aggregate.setHandlerLevel(appOnly, Level.DEBUG, SetHandlerLevelOptions.defaults());

        List<HandlerLevelOverride> overrides = aggregate.listHandlerOverrides();
        assertEquals(2, overrides.size(), "CONSOLE is active in both contexts but counted once");
        assertTrue(overrides.stream().anyMatch(o -> o.handlerRef().equals(console) && o.level() == Level.TRACE));
        assertTrue(overrides.stream().anyMatch(o -> o.handlerRef().equals(appOnly) && o.level() == Level.DEBUG));
    }

    @Test
    void setHandlerLevel_oneContextThrows_theOtherStillSucceeds() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        app.adapter.throwOnSetHandlerLevel(console);
        aggregate.register(system.control);
        aggregate.register(app.control);

        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());

        assertEquals(Level.TRACE, system.adapter.handlerLevel(console).orElseThrow(), "unaffected context still applied");
        assertEquals(Level.INFO, app.adapter.handlerLevel(console).orElseThrow(), "the failing context is left alone");
    }

    @Test
    void addContext_reBroadcastsActiveHandlerOverridesOntoTheNewcomer() {
        Ctx system = new Ctx("system");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.sticky());

        Ctx redeployed = new Ctx("myapp.war");
        redeployed.adapter.addHandler(console, Level.INFO);
        aggregate.addContext(redeployed.control);

        assertEquals(Level.TRACE, redeployed.adapter.handlerLevel(console).orElseThrow(),
                "a handler level set before this context existed is present immediately after it registers");
    }

    @Test
    void sweepExpiredOverrides_fansOutToEveryContextForHandlersToo() {
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.forDuration(Duration.ofMillis(1)));

        aggregate.sweepExpiredOverrides(Instant.now().plusSeconds(60));

        assertEquals(Level.INFO, system.adapter.handlerLevel(console).orElseThrow());
        assertEquals(Level.INFO, app.adapter.handlerLevel(console).orElseThrow());
    }

    // --- code-review findings: a context that simply lacks the target handler --------------------

    @Test
    void setHandlerLevel_oneContextLacksTheHandlerEntirely_doesNotWronglyDenyTheOthers() {
        // A code-review finding: the capability precheck used to default a
        // context lacking the handler to requiring HANDLER_RAISE regardless
        // of the actual requested direction, so a lower could be wrongly
        // denied even though every context that does have the handler only
        // ever needed HANDLER_LOWER.
        Ctx system = new Ctx("system", c -> c == Capability.HANDLER_LOWER);
        Ctx perApp = new Ctx("myapp.war", c -> c == Capability.HANDLER_LOWER); // never gets CONSOLE added
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(perApp.control);

        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());

        assertEquals(Level.TRACE, system.adapter.handlerLevel(console).orElseThrow());
    }

    @Test
    void addContext_newContextLacksTheHandler_doesNotAbortRebroadcast() {
        // A code-review finding: adoptOverride's handler-rebroadcast used to
        // propagate UnknownHandlerException uncaught, which would have
        // aborted addContext entirely for a context that simply doesn't have
        // the overridden handler at all.
        Ctx system = new Ctx("system");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.setLogger("com.shared.Util", Level.DEBUG, SetLevelOptions.sticky());
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.sticky());

        Ctx redeployed = new Ctx("myapp.war"); // never gets CONSOLE added
        aggregate.addContext(redeployed.control); // must not throw

        assertEquals(Level.DEBUG, redeployed.adapter.effectiveLevel("com.shared.Util"),
                "the logger override still rebroadcasts even though the handler one can't apply here");
    }

    @Test
    void resetHandler_oneContextsHandlerHasVanished_stillRevertsTheOthers() {
        // A code-review finding: resetHandler had no per-context guard,
        // unlike setHandlerLevel right above it in the same class -- a
        // vanished handler in one context used to abort every context
        // ordered after it.
        Ctx system = new Ctx("system");
        Ctx app = new Ctx("myapp.war");
        HandlerRef console = new HandlerRef("CONSOLE");
        system.adapter.addHandler(console, Level.INFO);
        app.adapter.addHandler(console, Level.INFO);
        aggregate.register(system.control);
        aggregate.register(app.control);
        aggregate.setHandlerLevel(console, Level.TRACE, SetHandlerLevelOptions.defaults());
        system.adapter.vanishHandler(console);

        aggregate.resetHandler(console, false); // must not throw

        assertEquals(Level.INFO, app.adapter.handlerLevel(console).orElseThrow(),
                "the other context is still reverted despite the first one's handler having vanished");
    }
}
