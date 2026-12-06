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

import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Expiry that counts down on {@code System.nanoTime}, not the wall clock (doc/specs/hub.md #6): a {@code for} setting
 * made in this run of the engine ends when its time is up, even if the wall clock is changed meanwhile.
 *
 * <p>Every {@code for} expiry the engine computes goes through {@link #expiresAt}, which also records a monotonic
 * deadline for it, keyed by the wall-clock instant it returns. The sweeps and the "still live" checks ask {@link
 * #isDue}: an expiry with a recorded deadline is due by that deadline; any other (a setting resumed from the state file,
 * made by an earlier run) falls back to the wall clock, as before. What is shown and saved stays the wall-clock
 * instant, so audit records and {@code logctl} line up with the application's own logs.
 *
 * <p>Off until {@link #enable} is called, by the composition root that sweeps on real time (the containers' sweepers):
 * a caller that passes its own {@code now}, as the engine's tests do, keeps wall-clock expiry.
 */
public final class MonotonicExpiry {

    /** Past this many recorded deadlines, the ones already due are dropped. */
    private static final int PRUNE_ABOVE = 10_000;

    private static final Map<Instant, Long> DEADLINES = new ConcurrentHashMap<>();
    private static volatile LongSupplier nanoTime = System::nanoTime;
    private static volatile boolean enabled;

    private MonotonicExpiry() {
    }

    /** Turns monotonic deadlines on for the rest of this JVM's life. */
    public static void enable() {
        enabled = true;
    }

    /** {@code now + expiresIn}, with a monotonic deadline recorded for it once {@link #enable enabled}. */
    public static Instant expiresAt(Instant now, Duration expiresIn) {
        Instant expiresAt = now.plus(expiresIn);
        if (!enabled) {
            return expiresAt;
        }
        if (DEADLINES.size() > PRUNE_ABOVE) {
            prune();
        }
        DEADLINES.put(expiresAt, nanoTime.getAsLong() + expiresIn.toNanos());
        return expiresAt;
    }

    /** Whether something that expires at {@code expiresAt} has expired, {@code now} being the wall-clock time. */
    public static boolean isDue(Instant expiresAt, Instant now) {
        Long deadline = enabled ? DEADLINES.get(expiresAt) : null;
        if (deadline == null) {
            return !expiresAt.isAfter(now);
        }
        return nanoTime.getAsLong() - deadline >= 0;
    }

    private static void prune() {
        long now = nanoTime.getAsLong();
        for (Iterator<Long> deadlines = DEADLINES.values().iterator(); deadlines.hasNext();) {
            if (now - deadlines.next() >= 0) {
                deadlines.remove();
            }
        }
    }

    /** For tests: the clock deadlines are counted on. */
    static void useClock(LongSupplier clock) {
        nanoTime = clock;
    }

    /** For tests: forgets every recorded deadline, turns monotonic deadlines off, and goes back to the real clock. */
    static void reset() {
        DEADLINES.clear();
        nanoTime = System::nanoTime;
        enabled = false;
    }
}
