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
import org.logaperture.api.Level;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.RuleAttachOptions;
import org.logaperture.api.SampleFullPolicy;
import org.logaperture.api.Severity;
import org.logaperture.core.spi.ContextHandle;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/rules-need-support.md (issue #440): a rule only where a framework can apply it. */
class RulesNeedSupportTest {

    private static final CompiledMatchers MATCHERS = new CompiledMatchers(Level.DEBUG, "detail", false, null, null,
            false);
    private static final RuleAttachOptions STICKY = new RuleAttachOptions(null, null, PersistenceTier.STICKY);
    private static final String NOT_ON_LOGBACK = "rules aren't available on Logback yet";

    private InMemoryAuditLog auditLog;
    private InMemoryStateStore stateStore;
    private AggregateLevelControl aggregate;

    @BeforeEach
    void setUp() {
        auditLog = new InMemoryAuditLog();
        stateStore = new InMemoryStateStore();
        aggregate = new AggregateLevelControl();
    }

    /** A context whose framework applies no rule action, as Logback today. */
    private RuleService logback(String key) {
        FakeLoggingAdapter adapter = new FakeLoggingAdapter(Level.INFO);
        adapter.setBackendInfo(new BackendInfo("Logback", "1.5.12"));
        adapter.refuseRuleAction("drop", NOT_ON_LOGBACK);
        adapter.refuseRuleAction("trim", NOT_ON_LOGBACK);
        return register(key, adapter);
    }

    /** A context whose framework applies both actions. */
    private RuleService jul(String key) {
        FakeLoggingAdapter adapter = new FakeLoggingAdapter(Level.INFO);
        adapter.setBackendInfo(new BackendInfo("java.util.logging (JUL)", null));
        return register(key, adapter);
    }

    private RuleService register(String key, FakeLoggingAdapter adapter) {
        CapabilityPolicy all = CapabilityPolicy.allowAll();
        RuleService rules = new RuleService(adapter, all, auditLog, stateStore, key, "alice", "jmx");
        rules.registerDropSupport();
        rules.registerTrimSupport();
        LevelControlService loggers = new LevelControlService(adapter, new BaselineRegistry(Map.of()),
                new OverrideRegistry(), all, auditLog, stateStore, "alice", "jmx");
        HandlerLevelControlService handlers = new HandlerLevelControlService(adapter,
                new HandlerBaselineRegistry(Map.of()), new HandlerOverrideRegistry(),
                new DefaultHandlerGroupRegistry(List.of()), all, auditLog, stateStore, "alice", "jmx", List::of);
        aggregate.register(new AggregateLevelControl.ContextControl(ContextHandle.of(key, key, adapter), loggers,
                handlers, new DoctorService(adapter, all), new TopService(adapter, all),
                new StormService(adapter, all, new StormDetector(3, Duration.ofSeconds(10), Duration.ofSeconds(60),
                        4_000, 100, 8 * 1024)),
                rules, new EnvironmentReportService(adapter, all)));
        return rules;
    }

    private List<DoctorFinding> notApplied() {
        return aggregate.diagnose().stream().filter(finding -> finding.check().equals("rules.not-applied")).toList();
    }

    @Test
    void aRuleNoFrameworkCanApply_isRefused_andNothingIsStoredListedOrAudited() {
        logback("system");

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> aggregate.addRuleDrop("com.acme.Worker", MATCHERS, STICKY, SampleFullPolicy.disabled()));

        assertEquals("Logback 1.5.12 can't apply a drop rule: rules aren't available on Logback yet. Raise the "
                + "logger's level instead (logctl set logger com.acme.Worker <level>).", refused.getMessage());
        assertTrue(aggregate.listRules().isEmpty());
        assertTrue(stateStore.loadAllRules().isEmpty(), "a sticky rule is not saved either");
        assertTrue(auditLog.records().isEmpty());
        assertThrows(IllegalArgumentException.class,
                () -> aggregate.addRuleTrim("com.acme.Worker", MATCHERS, STICKY, 3, false), "trim alike");
        assertTrue(notApplied().isEmpty(), "doctor is silent: nobody holds a rule");
    }

    @Test
    void aRefusalTakesNoId_soTheNextRuleGetsTheNextNumber() {
        FakeLoggingAdapter log4j = new FakeLoggingAdapter(Level.INFO);
        log4j.setBackendInfo(new BackendInfo("Log4j 2", "2.25.2"));
        log4j.refuseRuleAction("trim", "this Log4j can't cut a stack trace");
        register("system", log4j);

        assertThrows(IllegalArgumentException.class,
                () -> aggregate.addRuleTrim("com.acme.Worker", MATCHERS, STICKY, 3, false));
        RuleView drop = aggregate.addRuleDrop("com.acme.Worker", MATCHERS, STICKY, SampleFullPolicy.disabled());

        assertEquals("r1", drop.rule().id());
        assertTrue(drop.notAppliedIn().isEmpty(), "drop works on this Log4j");
    }

    @Test
    void aRuleSomeContextsCanApply_isAccepted_andNamesTheOthers() {
        RuleService julRules = jul("system");
        RuleService logbackRules = logback("webapp:/shop");

        RuleView added = aggregate.addRuleDrop("com.acme.Worker", MATCHERS, STICKY, SampleFullPolicy.disabled());

        NotApplied shop = new NotApplied("webapp:/shop", "Logback 1.5.12", NOT_ON_LOGBACK);
        assertEquals(List.of(shop), added.notAppliedIn());
        assertEquals(1, julRules.listRules().size());
        assertEquals(1, logbackRules.listRules().size(), "in every context as before: one id, one row");
        assertEquals(List.of(shop), aggregate.listRules().get(0).notAppliedIn(), "list rules says the same");
        List<DoctorFinding> findings = notApplied();
        assertEquals(1, findings.size());
        assertEquals(Severity.WARNING, findings.get(0).severity());
        assertEquals("r1", findings.get(0).subject());
        assertTrue(aggregate.ruleRefusal("drop", "com.acme.Worker").isEmpty(), "a recipe's rule is accepted too");
    }

    @Test
    void vendorRules_areLeftOutWhereNothingCanApplyThem_andDoctorSaysSo() {
        RuleService rules = logback("system");

        rules.attachVendorRules(List.of(new VendorDefaults.RuleDefault("vendor:noise", "drop", "com.acme.Worker",
                MATCHERS, "known noise", SampleFullPolicy.disabled(), 0, false)), Instant.now());

        assertTrue(rules.listRules().isEmpty());
        assertEquals(List.of("vendor:noise"), rules.leftOutRules().stream().map(RuleService.LeftOut::id).toList());
        assertEquals(List.of("vendor:noise"), notApplied().stream().map(DoctorFinding::subject).toList());
        assertEquals(List.of("vendor:noise"),
                rules.exportRules().rules().stream().map(VendorDefaults.RuleDefault::id).toList(),
                "an export keeps it: the file serves frameworks that can apply it");
    }

    @Test
    void savedRules_areNotResumedWhereNothingCanApplyThem_andStayInTheStateFile() {
        RuleService before = jul("system");
        aggregate.addRuleDrop("com.acme.Worker", MATCHERS, STICKY, SampleFullPolicy.disabled());
        assertEquals(1, stateStore.loadAllRules().size());
        aggregate = new AggregateLevelControl();
        RuleService after = logback("system");

        assertEquals(0, after.resumeFromStateStore(Instant.now()));

        assertTrue(after.listRules().isEmpty());
        assertEquals(1, stateStore.loadAllRules().size(), "kept: nothing an operator saved is deleted");
        assertEquals(RuleService.LeftOut.SAVED_STATE, after.leftOutRules().get(0).source());
        assertEquals(1, notApplied().size());
        assertEquals(1, before.listRules().size());
    }

    @Test
    void aRecipesRule_isRefusedInThePreCheck_whereNothingCanApplyIt() {
        logback("system");

        assertEquals("Logback 1.5.12 can't apply a trim rule: rules aren't available on Logback yet. Raise the "
                + "logger's level instead (logctl set logger com.acme <level>).",
                aggregate.ruleRefusal("trim", "com.acme").orElseThrow());
    }
}
