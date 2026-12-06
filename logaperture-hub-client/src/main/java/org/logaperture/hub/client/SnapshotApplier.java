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

import org.logaperture.hub.protocol.Messages.Effective;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Snapshot;
import org.logaperture.hub.protocol.Messages.Status;
import org.logaperture.hub.protocol.Setting;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Makes the node's fleet settings match each snapshot (doc/specs/hub.md "Settings on a managed node", #4, #9).
 *
 * <ul>
 *   <li>The first snapshot of a session is taken whatever its revision; after it, only a higher sequence. A snapshot
 *       of an older session is ignored.
 *   <li>Settings are compared whole, never by id: one that sets the same thing in the same way, and ends within
 *       {@link #SAME_END_NANOS} of the node's own copy, is left alone. A level whose logger gets another level is
 *       replaced in place, so the logger never falls back in between.
 *   <li>A setting that failed or is waiting for a logging context is tried again by {@link #retry} (C22).
 * </ul>
 *
 * <p>A setting's time left is counted on {@code System.nanoTime} from when it arrived (#6), here and in the engine.
 */
final class SnapshotApplier {

    /** How far apart the hub's and the node's ends of one setting may be and still be the same setting. */
    static final long SAME_END_NANOS = Duration.ofSeconds(2).toNanos();

    private final NodeEngine engine;
    private final LongSupplier nanoTime;

    /** A setting the node holds, under the hub's current id for it. */
    private static final class Held {
        final Setting applied;
        final long endNanos;
        NodeEngine.Outcome outcome;

        Held(Setting applied, long endNanos, NodeEngine.Outcome outcome) {
            this.applied = applied;
            this.endNanos = endNanos;
            this.outcome = outcome;
        }
    }

    // Guarded by this.
    private Map<String, Held> held = new LinkedHashMap<>();
    private String session;
    private long sequence;
    private long revision;
    private Status status = Status.none();

    SnapshotApplier(NodeEngine engine, LongSupplier nanoTime) {
        this.engine = engine;
        this.nanoTime = nanoTime;
    }

    /** A new session: its first snapshot is taken whatever its revision. */
    synchronized void newSession(String session) {
        this.session = session;
        this.sequence = 0;
    }

    /**
     * Applies {@code snapshot}, received in {@code fromSession}.
     *
     * @return whether it was taken: {@code false} for an older session's, or one not newer than the last
     */
    synchronized boolean apply(String fromSession, Snapshot snapshot) {
        if (!fromSession.equals(session) || snapshot.sequence() <= sequence) {
            return false;
        }
        long now = nanoTime.getAsLong();
        Map<String, Held> next = new LinkedHashMap<>();
        Set<Held> kept = new HashSet<>();
        List<Setting> toApply = new ArrayList<>();
        for (Setting wanted : snapshot.settings()) {
            Held same = null;
            for (Held candidate : held.values()) {
                if (!kept.contains(candidate) && candidate.applied.sameAs(wanted)
                        && closeEnough(candidate.endNanos, end(now, wanted))) {
                    same = candidate;
                    break;
                }
            }
            if (same != null) {
                kept.add(same);
                next.put(wanted.id(), same);
            } else {
                toApply.add(wanted);
            }
        }
        // A rule changed under the same id goes first: the engine holds one rule per id, so the old one must be out
        // before the new one goes in. 'alter rule' keeps the rule's id, so this is its usual path.
        Set<Held> removedFirst = new HashSet<>();
        for (Setting wanted : toApply) {
            Held old = held.get(wanted.id());
            if (wanted.kind() != Setting.Kind.LEVEL && old != null && !kept.contains(old) && old.outcome.ok()
                    && old.applied.kind() != Setting.Kind.LEVEL) {
                // the change that altered it removes it
                engine.remove(old.applied, snapshot.revision(), wanted.request(), wanted.operator());
                removedFirst.add(old);
            }
        }
        Set<String> replacedLoggers = new HashSet<>();
        for (Setting wanted : toApply) {
            Held added = new Held(wanted, end(now, wanted), applyOne(wanted, now, snapshot.revision()));
            next.put(wanted.id(), added);
            if (wanted.kind() == Setting.Kind.LEVEL && added.outcome.ok()) {
                replacedLoggers.add(wanted.logger());
            }
        }
        for (Held gone : held.values()) {
            if (kept.contains(gone) || removedFirst.contains(gone) || !gone.outcome.ok()) {
                continue; // still wanted, already removed, or never applied
            }
            if (gone.applied.kind() == Setting.Kind.LEVEL && replacedLoggers.contains(gone.applied.logger())) {
                continue; // the new level took its place, so the logger never fell back
            }
            boolean removedByThisRevision = snapshot.revision() == revision + 1 && gone.endNanos - now > 0;
            engine.remove(gone.applied, snapshot.revision(), removedByThisRevision ? snapshot.request() : null,
                    removedByThisRevision ? snapshot.operator() : null);
        }
        held = next;
        sequence = snapshot.sequence();
        revision = snapshot.revision();
        status = buildStatus();
        return true;
    }

    /** Tries again every setting that failed or is waiting, with the time it still has (C22). */
    synchronized boolean retry() {
        long now = nanoTime.getAsLong();
        boolean changed = false;
        for (Held entry : held.values()) {
            if (entry.outcome.ok() || entry.outcome.result() == Result.UNSUPPORTED) {
                continue;
            }
            if (entry.endNanos != Long.MAX_VALUE && now - entry.endNanos >= 0) {
                continue; // it ended while it couldn't be applied
            }
            NodeEngine.Outcome outcome = applyOne(entry.applied.withTimeLeft(timeLeftMillis(entry.endNanos, now)),
                    now, revision);
            if (!outcome.equals(entry.outcome)) {
                entry.outcome = outcome;
                changed = true;
            }
        }
        if (changed) {
            status = buildStatus();
        }
        return changed;
    }

    /** What the next poll reports. */
    synchronized Status status() {
        return status;
    }

    private NodeEngine.Outcome applyOne(Setting setting, long now, long fromRevision) {
        Duration timeLeft = setting.timeLeftMillis() == null ? null : Duration.ofMillis(setting.timeLeftMillis());
        try {
            return engine.apply(setting, timeLeft, fromRevision);
        } catch (RuntimeException e) {
            return NodeEngine.Outcome.failed("error", String.valueOf(e));
        }
    }

    private Status buildStatus() {
        List<SettingResult> results = new ArrayList<>();
        List<Effective> effective = new ArrayList<>();
        Set<String> loggers = new HashSet<>();
        for (Map.Entry<String, Held> entry : held.entrySet()) {
            NodeEngine.Outcome outcome = entry.getValue().outcome;
            results.add(new SettingResult(entry.getKey(), outcome.result(), outcome.code(), outcome.message()));
            Setting setting = entry.getValue().applied;
            if (setting.kind() == Setting.Kind.LEVEL && loggers.add(setting.logger())) {
                String level = engine.effectiveLevel(setting.logger());
                if (level != null) {
                    effective.add(new Effective(setting.logger(), level));
                }
            }
        }
        return new Status(sequence, revision, results, effective);
    }

    private static long end(long now, Setting setting) {
        return setting.timeLeftMillis() == null ? Long.MAX_VALUE
                : now + Duration.ofMillis(setting.timeLeftMillis()).toNanos();
    }

    private static boolean closeEnough(long a, long b) {
        if (a == Long.MAX_VALUE || b == Long.MAX_VALUE) {
            return a == b;
        }
        return Math.abs(a - b) <= SAME_END_NANOS;
    }

    private static Long timeLeftMillis(long endNanos, long now) {
        return endNanos == Long.MAX_VALUE ? null : Math.max(1, Duration.ofNanos(endNanos - now).toMillis());
    }
}
