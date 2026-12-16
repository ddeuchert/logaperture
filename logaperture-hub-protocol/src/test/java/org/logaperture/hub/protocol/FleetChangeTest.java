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
package org.logaperture.hub.protocol;

import org.junit.jupiter.api.Test;
import org.logaperture.hub.protocol.Messages.Snapshot;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code logctl}'s changes to a fleet, request ids, and similar fleet names (doc/specs/hub.md, #7, #17, C17). */
class FleetChangeTest {

    private static final String REQUEST = "3f1c2a9e-0b7d-4c55-9a1e-6d2f0c8b7e11";

    private static FleetChange roundTrip(FleetChange change) {
        return FleetChange.read(Json.parseObject(Json.write(change.toJson())));
    }

    @Test
    void everyKindSurvivesTheWire() {
        List<FleetChange> changes = List.of(
                FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.FOR, 1_800_000L, "incident 4412", "alice",
                        REQUEST),
                FleetChange.resetLogger("com.acme", true, "alice", REQUEST),
                FleetChange.resetAll(FleetChange.Kind.RESET_RULES, false, "alice", REQUEST),
                FleetChange.resetRule("r-1a2b3c4d", false, "alice", REQUEST),
                new FleetChange(FleetChange.Kind.ADD_RULE, "com.acme", null, null, Setting.Kind.DROP, "retrying",
                        true, false, null, false, null, false, Boolean.TRUE, "WARN", Boolean.TRUE, 300_000L, null,
                        null, Setting.Tier.STICKY, null, false, null, "alice", REQUEST),
                new FleetChange(FleetChange.Kind.ALTER_RULE, null, null, "r-1a2b3c4d", null, null, false, true,
                        "java.io.IOException", false, null, true, Boolean.FALSE, null, null, null, 7, Boolean.FALSE,
                        null, null, false, "narrower", "alice", REQUEST),
                FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.STICKY, null, true, null, "alice", REQUEST),
                FleetChange.setHandler("CONSOLE", "AUTO", Setting.Tier.FOR, 60_000L, "noisy", "alice", REQUEST),
                FleetChange.resetHandler("CONSOLE", true, "alice", REQUEST),
                FleetChange.resetAll(FleetChange.Kind.RESET_HANDLERS, false, "alice", REQUEST));
        for (FleetChange change : changes) {
            assertEquals(change, roundTrip(change), change.kind().toString());
        }
    }

    @Test
    void stormDetectionChangesSurviveTheWireAndNeedATier() {
        FleetChange enable = FleetChange.storms(true, Setting.Tier.FOR, 3_600_000L, "incident", "alice", REQUEST);
        assertEquals(FleetChange.Kind.ENABLE_STORMS, enable.kind());
        assertEquals(enable, roundTrip(enable));
        FleetChange disable = FleetChange.storms(false, Setting.Tier.STICKY, null, null, "alice", REQUEST);
        assertEquals(disable, roundTrip(disable));
        assertThrows(JsonException.class, () -> FleetChange.storms(true, null, null, null, "alice", REQUEST));
    }

    @Test
    void severalLoggersForceAndTheDefaultHandlersSurviveTheWire() {
        List<FleetChange> changes = List.of(
                FleetChange.setLevels(List.of("a.One", "b.Two"), "DEBUG", Setting.Tier.FOR, 60_000L, false, true, null,
                        "alice", REQUEST),
                FleetChange.resetLoggers(List.of("a.One", "b.Two"), true, "alice", REQUEST),
                FleetChange.setDefaultHandlers(List.of("FILE", "CONSOLE"), "alice", REQUEST),
                FleetChange.resetDefaultHandlers("alice", REQUEST));
        for (FleetChange change : changes) {
            assertEquals(change, roundTrip(change), change.kind().toString());
        }
        assertEquals("a.One", FleetChange.setLevels(List.of("a.One"), "DEBUG", Setting.Tier.STICKY, null, false,
                false, null, "alice", REQUEST).logger(), "one logger is sent as before");
        List<String> tooMany = java.util.stream.IntStream.rangeClosed(0, FleetChange.MAX_LOGGERS)
                .mapToObj(i -> "l" + i).toList();
        assertThrows(JsonException.class, () -> FleetChange.setLevels(tooMany, "DEBUG", Setting.Tier.STICKY, null,
                false, false, null, "alice", REQUEST));
    }

    @Test
    void aFleetSettingIsNeverForTheSession() {
        assertThrows(JsonException.class, () -> FleetChange.setLevel("com.acme", "DEBUG", null, null, null, "alice",
                REQUEST), "#7: a tier is required, and 'session' has no wire form");
        assertThrows(JsonException.class, () -> FleetChange.setLevel("com.acme", "DEBUG", Setting.Tier.FOR, 0L,
                null, "alice", REQUEST));
    }

    @Test
    void theRequestIdAndOperatorAreChecked() {
        assertThrows(JsonException.class, () -> FleetChange.resetLogger("com.acme", false, "alice", "a b"));
        assertThrows(JsonException.class, () -> FleetChange.resetLogger("com.acme", false, "", REQUEST));
        assertThrows(JsonException.class, () -> FleetChange.resetLogger("com.acme", false, "alice\nforged=1",
                REQUEST), "no control characters in what is audited");
    }

    @Test
    void settingsAndSnapshotsCarryTheRequest() {
        Setting setting = new Setting("l-1", Setting.Kind.LEVEL, "com.acme", "DEBUG", null, null, 0, false,
                Setting.Tier.STICKY, null, null, "alice", 1L, REQUEST);
        assertEquals(REQUEST, Setting.read(setting.toJson()).request());
        assertTrue(setting.sameAs(new Setting("l-2", Setting.Kind.LEVEL, "com.acme", "DEBUG", null, null, 0, false,
                Setting.Tier.STICKY, null, null, "alice", 2L, "other-request")), "the request isn't compared (#4)");
        Snapshot snapshot = new Snapshot(1, 4, List.of(setting), REQUEST, "alice");
        Snapshot read = Snapshot.read(Json.parseObject(Json.write(snapshot.toJson())));
        assertEquals(REQUEST, read.request());
        assertEquals("alice", read.operator());
        assertNull(Snapshot.read(Json.parseObject(Json.write(new Snapshot(1, 0, List.of()).toJson()))).request());
    }

    @Test
    void similarFleetNames() {
        assertTrue(Names.similar("KeywordService", "KeywordServices"));
        assertTrue(Names.similar("keyword-service", "KeywordService"), "separators ignored");
        assertTrue(Names.similar("orders", "ordesr"));
        assertFalse(Names.similar("orders", "ORDERS"), "the same fleet, not a similar one");
        assertFalse(Names.similar("orders", "billing"));
        assertFalse(Names.similar("api", "ui"), "short names need to be closer");
        assertTrue(Names.similar("api", "apl"));
    }
}
