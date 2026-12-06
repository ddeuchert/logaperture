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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.logaperture.api.Level;
import org.logaperture.api.PersistenceTier;
import org.logaperture.api.SetLevelOptions;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Expiry on the monotonic clock (doc/specs/hub.md #6) and the per-call origin of a change (C17). */
class MonotonicExpiryTest {

    private final AtomicLong nanos = new AtomicLong(1_000_000_000_000L);
    private FakeLoggingAdapter adapter;
    private InMemoryAuditLog auditLog;
    private LevelControlService service;

    @BeforeEach
    void setUp() {
        MonotonicExpiry.reset();
        MonotonicExpiry.useClock(nanos::get);
        adapter = new FakeLoggingAdapter(Level.INFO);
        auditLog = new InMemoryAuditLog();
        service = new LevelControlService(adapter, new BaselineRegistry(), new OverrideRegistry(),
                CapabilityPolicy.allowAll(), auditLog, new InMemoryStateStore(), "app-user", "jmx");
    }

    @AfterEach
    void tearDown() {
        MonotonicExpiry.reset();
    }

    private org.logaperture.api.LoggerInfo info(String name) {
        return service.listLoggers(name).stream().filter(info -> info.name().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void offByDefaultTheWallClockDecides() {
        Instant now = Instant.parse("2026-12-05T10:00:00Z");
        Instant expiresAt = MonotonicExpiry.expiresAt(now, Duration.ofMinutes(1));
        assertFalse(MonotonicExpiry.isDue(expiresAt, now.plusSeconds(59)));
        assertTrue(MonotonicExpiry.isDue(expiresAt, now.plusSeconds(60)));
    }

    @Test
    void enabledTheMonotonicClockDecidesWhateverTheWallClockSays() {
        MonotonicExpiry.enable();
        Instant now = Instant.parse("2026-12-05T10:00:00Z");
        Instant expiresAt = MonotonicExpiry.expiresAt(now, Duration.ofMinutes(1));
        assertFalse(MonotonicExpiry.isDue(expiresAt, now.plus(Duration.ofHours(5))), "the wall clock jumped ahead");
        nanos.addAndGet(Duration.ofSeconds(59).toNanos());
        assertFalse(MonotonicExpiry.isDue(expiresAt, now.minus(Duration.ofHours(5))));
        nanos.addAndGet(Duration.ofSeconds(1).toNanos());
        assertTrue(MonotonicExpiry.isDue(expiresAt, now.minus(Duration.ofHours(5))), "the wall clock jumped back");
    }

    @Test
    void anExpiryFromAnEarlierRunFallsBackToTheWallClock() {
        MonotonicExpiry.enable();
        Instant resumed = Instant.parse("2026-12-05T10:00:00Z");
        assertFalse(MonotonicExpiry.isDue(resumed, resumed.minusSeconds(1)));
        assertTrue(MonotonicExpiry.isDue(resumed, resumed));
    }

    @Test
    void aForOverrideEndsOnTheMonotonicClock() {
        MonotonicExpiry.enable();
        service.setLogger("com.acme", Level.DEBUG, SetLevelOptions.forDuration(Duration.ofMinutes(10)));
        assertEquals(PersistenceTier.FOR, info("com.acme").overrideTier());
        service.sweepExpiredOverrides(Instant.now().plus(Duration.ofDays(1)));
        assertEquals(Level.DEBUG, adapter.effectiveLevel("com.acme"), "a wall clock a day ahead doesn't end it");
        nanos.addAndGet(Duration.ofMinutes(10).toNanos());
        service.sweepExpiredOverrides(Instant.now());
        assertEquals(Level.INFO, adapter.effectiveLevel("com.acme"));
    }

    @Test
    void aChangeMadeInsideACallOriginIsRecordedAsItsOwn() {
        CallOrigin.as(CallOrigin.HUB_SOURCE, "fleet=Orders revision=3 operator=alice", () -> service.setLogger(
                "com.acme", Level.DEBUG, SetLevelOptions.withReason("incident 42")));
        AuditRecord record = auditLog.records().get(auditLog.records().size() - 1);
        assertEquals("hub", record.source());
        assertEquals("app-user", record.principal(), "the principal stays the JVM's account");
        assertEquals("fleet=Orders revision=3 operator=alice", record.origin());
        assertEquals("hub", info("com.acme").overrideSource());
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        new StderrAuditLog(new java.io.PrintStream(bytes, true), null).record(record);
        assertTrue(bytes.toString().contains(" source=hub ") && bytes.toString().contains(
                " reason=incident 42 fleet=Orders revision=3 operator=alice"), bytes.toString());

        service.setLogger("org.other", Level.WARN, SetLevelOptions.defaults());
        AuditRecord outside = auditLog.records().get(auditLog.records().size() - 1);
        assertEquals("jmx", outside.source(), "outside it, the service's own");
        assertEquals(null, outside.origin());
    }
}
