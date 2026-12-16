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
import org.logaperture.hub.protocol.Messages;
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
import static org.junit.jupiter.api.Assertions.assertNull;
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
        final Map<String, String> handlers = new LinkedHashMap<>();
        final List<String> ended = new ArrayList<>();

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
                } else if (setting.kind() == Setting.Kind.HANDLER) {
                    handlers.put(setting.handler(), setting.level());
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
            } else if (setting.kind() == Setting.Kind.HANDLER) {
                handlers.remove(setting.handler());
            } else {
                rules.remove(setting.id());
            }
            return Outcome.applied();
        }

        @Override
        public void ended(Setting setting, long revision) {
            ended.add(setting.id() + "@" + revision);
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

    static Setting handler(String id, String name, String level, Long timeLeft) {
        return Setting.handler(id, name, level, timeLeft == null ? Setting.Tier.STICKY : Setting.Tier.FOR, timeLeft,
                null, "alice", 1L, null);
    }

    // --- doc/specs/hub-more-commands.md -------------------------------------------------------------------------

    @Test
    void handlersAreAppliedBeforeLoggers() {
        applier.newSession("s1");
        apply("s1", 1, level("l-1", "com.acme", "DEBUG", null), handler("h-1", "CONSOLE", "WARN", null));
        assertEquals(List.of("apply h-1", "apply l-1"), engine.calls, "M5: as on a node that saw both, in any order");
    }

    @Test
    void aHandlersNewSettingReplacesTheOldWithoutResettingIt() {
        applier.newSession("s1");
        apply("s1", 1, handler("h-1", "CONSOLE", "WARN", null));
        apply("s1", 2, handler("h-2", "CONSOLE", "ERROR", null));
        assertEquals(List.of("apply h-1", "apply h-2"), engine.calls, "removing h-1 would reset the new level");
        assertEquals("ERROR", engine.handlers.get("CONSOLE"));
    }

    @Test
    void theDefaultHandlersGoFirstAndAreReplacedWithoutAReset() {
        applier.newSession("s1");
        apply("s1", 1, level("l-1", "com.acme", "DEBUG", null), handler("h-1", "CONSOLE", "WARN", null),
                Setting.defaultHandlers("d-1", List.of("FILE"), "alice", 1L, null));
        assertEquals(List.of("apply d-1", "apply h-1", "apply l-1"), engine.calls, "M10: they decide who follows");
        engine.calls.clear();
        apply("s1", 2, level("l-1", "com.acme", "DEBUG", null), handler("h-1", "CONSOLE", "WARN", null),
                Setting.defaultHandlers("d-2", List.of("FILE", "CONSOLE"), "alice", 1L, null));
        assertEquals(List.of("apply d-2"), engine.calls, "removing d-1 would reset the new members");
    }

    @Test
    void defaultHandlersWithSomeNamesMissingAreAppliedAgainInTheFirstMinute() {
        engine.outcomes.put("d-1", NodeEngine.Outcome.appliedWithNote(Messages.SettingResult.HANDLERS_MISSING,
                "this node has no handler FILE"));
        applier.newSession("s1");
        apply("s1", 1, Setting.defaultHandlers("d-1", List.of("CONSOLE", "FILE"), "alice", 1L, null));
        assertEquals(Result.APPLIED, applier.status().results().get(0).result());
        assertTrue(applier.wantsSoon(), "FILE may still get its name");

        engine.outcomes.remove("d-1"); // FILE has its name now
        engine.calls.clear();
        assertTrue(applier.retrySoon());
        assertEquals(List.of("apply d-1"), engine.calls);
        assertNull(applier.status().results().get(0).code());
        assertFalse(applier.wantsSoon());
    }

    @Test
    void aLevelDroppedUnderAForcedOneGoesFirstSoTheForceReachesIt() {
        applier.newSession("s1");
        apply("s1", 1, level("l-1", "com.acme.Svc", "INFO", null));
        engine.calls.clear();
        apply("s1", 2, level("l-2", "com.acme", "DEBUG", null).withForce(true));
        assertEquals(List.of("remove l-1", "apply l-2"), engine.calls,
                "as on a node that joined now, where nothing holds com.acme.Svc when the force comes");
    }

    @Test
    void aForcedLevelGoesBeforeALevelWithoutForceTakesItsPlace() {
        applier.newSession("s1");
        apply("s1", 1, level("l-1", "com.acme", "DEBUG", null).withForce(true));
        engine.calls.clear();
        apply("s1", 2, level("l-2", "com.acme", "INFO", null));
        assertEquals(List.of("remove l-1", "apply l-2"), engine.calls, "M6: the loggers it forced go back");
        engine.calls.clear();
        apply("s1", 3, level("l-3", "com.acme", "WARN", null).withForce(true));
        assertEquals(List.of("apply l-3"), engine.calls, "replaced in place, as any level");
    }

    @Test
    void aMissingHandlerWaitsInTheFirstMinuteThenIsReportedMissing() {
        engine.outcomes.put("h-1", NodeEngine.Outcome.failed(Messages.SettingResult.NO_SUCH_HANDLER, "no FILE"));
        applier.newSession("s1");
        apply("s1", 1, handler("h-1", "FILE", "DEBUG", null));
        SettingResult waiting = applier.status().results().get(0);
        assertEquals(Result.WAITING, waiting.result(), "M4");
        assertEquals(SnapshotApplier.HANDLER_NOT_YET, waiting.code());
        assertTrue(applier.wantsSoon());

        nanos.addAndGet(SnapshotApplier.HANDLER_GRACE_NANOS);
        assertFalse(applier.wantsSoon(), "after a minute, only the 30 s retry");
        applier.retry();
        SettingResult missing = applier.status().results().get(0);
        assertEquals(Result.FAILED, missing.result());
        assertEquals(Messages.SettingResult.NO_SUCH_HANDLER, missing.code());

        engine.outcomes.remove("h-1"); // the handler appeared
        applier.retry();
        assertEquals(Result.APPLIED, applier.status().results().get(0).result(), "still tried, in case it appears");
    }

    @Test
    void aHandlerThatAppearsInTheFirstMinuteIsAppliedAtTheNextQuickRetry() {
        engine.outcomes.put("h-1", NodeEngine.Outcome.failed(Messages.SettingResult.NO_SUCH_HANDLER, "no FILE"));
        applier.newSession("s1");
        apply("s1", 1, handler("h-1", "FILE", "DEBUG", null));
        engine.outcomes.remove("h-1");
        nanos.addAndGet(2_000_000_000L);
        applier.retrySoon();
        assertEquals(Result.APPLIED, applier.status().results().get(0).result());
        assertFalse(applier.wantsSoon(), "nothing waits now");
    }

    @Test
    void aNodeThatHasRunAMinuteReportsAMissingHandlerAtOnce() {
        applier.newSession("s1");
        apply("s1", 1);
        nanos.addAndGet(SnapshotApplier.HANDLER_GRACE_NANOS);
        engine.outcomes.put("h-1", NodeEngine.Outcome.failed(Messages.SettingResult.NO_SUCH_HANDLER, "no FILE"));
        apply("s1", 2, handler("h-1", "FILE", "DEBUG", null));
        assertEquals(Messages.SettingResult.NO_SUCH_HANDLER, applier.status().results().get(0).code());
    }

    @Test
    void anEndedHandlerSettingIsToldOnce() {
        applier.newSession("s1");
        apply("s1", 1, handler("h-1", "CONSOLE", "WARN", 60_000L), level("l-1", "com.acme", "DEBUG", 60_000L));
        applier.retrySoon();
        assertEquals(List.of(), engine.ended);
        nanos.addAndGet(60_000_000_000L);
        applier.retrySoon();
        applier.retry();
        assertEquals(List.of("h-1@10"), engine.ended, "M5: the engine lets the handlers follow again; levels aren't told");
    }

    @Test
    void stormDetectionIsReplacedWithoutAResetAndToldWhenItEnds() {
        applier.newSession("s1");
        apply("s1", 1, Setting.storms("s-1", true, Setting.Tier.FOR, 60_000L, null, "alice", 1L, null));
        engine.calls.clear();
        apply("s1", 2, Setting.storms("s-2", false, Setting.Tier.FOR, 60_000L, null, "alice", 1L, null));
        assertEquals(List.of("apply s-2 60s"), engine.calls, "removing s-1 would put the starting position back");
        nanos.addAndGet(60_000_000_000L);
        applier.retry();
        assertEquals(List.of("s-2@20"), engine.ended, "M11: back to how the node started, also without the hub");
    }

    @Test
    void aSettingOfAKindThisNodeDoesntKnowIsUnsupportedAndTheRestApply() {
        applier.newSession("s1");
        Snapshot snapshot = Snapshot.read(org.logaperture.hub.protocol.Json.parseObject("{\"sequence\":1,"
                + "\"revision\":7,\"settings\":[{\"id\":\"s-1\",\"kind\":\"spread\",\"tier\":\"sticky\"},"
                + "{\"id\":\"l-1\",\"kind\":\"level\",\"logger\":\"com.acme\",\"level\":\"DEBUG\","
                + "\"tier\":\"sticky\",\"operator\":\"alice\",\"setAtMillis\":1},"
                + "{\"id\":\"l-2\",\"kind\":\"level\",\"logger\":\"com.b\",\"level\":\"DEBUG\","
                + "\"tier\":\"sticky\",\"operator\":\"alice\",\"setAtMillis\":1,\"needs\":[\"spread\"]}]}"));
        assertTrue(applier.apply("s1", snapshot));
        assertEquals(List.of("apply l-1"), engine.calls, "M13");
        Map<String, SettingResult> byId = new LinkedHashMap<>();
        applier.status().results().forEach(result -> byId.put(result.id(), result));
        assertEquals(Result.APPLIED, byId.get("l-1").result());
        assertEquals(Result.UNSUPPORTED, byId.get("s-1").result());
        assertEquals(Messages.SettingResult.UNKNOWN_SETTING, byId.get("s-1").code());
        assertEquals("This node's version doesn't know 'spread' settings.", byId.get("s-1").message());
        assertEquals("This node's version doesn't know 'spread' in a setting.", byId.get("l-2").message());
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
