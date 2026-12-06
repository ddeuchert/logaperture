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
package org.logaperture.hub.client;

import org.junit.jupiter.api.Test;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Snapshot;
import org.logaperture.hub.protocol.Messages.Status;
import org.logaperture.hub.protocol.Setting;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Applying snapshots (doc/specs/hub.md "Settings on a managed node", #4, #6, #9, C22). */
class SnapshotApplierTest {

    /** Records calls; levels by logger, rules by id; outcomes a test sets. */
    static class FakeEngine implements NodeEngine {
        final List<String> calls = new ArrayList<>();
        final Map<String, String> levels = new LinkedHashMap<>();
        final Map<String, Setting> rules = new LinkedHashMap<>();
        final Map<String, Outcome> outcomes = new LinkedHashMap<>();
        final List<String> removedBy = new ArrayList<>();

        @Override
        public Identity identity() {
            return new Identity("orders-0", "1.1.0", "21", "agent", "none", List.of("jul"), true);
        }

        @Override
        public Outcome apply(Setting setting, Duration timeLeft, long revision) {
            calls.add("apply " + setting.id() + (timeLeft == null ? "" : " " + timeLeft.toSeconds() + "s"));
            Outcome outcome = outcomes.getOrDefault(setting.id(), Outcome.applied());
            if (outcome.ok()) {
                if (setting.kind() == Setting.Kind.LEVEL) {
                    levels.put(setting.logger(), setting.level());
                } else {
                    rules.put(setting.id(), setting);
                }
            }
            return outcome;
        }

        @Override
        public Outcome remove(Setting setting, long revision, String request, String operator) {
            calls.add("remove " + setting.id());
            removedBy.add(request + "/" + operator);
            if (setting.kind() == Setting.Kind.LEVEL) {
                levels.remove(setting.logger());
            } else {
                rules.remove(setting.id());
            }
            return Outcome.applied();
        }

        @Override
        public String effectiveLevel(String logger) {
            return levels.getOrDefault(logger, "INFO");
        }
    }

    private final FakeEngine engine = new FakeEngine();
    private final AtomicLong nanos = new AtomicLong(5_000_000_000L);
    private final SnapshotApplier applier = new SnapshotApplier(engine, nanos::get);

    static Setting level(String id, String logger, String level, Long timeLeft) {
        return new Setting(id, Setting.Kind.LEVEL, logger, level, null, null, 0, false,
                timeLeft == null ? Setting.Tier.STICKY : Setting.Tier.FOR, timeLeft, null, "alice", 1L);
    }

    static Setting drop(String id, String text) {
        return new Setting(id, Setting.Kind.DROP, "com.acme", null,
                new Setting.Match(text, false, null, null, false, null), null, 0, false, Setting.Tier.STICKY, null,
                null, "alice", 1L);
    }

    private boolean apply(String session, long sequence, Setting... settings) {
        return applier.apply(session, new Snapshot(sequence, sequence * 10, List.of(settings)));
    }

    @Test
    void theFirstSnapshotAppliesEverything() {
        applier.newSession("s1");
        assertTrue(apply("s1", 1, level("a", "com.acme", "DEBUG", null), drop("b", "noise")));
        assertEquals(List.of("apply a", "apply b"), engine.calls);
        Status status = applier.status();
        assertEquals(1, status.sequence());
        assertEquals(10, status.revision());
        assertEquals(List.of(new SettingResult("a", Result.APPLIED, null, null),
                new SettingResult("b", Result.APPLIED, null, null)), status.results());
        assertEquals("DEBUG", status.effective().get(0).level());
    }

    @Test
    void unchangedSettingsAreLeftAloneEvenUnderNewIds() {
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", 60_000L), drop("b", "noise"));
        engine.calls.clear();
        nanos.addAndGet(Duration.ofSeconds(10).toNanos());
        assertTrue(apply("s1", 2, level("a2", "com.acme", "DEBUG", 50_500L), drop("b2", "noise")));
        assertEquals(List.of(), engine.calls, "compared whole, not by id (#4)");
        assertEquals("a2", applier.status().results().get(0).id(), "reported under the hub's current id");
    }

    @Test
    void aSettingWhoseEndMovedIsAppliedAgain() {
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", 60_000L));
        engine.calls.clear();
        apply("s1", 2, level("a", "com.acme", "DEBUG", 3_600_000L));
        assertEquals(List.of("apply a 3600s"), engine.calls, "set again for longer: not the same setting");
    }

    @Test
    void aLoggersNewLevelReplacesTheOldInPlace() {
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", null));
        engine.calls.clear();
        apply("s1", 2, level("b", "com.acme", "TRACE", null));
        assertEquals(List.of("apply b"), engine.calls, "never reset in between");
        assertEquals("TRACE", engine.levels.get("com.acme"));
    }

    @Test
    void anOldLevelGoesWhenItsReplacementFails() {
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", null));
        engine.outcomes.put("b", NodeEngine.Outcome.failed("refused", "no"));
        engine.calls.clear();
        apply("s1", 2, level("b", "com.acme", "TRACE", null));
        assertEquals(List.of("apply b", "remove a"), engine.calls);
        assertFalse(engine.levels.containsKey("com.acme"), "the node holds only what the fleet has");
    }

    @Test
    void removedSettingsAreRemoved() {
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", null), drop("b", "noise"));
        engine.calls.clear();
        apply("s1", 2);
        assertEquals(List.of("remove a", "remove b"), engine.calls);
        assertEquals(List.of(), applier.status().results());
    }

    @Test
    void aRuleChangedUnderTheSameIdLeavesBeforeTheNewOneComes() {
        applier.newSession("s1");
        apply("s1", 1, drop("d1", "noise"));
        engine.calls.clear();
        apply("s1", 2, drop("d1", "other noise"));
        assertEquals(List.of("remove d1", "apply d1"), engine.calls, "one rule per id in the engine");
        assertEquals("other noise", engine.rules.get("d1").match().message());
    }

    @Test
    void lateAndOldSnapshotsAreIgnored() {
        applier.newSession("s1");
        apply("s1", 2, level("a", "com.acme", "DEBUG", null));
        assertFalse(apply("s1", 2, level("x", "com.acme", "ERROR", null)), "the same sequence again");
        assertFalse(apply("s1", 1, level("x", "com.acme", "ERROR", null)), "a lower sequence");
        applier.newSession("s2");
        assertFalse(apply("s1", 9, level("x", "com.acme", "ERROR", null)), "the old session's");
        assertTrue(apply("s2", 1, level("a", "com.acme", "DEBUG", null)), "a new session's first, whatever it is");
        assertEquals("DEBUG", engine.levels.get("com.acme"));
    }

    @Test
    void onePartFailingLeavesTheRestApplied() {
        engine.outcomes.put("b", NodeEngine.Outcome.unsupported("rules-unsupported", "Logback has no rules yet"));
        engine.outcomes.put("c", NodeEngine.Outcome.waiting("no logging context yet"));
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", null), drop("b", "noise"), level("c", "org.x", "WARN", null));
        List<SettingResult> results = applier.status().results();
        assertEquals(Result.APPLIED, results.get(0).result());
        assertEquals(Result.UNSUPPORTED, results.get(1).result());
        assertEquals("rules-unsupported", results.get(1).code());
        assertEquals(Result.WAITING, results.get(2).result());
    }

    @Test
    void failedAndWaitingSettingsAreRetriedWithTheTimeTheyHaveLeft() {
        engine.outcomes.put("a", NodeEngine.Outcome.waiting("no context"));
        engine.outcomes.put("b", NodeEngine.Outcome.unsupported("rules-unsupported", null));
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", 60_000L), drop("b", "noise"));
        engine.outcomes.remove("a");
        engine.calls.clear();
        nanos.addAndGet(Duration.ofSeconds(30).toNanos());
        assertTrue(applier.retry());
        assertEquals(List.of("apply a 30s"), engine.calls, "not the unsupported one");
        assertEquals(Result.APPLIED, applier.status().results().get(0).result());
        engine.calls.clear();
        assertFalse(applier.retry());
        assertEquals(List.of(), engine.calls);
    }

    @Test
    void aSettingThatEndedWhileWaitingIsNotRetried() {
        engine.outcomes.put("a", NodeEngine.Outcome.waiting("no context"));
        applier.newSession("s1");
        apply("s1", 1, level("a", "com.acme", "DEBUG", 10_000L));
        engine.outcomes.clear();
        engine.calls.clear();
        nanos.addAndGet(Duration.ofSeconds(11).toNanos());
        applier.retry();
        assertEquals(List.of(), engine.calls);
    }

    @Test
    void anEngineThatThrowsIsAFailureNotAnEscape() {
        NodeEngine throwing = new FakeEngine() {
            @Override
            public Outcome apply(Setting setting, Duration timeLeft, long revision) {
                throw new IllegalStateException("boom");
            }
        };
        SnapshotApplier withThrowing = new SnapshotApplier(throwing, nanos::get);
        withThrowing.newSession("s1");
        withThrowing.apply("s1", new Snapshot(1, 1, List.of(level("a", "com.acme", "DEBUG", null))));
        assertEquals(Result.FAILED, withThrowing.status().results().get(0).result());
    }

    @Test
    void aRemovalIsAuditedUnderTheChangeThatRemovedIt() {
        applier.newSession("s1");
        applier.apply("s1", new Snapshot(1, 19, List.of(level("a", "com.acme", "DEBUG", null),
                level("b", "org.x", "WARN", 10_000L))));
        nanos.addAndGet(Duration.ofSeconds(11).toNanos());
        applier.apply("s1", new Snapshot(2, 20, List.of(), "req-9", "bob"));
        assertEquals(List.of("req-9/bob", "null/null"), engine.removedBy,
                "C17: revision 20 removed 'a'; 'b' had ended by itself, so bob's request didn't remove it");

        engine.removedBy.clear();
        applier.apply("s1", new Snapshot(3, 20, List.of(level("c", "com.acme", "DEBUG", null))));
        applier.apply("s1", new Snapshot(4, 25, List.of(), "req-25", "carol"));
        assertEquals(List.of("null/null"), engine.removedBy, "revisions 21 to 24 weren't seen: not known which");
    }
}
