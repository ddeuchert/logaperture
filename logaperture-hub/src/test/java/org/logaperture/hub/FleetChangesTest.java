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
package org.logaperture.hub;

import org.junit.jupiter.api.Test;
import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.protocol.FleetChange;
import org.logaperture.hub.protocol.Setting;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Working out a fleet's next settings from a change (doc/specs/hub.md "{@code logctl} on the hub host", #7, #10). */
class FleetChangesTest {

    private static final String REQUEST = "req-2";
    private int ids;
    private final Supplier<String> newId = () -> "n" + (++ids);

    private static Setting level(String id, String logger, String level, Setting.Tier tier) {
        return new Setting(id, Setting.Kind.LEVEL, logger, level, null, null, 0, false, tier,
                tier == Setting.Tier.FOR ? 60_000L : null, null, "alice", 1L, "req-1");
    }

    private static Setting drop(String id, String logger, Setting.Tier tier) {
        return new Setting(id, Setting.Kind.DROP, logger, null,
                new Setting.Match("retrying", false, null, null, false, "WARN"), 300_000L, 0, false, tier,
                tier == Setting.Tier.FOR ? 60_000L : null, "noisy", "alice", 1L, "req-1");
    }

    private FleetChanges.Result apply(List<Setting> current, FleetChange change) {
        return FleetChanges.apply("orders", current, change, 5_000L, newId);
    }

    private static FleetChange alter(String id, String message, Integer frames, Setting.Tier tier, Long forMillis) {
        return new FleetChange(FleetChange.Kind.ALTER_RULE, null, null, id, null, message, false, false, null, false,
                null, false, null, null, null, null, frames, null, tier, forMillis, false, null, "bob", REQUEST);
    }

    private static Setting handler(String id, String name, String level, Setting.Tier tier) {
        return Setting.handler(id, name, level, tier, tier == Setting.Tier.FOR ? 60_000L : null, null, "alice", 1L,
                "req-1");
    }

    @Test
    void aHandlerSettingReplacesThatHandlersOldOneInPlace() {
        List<Setting> current = List.of(handler("h", "CONSOLE", "INFO", Setting.Tier.STICKY),
                level("b", "org.x", "WARN", Setting.Tier.STICKY), handler("i", "FILE", "DEBUG", Setting.Tier.FOR));
        FleetChanges.Result result = apply(current, FleetChange.setHandler("CONSOLE", "WARN", Setting.Tier.FOR,
                1_800_000L, "noisy", "bob", REQUEST));
        assertEquals(List.of("n1", "b", "i"), result.next().stream().map(Setting::id).toList());
        Setting set = result.next().get(0);
        assertEquals(Setting.Kind.HANDLER, set.kind());
        assertEquals("CONSOLE", set.handler());
        assertNull(set.logger());
        assertEquals(List.of("handler CONSOLE → WARN (for 30m), was INFO sticky"), result.changes());

        FleetChanges.Result added = apply(current, FleetChange.setHandler("AUDIT", "AUTO", Setting.Tier.STICKY, null,
                null, "bob", REQUEST));
        assertEquals(List.of("h", "b", "i", "n2"), added.next().stream().map(Setting::id).toList());
        assertEquals(List.of("handler AUDIT → AUTO (sticky)"), added.changes());

        FleetChanges.Result same = apply(current, FleetChange.setHandler("CONSOLE", "INFO", Setting.Tier.STICKY, null,
                null, "bob", REQUEST));
        assertFalse(same.changed());
    }

    @Test
    void resettingHandlersRemovesOnlyHandlerSettingsAndHonoursSticky() {
        List<Setting> current = List.of(handler("h", "CONSOLE", "INFO", Setting.Tier.STICKY),
                level("b", "CONSOLE", "WARN", Setting.Tier.FOR), handler("i", "FILE", "DEBUG", Setting.Tier.FOR));
        FleetChanges.Result one = apply(current, FleetChange.resetHandler("FILE", false, "bob", REQUEST));
        assertEquals(List.of("h", "b"), one.next().stream().map(Setting::id).toList());

        FleetChanges.Result kept = apply(current, FleetChange.resetHandler("CONSOLE", false, "bob", REQUEST));
        assertFalse(kept.changed());
        assertTrue(kept.notes().get(0).contains("--include-sticky"), kept.notes().get(0));

        FleetChanges.Result all = apply(current, FleetChange.resetAll(FleetChange.Kind.RESET_HANDLERS, true, "bob",
                REQUEST));
        assertEquals(List.of("b"), all.next().stream().map(Setting::id).toList(), "a logger named CONSOLE stays");

        FleetChanges.Result none = apply(List.of(), FleetChange.resetHandler("FILE", false, "bob", REQUEST));
        assertFalse(none.changed());
        assertTrue(none.notes().get(0).startsWith("Fleet orders sets nothing on handler FILE"), none.notes().get(0));
    }

    @Test
    void keepHandlersIsKeptWithTheLevel() {
        FleetChanges.Result result = apply(List.of(), FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.STICKY,
                null, true, null, "bob", REQUEST));
        assertTrue(result.next().get(0).keepHandlers());
        assertEquals(List.of("com.acme → DEBUG (sticky), handlers kept"), result.changes());
    }

    @Test
    void aPatternsMatchesAreSetInOneChange() {
        List<Setting> current = List.of(level("a", "com.acme.One", "INFO", Setting.Tier.STICKY));
        FleetChanges.Result result = apply(current, FleetChange.setLevels(List.of("com.acme.One", "com.acme.Two"),
                "DEBUG", Setting.Tier.STICKY, null, false, true, null, "bob", REQUEST));
        assertEquals(List.of("n1", "n2"), result.next().stream().map(Setting::id).toList());
        assertTrue(result.next().stream().allMatch(Setting::force));
        assertEquals(List.of("com.acme.One → DEBUG (sticky), was INFO sticky, and the loggers under it",
                "com.acme.Two → DEBUG (sticky), and the loggers under it"), result.changes());

        FleetChanges.Result reset = apply(result.next(), FleetChange.resetLoggers(List.of("com.acme.One",
                "com.acme.Two"), true, "bob", REQUEST));
        assertEquals(List.of(), reset.next());
    }

    @Test
    void stormDetectionIsOneSettingReplacedInPlace() {
        FleetChanges.Result on = apply(List.of(), FleetChange.storms(true, Setting.Tier.FOR, 14_400_000L, null, "bob",
                REQUEST));
        assertEquals(List.of("storm detection → enabled (for 4h)"), on.changes());
        FleetChanges.Result off = apply(on.next(), FleetChange.storms(false, Setting.Tier.STICKY, null, null, "bob",
                REQUEST));
        assertEquals(1, off.next().size());
        assertFalse(off.next().get(0).enabled());
        assertEquals(List.of("storm detection → disabled (sticky), was enabled for 4h"), off.changes());
        FleetChanges.Result again = apply(off.next(), FleetChange.storms(false, Setting.Tier.STICKY, null, null, "bob",
                REQUEST));
        assertFalse(again.changed());
        assertEquals(List.of("Storm detection already is disabled (sticky)."), again.notes());
    }

    @Test
    void theDefaultHandlersAreOneSettingKeptUntilReset() {
        FleetChanges.Result set = apply(List.of(), FleetChange.setDefaultHandlers(List.of("FILE"), "bob", REQUEST));
        assertEquals(List.of("default handlers → FILE"), set.changes());
        FleetChanges.Result again = apply(set.next(), FleetChange.setDefaultHandlers(List.of("FILE", "CONSOLE"), "bob",
                REQUEST));
        assertEquals(1, again.next().size());
        assertEquals(List.of("default handlers → FILE, CONSOLE, was FILE"), again.changes());
        assertFalse(apply(again.next(), FleetChange.setDefaultHandlers(List.of("FILE", "CONSOLE"), "bob", REQUEST))
                .changed());

        FleetChanges.Result reset = apply(again.next(), FleetChange.resetDefaultHandlers("bob", REQUEST));
        assertEquals(List.of(), reset.next(), "no --include-sticky needed, as on one JVM");
        assertTrue(apply(List.of(), FleetChange.resetDefaultHandlers("bob", REQUEST)).notes().get(0)
                .contains("doesn't set the default handlers"));
    }

    @Test
    void aLevelReplacesTheLoggersOldOneInPlace() {
        List<Setting> current = List.of(level("a", "com.acme", "INFO", Setting.Tier.STICKY),
                level("b", "org.x", "WARN", Setting.Tier.STICKY));
        FleetChanges.Result result = apply(current, FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.FOR,
                1_800_000L, "incident 4412", "bob", REQUEST));
        assertTrue(result.changed());
        assertEquals(List.of("n1", "b"), result.next().stream().map(Setting::id).toList(), "a new id, same place");
        Setting set = result.next().get(0);
        assertEquals("DEBUG", set.level());
        assertEquals(1_800_000L, set.timeLeftMillis());
        assertEquals("bob", set.operator());
        assertEquals(REQUEST, set.request());
        assertEquals(5_000L, set.setAtMillis());
        assertEquals(List.of("com.acme → DEBUG (for 30m), was INFO sticky"), result.changes());
    }

    @Test
    void resettingALoggerRemovesItsLevelAndRulesButKeepsStickyOnes() {
        List<Setting> current = List.of(level("a", "com.acme", "DEBUG", Setting.Tier.FOR),
                drop("r1", "com.acme", Setting.Tier.STICKY), drop("r2", "org.x", Setting.Tier.FOR));
        FleetChanges.Result kept = apply(current, FleetChange.resetLogger("com.acme", false, "bob", REQUEST));
        assertEquals(List.of("r1", "r2"), kept.next().stream().map(Setting::id).toList());
        assertEquals(1, kept.notes().size());
        assertTrue(kept.notes().get(0).contains("--include-sticky"), kept.notes().get(0));

        FleetChanges.Result all = apply(current, FleetChange.resetLogger("com.acme", true, "bob", REQUEST));
        assertEquals(List.of("r2"), all.next().stream().map(Setting::id).toList());
        assertEquals(2, all.changes().size());
    }

    @Test
    void aResetWithNothingToResetChangesNothing() {
        FleetChanges.Result result = apply(List.of(), FleetChange.resetLogger("com.acme", false, "bob", REQUEST));
        assertFalse(result.changed());
        assertEquals(List.of("com.acme has no fleet settings in orders."), result.notes());
        assertFalse(apply(List.of(level("a", "x", "INFO", Setting.Tier.STICKY)),
                FleetChange.resetAll(FleetChange.Kind.RESET_LOGGERS, false, "bob", REQUEST)).changed(),
                "sticky kept, so nothing changed");
    }

    @Test
    void aRuleGetsAFreshIdAndWhatLogctlFilledIn() {
        FleetChange add = new FleetChange(FleetChange.Kind.ADD_RULE, "com.acme", null, null, Setting.Kind.TRIM, null,
                false, false, "java.io.IOException", false, null, false, null, "WARN", null, null, 5, Boolean.TRUE,
                Setting.Tier.STICKY, null, false, null, "bob", REQUEST);
        FleetChanges.Result result = apply(List.of(), add);
        assertEquals("n1", result.ruleId());
        Setting rule = result.next().get(0);
        assertEquals(Setting.Kind.TRIM, rule.kind());
        assertEquals(5, rule.frames());
        assertTrue(rule.collapseCauses());
        assertNull(rule.sampleEveryMillis());
        assertEquals("WARN", rule.match().below());
    }

    @Test
    void aDropRuleNeedsSomethingToMatch() {
        FleetChange add = new FleetChange(FleetChange.Kind.ADD_RULE, "com.acme", null, null, Setting.Kind.DROP, null,
                false, false, null, false, null, false, null, "WARN", Boolean.TRUE, 300_000L, null, null,
                Setting.Tier.STICKY, null, false, null, "bob", REQUEST);
        HubRefusedException refused = assertThrows(HubRefusedException.class, () -> apply(List.of(), add));
        assertEquals(HubRefusedException.NOT_APPLICABLE, refused.code());
    }

    @Test
    void alterChangesOnlyWhatItNamesAndKeepsTheId() {
        List<Setting> current = new ArrayList<>(List.of(drop("r1", "com.acme", Setting.Tier.FOR)));
        FleetChanges.Result result = apply(current, alter("r1", "timed out", null, null, null));
        Setting altered = result.next().get(0);
        assertEquals("r1", altered.id());
        assertEquals("timed out", altered.match().message());
        assertEquals("WARN", altered.match().below(), "kept");
        assertEquals(300_000L, altered.sampleEveryMillis(), "kept");
        assertEquals(60_000L, altered.timeLeftMillis(), "no tier given: its lifetime is kept");
        assertEquals("noisy", altered.reason(), "kept");
        assertEquals("bob", altered.operator());

        FleetChanges.Result sticky = apply(current, alter("r1", null, null, Setting.Tier.STICKY, null));
        assertEquals(Setting.Tier.STICKY, sticky.next().get(0).tier());
        assertNull(sticky.next().get(0).timeLeftMillis());
    }

    @Test
    void alterRefusesWhatTheRuleCantTakeAndUnknownIds() {
        List<Setting> current = List.of(drop("r1", "com.acme", Setting.Tier.FOR), level("a", "x", "INFO",
                Setting.Tier.STICKY));
        assertEquals(HubRefusedException.NOT_APPLICABLE, assertThrows(HubRefusedException.class,
                () -> apply(current, alter("r1", null, 3, null, null))).code(), "--frames on a drop rule");
        HubRefusedException unknown = assertThrows(HubRefusedException.class,
                () -> apply(current, alter("r9", "x", null, null, null)));
        assertEquals("Fleet orders has no rule r9. Its rules: r1.", unknown.getMessage());
        assertThrows(HubRefusedException.class, () -> apply(current, alter("a", "x", null, null, null)),
                "a level's id isn't a rule's");
    }

    @Test
    void anAlterThatChangesNothingSavesNothing() {
        List<Setting> current = List.of(drop("r1", "com.acme", Setting.Tier.FOR));
        assertFalse(apply(current, alter("r1", "retrying", null, null, null)).changed());
    }

    @Test
    void resettingARuleHonoursSticky() {
        List<Setting> current = List.of(drop("r1", "com.acme", Setting.Tier.STICKY));
        assertFalse(apply(current, FleetChange.resetRule("r1", false, "bob", REQUEST)).changed());
        assertTrue(apply(current, FleetChange.resetRule("r1", true, "bob", REQUEST)).next().isEmpty());
        assertThrows(HubRefusedException.class, () -> apply(current, FleetChange.resetRule("r2", true, "bob",
                REQUEST)));
    }

    @Test
    void durationsReadAsAPersonWouldWriteThem() {
        assertEquals("4h", FleetChanges.duration(4 * 3_600_000L));
        assertEquals("1h 30m", FleetChanges.duration(5_400_000L));
        assertEquals("2d 3h", FleetChanges.duration((51 * 60 + 5) * 60_000L));
        assertEquals("0s", FleetChanges.duration(10));
    }

    @Test
    void settingAStickyLevelAgainChangesNothingButForRestartsItsTime() {
        List<Setting> sticky = List.of(level("a", "com.acme", "DEBUG", Setting.Tier.STICKY));
        FleetChanges.Result again = apply(sticky, FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.STICKY,
                null, null, "bob", REQUEST));
        assertFalse(again.changed());
        assertEquals(List.of("com.acme already is DEBUG (sticky)."), again.notes());
        assertTrue(apply(sticky, FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.STICKY, null, "why", "bob",
                REQUEST)).changed(), "a new reason is a change");
        List<Setting> timed = List.of(level("a", "com.acme", "DEBUG", Setting.Tier.FOR));
        assertTrue(apply(timed, FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.FOR, 1_800_000L, null, "bob",
                REQUEST)).changed(), "'for' again restarts its time");
    }
}
