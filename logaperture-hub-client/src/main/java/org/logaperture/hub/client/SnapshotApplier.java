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

import org.logaperture.hub.protocol.Messages;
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

    /**
     * How long after the node's first snapshot a missing handler is waited for rather than reported missing
     * (doc/specs/hub-more-commands.md M4): on WildFly handler names are known only some seconds after the start.
     */
    static final long HANDLER_GRACE_NANOS = Duration.ofMinutes(1).toNanos();

    /** The code of a handler setting that waits for its handler's name (M4). */
    static final String HANDLER_NOT_YET = Messages.SettingResult.HANDLER_NOT_YET;

    private final NodeEngine engine;
    private final LongSupplier nanoTime;

    /** A setting the node holds, under the hub's current id for it. */
    private static final class Held {
        final Setting applied;
        final long endNanos;
        NodeEngine.Outcome outcome;
        /** Whether the engine was told it ended (M5). */
        boolean endedTold;

        Held(Setting applied, long endNanos, NodeEngine.Outcome outcome) {
            this.applied = applied;
            this.endNanos = endNanos;
            this.outcome = outcome;
        }
    }

    // Settings of a kind this node doesn't know (M13), by id, for the status. Guarded by this.
    private Map<String, Messages.Snapshot.Unknown> unknown = new LinkedHashMap<>();
    /** When the first snapshot of this JVM came, for {@link #HANDLER_GRACE_NANOS}; 0 before it. */
    private long firstSnapshotNanos;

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
        if (firstSnapshotNanos == 0) {
            firstSnapshotNanos = now == 0 ? 1 : now;
        }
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
        // Handlers before loggers (M5): a logger raised in the same snapshot then finds the fleet's handler setting in
        // place, as on a node that saw the two changes one after the other, so every node ends up the same.
        // The default handlers go first of all: they decide which handlers follow a raised logger (M10).
        List<Setting> handlersFirst = new ArrayList<>();
        for (Setting.Kind first : List.of(Setting.Kind.DEFAULT_HANDLERS, Setting.Kind.HANDLER)) {
            for (Setting wanted : toApply) {
                if (wanted.kind() == first) {
                    handlersFirst.add(wanted);
                }
            }
        }
        for (Setting wanted : toApply) {
            if (wanted.kind() != Setting.Kind.DEFAULT_HANDLERS && wanted.kind() != Setting.Kind.HANDLER) {
                handlersFirst.add(wanted);
            }
        }
        toApply = handlersFirst;
        // A rule changed under the same id goes first: the engine holds one rule per id, so the old one must be out
        // before the new one goes in. 'alter rule' keeps the rule's id, so this is its usual path.
        Set<Held> removedFirst = new HashSet<>();
        for (Setting wanted : toApply) {
            Held old = held.get(wanted.id());
            if (isRule(wanted) && old != null && !kept.contains(old) && old.outcome.ok() && isRule(old.applied)) {
                // the change that altered it removes it
                engine.remove(old.applied, snapshot.revision(), wanted.request(), wanted.operator());
                removedFirst.add(old);
            }
            // A forced level replaced by one without --force: the loggers it forced go back first, as the new level
            // won't (M6). Replacing in place would leave them forced, unlike a node that joined now.
            if (wanted.kind() == Setting.Kind.LEVEL && !wanted.force()) {
                for (Held earlier : held.values()) {
                    if (!kept.contains(earlier) && earlier.outcome.ok() && earlier.applied.kind() == Setting.Kind.LEVEL
                            && earlier.applied.force() && earlier.applied.logger().equals(wanted.logger())) {
                        engine.remove(earlier.applied, snapshot.revision(), wanted.request(), wanted.operator());
                        removedFirst.add(earlier);
                    }
                }
            }
        }
        // A forced level finds the loggers under it that keep a level of their own (M6), the fleet's included: a level
        // this snapshot drops under it goes first, or the force would skip it and its removal then leave it unforced,
        // unlike a node that joined now.
        Set<String> levelsWanted = new HashSet<>();
        for (Setting wanted : snapshot.settings()) {
            if (wanted.kind() == Setting.Kind.LEVEL) {
                levelsWanted.add(wanted.logger());
            }
        }
        for (Setting wanted : toApply) {
            if (wanted.kind() != Setting.Kind.LEVEL || !wanted.force()) {
                continue;
            }
            for (Held gone : held.values()) {
                if (!kept.contains(gone) && !removedFirst.contains(gone) && gone.outcome.ok()
                        && gone.applied.kind() == Setting.Kind.LEVEL && !levelsWanted.contains(gone.applied.logger())
                        && isUnder(wanted.logger(), gone.applied.logger())) {
                    engine.remove(gone.applied, snapshot.revision(), snapshot.request(), snapshot.operator());
                    removedFirst.add(gone);
                }
            }
        }
        Set<String> replacedLoggers = new HashSet<>();
        Set<String> replacedHandlers = new HashSet<>();
        boolean replacedDefaultHandlers = false;
        boolean replacedStorms = false;
        for (Setting wanted : toApply) {
            Held added = new Held(wanted, end(now, wanted), applyOne(wanted, now, snapshot.revision()));
            next.put(wanted.id(), added);
            if (wanted.kind() == Setting.Kind.LEVEL && added.outcome.ok()) {
                replacedLoggers.add(wanted.logger());
            } else if (wanted.kind() == Setting.Kind.HANDLER && added.outcome.ok()) {
                replacedHandlers.add(wanted.handler());
            } else if (wanted.kind() == Setting.Kind.DEFAULT_HANDLERS && added.outcome.ok()) {
                replacedDefaultHandlers = true;
            } else if (wanted.kind() == Setting.Kind.STORMS && added.outcome.ok()) {
                replacedStorms = true;
            }
        }
        for (Held gone : held.values()) {
            if (kept.contains(gone) || removedFirst.contains(gone) || !gone.outcome.ok()) {
                continue; // still wanted, already removed, or never applied
            }
            if (gone.applied.kind() == Setting.Kind.LEVEL && replacedLoggers.contains(gone.applied.logger())) {
                continue; // the new level took its place, so the logger never fell back
            }
            if (gone.applied.kind() == Setting.Kind.HANDLER && replacedHandlers.contains(gone.applied.handler())) {
                continue; // likewise for a handler: removing the old one would reset the new one
            }
            if (gone.applied.kind() == Setting.Kind.DEFAULT_HANDLERS && replacedDefaultHandlers) {
                continue; // and for the default handlers
            }
            if (gone.applied.kind() == Setting.Kind.STORMS && replacedStorms) {
                continue; // and for storm detection
            }
            boolean removedByThisRevision = snapshot.revision() == revision + 1 && gone.endNanos - now > 0;
            engine.remove(gone.applied, snapshot.revision(), removedByThisRevision ? snapshot.request() : null,
                    removedByThisRevision ? snapshot.operator() : null);
        }
        held = next;
        unknown = new LinkedHashMap<>();
        for (Messages.Snapshot.Unknown setting : snapshot.unknown()) {
            unknown.put(setting.id(), setting);
        }
        sequence = snapshot.sequence();
        revision = snapshot.revision();
        status = buildStatus();
        return true;
    }

    /** Tries again every setting that failed or is waiting, with the time it still has (C22). */
    synchronized boolean retry() {
        return retry(false);
    }

    /**
     * Tries again what waits for a handler's name, in the node's first minute (M4); the link calls this every 2 s.
     * Also tells the engine about handler settings that ended (M5).
     */
    synchronized boolean retrySoon() {
        return retry(true);
    }

    /** Whether {@link #retrySoon} has anything to do: the first minute isn't over, and something waits. */
    synchronized boolean wantsSoon() {
        if (firstSnapshotNanos == 0 || nanoTime.getAsLong() - firstSnapshotNanos >= HANDLER_GRACE_NANOS) {
            return false;
        }
        for (Held entry : held.values()) {
            if (!entry.outcome.ok() && entry.outcome.result() != Result.UNSUPPORTED || partlyThere(entry)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Default handlers applied with only some of their names (M10): in the node's first minute the others may still
     * get their names, as a missing handler may (M4), so the setting is applied again until then.
     */
    private boolean partlyThere(Held entry) {
        return entry.outcome.ok() && Messages.SettingResult.HANDLERS_MISSING.equals(entry.outcome.code())
                && firstSnapshotNanos != 0 && nanoTime.getAsLong() - firstSnapshotNanos < HANDLER_GRACE_NANOS;
    }

    private boolean retry(boolean soon) {
        long now = nanoTime.getAsLong();
        boolean changed = false;
        tellEnded(now);
        if (soon && !wantsSoon()) {
            return false;
        }
        for (Held entry : held.values()) {
            if ((entry.outcome.ok() && !partlyThere(entry)) || entry.outcome.result() == Result.UNSUPPORTED) {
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

    /**
     * Tells the engine about each applied handler or storm detection setting whose time is up (M5, M11): the engine
     * has put the handler back by itself, and a logger the fleet still raises should have it follow again; storm
     * detection goes back to the position the node started with. Once per setting, even while the hub is away.
     */
    private void tellEnded(long now) {
        for (Held entry : held.values()) {
            boolean endsItself = entry.applied.kind() == Setting.Kind.HANDLER
                    || entry.applied.kind() == Setting.Kind.STORMS; // the node puts storm detection back (M11)
            if (endsItself && entry.outcome.ok() && !entry.endedTold
                    && entry.endNanos != Long.MAX_VALUE && now - entry.endNanos >= 0) {
                entry.endedTold = true;
                try {
                    engine.ended(entry.applied, revision);
                } catch (RuntimeException e) {
                    // nothing follows again, as on one JVM after the handler's own change ends
                }
            }
        }
    }

    /** Whether {@code name} is a logger under {@code parent}, as the API's DescendantLevel.isUnder decides it. */
    private static boolean isUnder(String parent, String name) {
        if (name.equals(parent)) {
            return false;
        }
        return "ROOT".equals(parent) || parent.isEmpty() || name.startsWith(parent + ".");
    }

    /** What the next poll reports. */
    synchronized Status status() {
        return status;
    }

    private NodeEngine.Outcome applyOne(Setting setting, long now, long fromRevision) {
        Duration timeLeft = setting.timeLeftMillis() == null ? null : Duration.ofMillis(setting.timeLeftMillis());
        NodeEngine.Outcome outcome;
        try {
            outcome = engine.apply(setting, timeLeft, fromRevision);
        } catch (RuntimeException e) {
            return NodeEngine.Outcome.failed("error", String.valueOf(e));
        }
        if (Messages.SettingResult.NO_SUCH_HANDLER.equals(outcome.code()) && firstSnapshotNanos != 0
                && now - firstSnapshotNanos < HANDLER_GRACE_NANOS) {
            // M4: in the node's first minute, its handlers may not have their names yet
            return NodeEngine.Outcome.waiting(HANDLER_NOT_YET, setting.handler() != null
                    ? "handler " + setting.handler() + " isn't there yet; waiting for its name."
                    : "none of the handlers " + String.join(", ", setting.handlers())
                            + " is there yet; waiting for their names.");
        }
        return outcome;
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
        for (Messages.Snapshot.Unknown setting : unknown.values()) {
            results.add(new SettingResult(setting.id(), Result.UNSUPPORTED, Messages.SettingResult.UNKNOWN_SETTING,
                    "This node's version doesn't know " + setting.what() + "."));
        }
        return new Status(sequence, revision, results, effective);
    }

    private static boolean isRule(Setting setting) {
        return setting.kind() == Setting.Kind.DROP || setting.kind() == Setting.Kind.TRIM;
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
