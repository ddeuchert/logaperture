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

import org.logaperture.hub.control.HubNodeData;
import org.logaperture.hub.control.HubNodeResultData;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Messages;
import org.logaperture.hub.protocol.Messages.Answer;
import org.logaperture.hub.protocol.Messages.Join;
import org.logaperture.hub.protocol.Messages.Joined;
import org.logaperture.hub.protocol.Messages.Leave;
import org.logaperture.hub.protocol.Messages.Poll;
import org.logaperture.hub.protocol.Messages.PollReply;
import org.logaperture.hub.protocol.Messages.Read;
import org.logaperture.hub.protocol.Messages.Refusal;
import org.logaperture.hub.protocol.Messages.Snapshot;
import org.logaperture.hub.protocol.Messages.Status;
import org.logaperture.hub.protocol.Names;
import org.logaperture.hub.protocol.Protocol;
import org.logaperture.hub.protocol.Setting;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.LongSupplier;

/**
 * The nodes connected to the hub (doc/specs/hub.md "The connection"): their sessions, held polls and snapshots.
 *
 * <p>A poll with nothing new is parked, not answered, until the fleet changes or {@code poll.hold} ends; {@link #tick}
 * answers those that are due and drops nodes that stopped polling. Replies are written only after this class's lock
 * is released, and fleets are created on disk before it is taken, so neither a slow client nor slow storage holds up
 * another node.
 *
 * <p>A read (slice 4) is queued on the node's session and goes out with its next poll reply, at once when a poll is
 * held; the node's {@link Answer} completes it. A read whose node disconnects fails then.
 */
final class Nodes {

    /** What the hub knows about one fleet, as of now. */
    record FleetView(String name, long revision, List<Map<String, Object>> storedSettings, String unavailableReason,
            String request, String operator) {

        FleetView(String name, long revision, List<Map<String, Object>> storedSettings, String unavailableReason) {
            this(name, revision, storedSettings, unavailableReason, null, null);
        }

        boolean available() {
            return unavailableReason == null;
        }
    }

    /** The hub's side: whether it is serving, and its fleets. */
    interface Fleets {
        boolean serving();

        /** The fleet with this key, or {@code null} when there is none. */
        FleetView fleet(String key);

        /**
         * The fleet named {@code name}, created if there is none (S5, #16).
         *
         * @throws Refused when it can't be created: a limit, or the hub stopped serving
         */
        FleetView fleetForJoin(String name, String byNode) throws Refused;
    }

    /** A request the hub won't answer as asked, with the HTTP status and code to answer with. */
    static final class Refused extends Exception {
        final int status;
        final String code;

        Refused(int status, String code, String message) {
            super(message);
            this.status = status;
            this.code = code;
        }
    }

    /** An HTTP reply: status, JSON body, and the session secret header for a join. */
    record Reply(int status, Map<String, Object> body, String secret) {
    }

    /** Sends one reply; called at most once, never while this class's lock is held. */
    @FunctionalInterface
    interface Responder {
        void send(Reply reply);
    }

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final long LOG_REFUSALS_EVERY_NANOS = 60_000_000_000L;

    private final HubConfig config;
    private final Tokens tokens;
    private final Fleets fleets;
    private final String hubName;
    private final String hubVersion;
    private final LongSupplier nanoTime;
    private final LongSupplier wallMillis;
    private final java.util.concurrent.Executor replies;

    // Guarded by this.
    private final Map<String, Session> sessions = new HashMap<>();
    private final Map<String, Session> byNode = new HashMap<>();
    private final Map<String, Long> loggedRefusals = new HashMap<>();
    private final Map<String, Departed> departed = new LinkedHashMap<>();

    /** How long a node that disconnected is still named in a change's results. */
    static final long DEPARTED_KEPT_NANOS = java.util.concurrent.TimeUnit.HOURS.toNanos(1);
    private static final int MAX_DEPARTED = 10_000;

    /** A node that disconnected, as it last stood. */
    private record Departed(String node, String instance, String fleetKey, Status status, long leftAt) {
    }

    private static final class Session {
        final String id;
        final byte[] secret;
        final String fleetKey;
        final String fleetName;
        final Join join;
        final String peer;
        byte[] token;
        long lastSeen;
        long sequence;
        long sentRevision = -1;
        Status status = Status.none();
        Waiting waiting;
        final List<Queued> queued = new ArrayList<>();
        final Map<String, CompletableFuture<Answer>> asked = new HashMap<>();

        Session(String id, byte[] secret, String fleetKey, String fleetName, Join join, String peer, byte[] token,
                long now) {
            this.id = id;
            this.secret = secret;
            this.fleetKey = fleetKey;
            this.fleetName = fleetName;
            this.join = join;
            this.peer = peer;
            this.token = token;
            this.lastSeen = now;
        }

        String describe() {
            return "node " + join.instance() + " (" + join.node() + ") of fleet " + fleetName;
        }
    }

    private record Waiting(Responder out, String request, long until) {
    }

    /** A read waiting for the node's next poll, and when the hub stops waiting for its answer. */
    private record Queued(Read read, long deadline) {
    }

    /** A read on its way to a node: its request id, and its answer once it comes. */
    record Asked(String id, CompletableFuture<Answer> answer) {
    }

    /** At most this many reads wait for one node at once. */
    static final int MAX_READS_PER_NODE = 64;

    /** A reply to send once the lock is released. */
    private record Pending(Responder out, Reply reply) {
    }

    Nodes(HubConfig config, Tokens tokens, Fleets fleets, String hubName, String hubVersion, LongSupplier nanoTime,
            LongSupplier wallMillis) {
        this(config, tokens, fleets, hubName, hubVersion, nanoTime, wallMillis, replyThreads());
    }

    /** As above, with {@code replies} running each reply sent to a poll other than the caller's own. */
    Nodes(HubConfig config, Tokens tokens, Fleets fleets, String hubName, String hubVersion, LongSupplier nanoTime,
            LongSupplier wallMillis, java.util.concurrent.Executor replies) {
        this.replies = replies;
        this.config = config;
        this.tokens = tokens;
        this.fleets = fleets;
        this.hubName = hubName;
        this.hubVersion = hubVersion;
        this.nanoTime = nanoTime;
        this.wallMillis = wallMillis;
    }

    // ---- join

    void join(String peer, String token, Map<String, Object> body, Responder out) {
        String request = request(body);
        Join join;
        try {
            long protocol = Messages.protocolOf(body);
            if (protocol != Protocol.VERSION) {
                refuse(out, peer, 409, Refusal.PROTOCOL, "This node speaks hub protocol " + protocol + "; hub "
                        + hubName + " (" + hubVersion + ") speaks " + Protocol.VERSION + ". Upgrade the "
                        + (protocol > Protocol.VERSION ? "hub" : "node") + ".", request);
                return;
            }
            join = Join.read(body);
        } catch (JsonException e) {
            refuse(out, peer, 400, Refusal.BAD_MESSAGE, "The join can't be read: " + e.getMessage(), request);
            return;
        }
        byte[] fingerprint = tokens.accept(token);
        if (fingerprint == null) {
            refuse(out, peer, 401, Refusal.BAD_TOKEN, "The join token isn't one hub " + hubName + " accepts.",
                    request);
            return;
        }
        if (!fleets.serving()) {
            refuse(out, peer, 503, Refusal.MAINTENANCE, "Hub " + hubName + " isn't answering nodes now.", request);
            return;
        }
        String key = Names.key(join.fleet());
        FleetView fleet;
        try {
            fleet = fleets.fleetForJoin(join.fleet(), join.instance());
        } catch (Refused e) {
            refuse(out, peer, e.status, e.code, e.getMessage(), request);
            return;
        }
        List<Pending> pending = new ArrayList<>();
        Reply reply;
        synchronized (this) {
            String limit = limitReached(join, key);
            if (limit != null) {
                logRefusal(peer, Refusal.LIMIT, limit);
                reply = refusal(429, Refusal.LIMIT, limit, request);
            } else {
                reply = addSession(join, key, fleet, peer, fingerprint, pending);
            }
        }
        send(pending);
        out.send(reply);
    }

    /** Why another node can't join, or {@code null}. A node joining again doesn't count twice. */
    private String limitReached(Join join, String key) {
        Session replaced = byNode.get(join.node());
        int inFleet = 0;
        for (Session session : sessions.values()) {
            if (session.fleetKey.equals(key) && session != replaced) {
                inFleet++;
            }
        }
        int total = sessions.size() - (replaced == null ? 0 : 1);
        HubConfig.NodeSettings limits = config.nodes();
        if (total >= limits.maxNodes()) {
            return "Hub " + hubName + " has its most nodes connected (" + HubConfig.MAX_NODES + "="
                    + limits.maxNodes() + ").";
        }
        if (inFleet >= limits.maxNodesPerFleet()) {
            return "Fleet " + join.fleet() + " has its most nodes connected (" + HubConfig.MAX_NODES_PER_FLEET + "="
                    + limits.maxNodesPerFleet() + ").";
        }
        return null;
    }

    private Reply addSession(Join join, String key, FleetView fleet, String peer, byte[] fingerprint,
            List<Pending> pending) {
        Session old = byNode.remove(join.node());
        if (old != null) {
            end(old, pending, 410, Refusal.SESSION_ENDED, "The node joined again.");
        }
        byte[] secret = new byte[32];
        RANDOM.nextBytes(secret);
        String secretText = HexFormat.of().formatHex(secret);
        Session session = new Session(newId(), Tokens.fingerprint(secretText), key, fleet.name(), join, peer,
                fingerprint, nanoTime.getAsLong());
        sessions.put(session.id, session);
        byNode.put(join.node(), session);
        departed.remove(join.node());
        Snapshot snapshot = fleet.available() ? nextSnapshot(session, fleet) : null;
        Joined joined = new Joined(join.fleet(), join.node(), session.id, join.request(), hubName, hubVersion,
                List.of(Protocol.CAPABILITY_LEVELS, Protocol.CAPABILITY_RULES),
                config.nodes().pollHold().toMillis(), snapshot);
        Log.info(session.describe() + " joined from " + peer + (old != null ? ", replacing its last session" : "")
                + (fleet.available() ? "" : "; the fleet is unavailable (" + fleet.unavailableReason() + ")"));
        return new Reply(200, joined.toJson(), secretText);
    }

    // ---- poll

    void poll(String peer, String token, String secret, Map<String, Object> body, Responder out) {
        String request = request(body);
        Poll poll;
        try {
            poll = Poll.read(body);
        } catch (JsonException e) {
            refuse(out, peer, 400, Refusal.BAD_MESSAGE, "The poll can't be read: " + e.getMessage(), request);
            return;
        }
        byte[] fingerprint = tokens.accept(token);
        if (fingerprint == null) {
            refuse(out, peer, 401, Refusal.BAD_TOKEN, "The join token isn't one hub " + hubName + " accepts.",
                    request);
            return;
        }
        if (!fleets.serving()) {
            refuse(out, peer, 503, Refusal.MAINTENANCE, "Hub " + hubName + " isn't answering nodes now.", request);
            return;
        }
        List<Pending> pending = new ArrayList<>();
        Reply now = null;
        synchronized (this) {
            // Read under the lock: a change saved before it is seen here, and one saved after it finds this poll
            // parked, so fleetChanged answers it (reading the view takes no lock of the hub's).
            FleetView fleet = fleets.fleet(Names.key(poll.fleet()));
            Session session = sessions.get(poll.session());
            Reply refusal = checkSession(session, secret, poll.fleet(), poll.node(), request);
            if (refusal != null) {
                now = refusal;
            } else {
                session.token = fingerprint; // a node reads its token at each attempt, and may have the new one
                session.lastSeen = nanoTime.getAsLong();
                session.status = poll.status();
                if (session.waiting != null) {
                    // the node gave up on that poll and may not read its reply, so it carries no reads
                    pending.add(new Pending(session.waiting.out, new Reply(200, new PollReply(session.join.fleet(),
                            session.join.node(), session.id, session.waiting.request, null).toJson(), null)));
                    session.waiting = null;
                }
                if (fleet != null && fleet.available() && session.sentRevision != fleet.revision()) {
                    now = snapshotReply(session, fleet, request);
                } else if (!session.queued.isEmpty()) {
                    now = idle(session, request);
                } else {
                    session.waiting = new Waiting(out, request,
                            nanoTime.getAsLong() + config.nodes().pollHold().toNanos());
                }
            }
        }
        send(pending);
        if (now != null) {
            out.send(now);
        }
    }

    // ---- leave

    void leave(String peer, String token, String secret, Map<String, Object> body, Responder out) {
        String request = request(body);
        Leave leave;
        try {
            leave = Leave.read(body);
        } catch (JsonException e) {
            refuse(out, peer, 400, Refusal.BAD_MESSAGE, "The goodbye can't be read: " + e.getMessage(), request);
            return;
        }
        if (tokens.accept(token) == null) {
            refuse(out, peer, 401, Refusal.BAD_TOKEN, "The join token isn't one hub " + hubName + " accepts.",
                    request);
            return;
        }
        List<Pending> pending = new ArrayList<>();
        Reply reply;
        synchronized (this) {
            Session session = sessions.get(leave.session());
            Reply refusal = checkSession(session, secret, leave.fleet(), leave.node(), request);
            if (refusal != null) {
                reply = refusal;
            } else {
                remove(session);
                if (session.waiting != null) {
                    pending.add(new Pending(session.waiting.out, idle(session, session.waiting.request)));
                }
                Map<String, Object> left = new LinkedHashMap<>();
                left.put("protocol", (long) Protocol.VERSION);
                left.put("type", "left");
                left.put("request", request);
                reply = new Reply(200, left, null);
                Log.info(session.describe() + " left");
            }
        }
        send(pending);
        out.send(reply);
    }

    // ---- answer

    /** A node's answer to a read. A late one, for a read that has given up, is thanked and dropped. */
    void answer(String peer, String token, String secret, Map<String, Object> body, Responder out) {
        String request = request(body);
        Answer answer;
        try {
            answer = Answer.read(body);
        } catch (JsonException e) {
            refuse(out, peer, 400, Refusal.BAD_MESSAGE, "The answer can't be read: " + e.getMessage(), request);
            return;
        }
        if (tokens.accept(token) == null) {
            refuse(out, peer, 401, Refusal.BAD_TOKEN, "The join token isn't one hub " + hubName + " accepts.",
                    request);
            return;
        }
        Reply reply;
        CompletableFuture<Answer> waiting = null;
        synchronized (this) {
            Session session = sessions.get(answer.session());
            Reply refusal = checkSession(session, secret, answer.fleet(), answer.node(), request);
            if (refusal != null) {
                reply = refusal;
            } else {
                session.lastSeen = nanoTime.getAsLong();
                waiting = session.asked.remove(answer.to());
                Map<String, Object> thanks = new LinkedHashMap<>();
                thanks.put("protocol", (long) Protocol.VERSION);
                thanks.put("type", "answered");
                thanks.put("request", request);
                reply = new Reply(200, thanks, null);
            }
        }
        if (waiting != null) {
            waiting.complete(answer);
        }
        out.send(reply);
    }

    // ---- the hub's side

    /** The nodes connected to the fleet with this key, by name then id (slice 4's reads). */
    synchronized List<HubNodeData> nodes(String fleetKey) {
        List<HubNodeData> nodes = new ArrayList<>();
        for (Session session : sessions.values()) {
            if (session.fleetKey.equals(fleetKey)) {
                nodes.add(new HubNodeData(session.join.instance(), session.join.node(), session.join.agentVersion(),
                        session.join.capabilities().contains(Protocol.CAPABILITY_READS)));
            }
        }
        nodes.sort(java.util.Comparator.comparing(HubNodeData::getNode).thenComparing(HubNodeData::getId));
        return nodes;
    }

    /**
     * Asks node {@code nodeId} of the fleet for a read: sent at once if the node has a poll held, else with its next
     * poll reply. The caller waits for the answer, then calls {@link #forget} if it gave up.
     *
     * @throws Refused when the node isn't connected to that fleet, is too old for reads, or has too many waiting
     */
    Asked ask(String fleetKey, String nodeId, String operation, List<Object> args, long timeLeftMillis)
            throws Refused {
        Pending pending = null;
        Asked asked;
        synchronized (this) {
            Session session = byNode.get(nodeId);
            if (session == null || !session.fleetKey.equals(fleetKey)) {
                throw new Refused(404, Refusal.SESSION_ENDED, "Node " + nodeId + " isn't connected to this fleet.");
            }
            if (!session.join.capabilities().contains(Protocol.CAPABILITY_READS)) {
                throw new Refused(409, Refusal.PROTOCOL, "Node " + session.join.instance() + " runs LogAperture "
                        + session.join.agentVersion() + ", which doesn't answer reads through the hub.");
            }
            if (session.asked.size() >= MAX_READS_PER_NODE) {
                throw new Refused(429, Refusal.LIMIT, "Node " + session.join.instance() + " has "
                        + MAX_READS_PER_NODE + " reads waiting already.");
            }
            Read read = new Read(newId(), operation, args, timeLeftMillis);
            asked = new Asked(read.request(), new CompletableFuture<>());
            session.asked.put(read.request(), asked.answer());
            session.queued.add(new Queued(read, nanoTime.getAsLong()
                    + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeLeftMillis)));
            if (session.waiting != null) {
                pending = new Pending(session.waiting.out, idle(session, session.waiting.request));
                session.waiting = null;
            }
        }
        if (pending != null) {
            send(List.of(pending));
        }
        return asked;
    }

    /** Forgets a read that gave up waiting, so a late answer finds nothing and the node isn't sent it. */
    synchronized void forget(String nodeId, String readId) {
        Session session = byNode.get(nodeId);
        if (session != null) {
            session.asked.remove(readId);
            session.queued.removeIf(queued -> queued.read().request().equals(readId));
        }
    }

    /** Sends the fleet's new snapshot to every node of it that is waiting (slice 3's changes call this). */
    void fleetChanged(String fleetKey) {
        FleetView fleet = fleets.fleet(fleetKey);
        if (fleet == null || !fleet.available()) {
            return;
        }
        List<Pending> pending = new ArrayList<>();
        synchronized (this) {
            for (Session session : sessions.values()) {
                if (session.fleetKey.equals(fleetKey) && session.waiting != null
                        && session.sentRevision != fleet.revision()) {
                    pending.add(new Pending(session.waiting.out,
                            snapshotReply(session, fleet, session.waiting.request)));
                    session.waiting = null;
                }
            }
        }
        send(pending);
    }

    /**
     * Ends every session, as the hub stops answering nodes (maintenance or exit). Held polls get 503, so the nodes
     * keep their settings and join again once the hub serves.
     */
    void endAll(String why) {
        List<Pending> pending = new ArrayList<>();
        synchronized (this) {
            for (Session session : List.copyOf(sessions.values())) {
                remove(session);
                if (session.waiting != null) {
                    pending.add(new Pending(session.waiting.out, refusal(503, Refusal.MAINTENANCE, why,
                            session.waiting.request)));
                }
            }
        }
        send(pending);
    }

    /**
     * Answers the polls whose hold has ended, drops nodes that went quiet, and closes the sessions of tokens no longer
     * accepted. {@code tokensChanged} is what the caller's {@link Tokens#reload} returned.
     */
    void tick(boolean tokensChanged) {
        long now = nanoTime.getAsLong();
        long dropAfter = config.nodes().dropAfter().toNanos();
        List<Pending> pending = new ArrayList<>();
        synchronized (this) {
            for (Session session : List.copyOf(sessions.values())) {
                if (tokensChanged && !tokens.stillAccepted(session.token)) {
                    Log.info(session.describe() + " was closed: its join token is no longer accepted");
                    end(session, pending, 401, Refusal.BAD_TOKEN, "The join token is no longer accepted.");
                } else if (session.waiting != null && now - session.waiting.until >= 0) {
                    pending.add(new Pending(session.waiting.out, idle(session, session.waiting.request)));
                    session.waiting = null;
                    session.lastSeen = now;
                } else if (session.waiting == null && now - session.lastSeen > dropAfter) {
                    Log.info(session.describe() + " was dropped: no poll for "
                            + config.nodes().dropAfter().toSeconds() + " s");
                    remove(session);
                }
            }
        }
        send(pending);
    }

    /** The nodes connected to the fleet with this key. */
    synchronized int connected(String fleetKey) {
        int count = 0;
        for (Session session : sessions.values()) {
            if (session.fleetKey.equals(fleetKey)) {
                count++;
            }
        }
        return count;
    }

    /** The highest revision sent to, or reported by, any connected node of the fleet; 0 with none. */
    synchronized long highestRevision(String fleetKey) {
        long highest = 0;
        for (Session session : sessions.values()) {
            if (session.fleetKey.equals(fleetKey)) {
                highest = Math.max(highest, session.sentRevision);
                if (session.status.sequence() != 0) {
                    highest = Math.max(highest, session.status.revision());
                }
            }
        }
        return highest;
    }

    /** The latest status each connected node of the fleet reported, by node id (for tests and slice 4's reads). */
    synchronized Map<String, Status> statuses(String fleetKey) {
        Map<String, Status> statuses = new LinkedHashMap<>();
        for (Session session : sessions.values()) {
            if (session.fleetKey.equals(fleetKey)) {
                statuses.put(session.join.node(), session.status);
            }
        }
        return statuses;
    }

    /**
     * How each node of the fleet stands with {@code revision} (C7): connected nodes by name, then those that
     * disconnected in the last hour.
     *
     * @param describe names a setting by its id, for the detail of what didn't apply
     */
    synchronized List<HubNodeResultData> results(String fleetKey, long revision,
            java.util.function.Function<String, String> describe) {
        return results(fleetKey, revision, describe, null);
    }

    /**
     * @param made the ids of the settings {@code revision} made or changed, or {@code null} when not known (the hub
     *             restarted since): a setting that can never work on a node ({@link #lasting}) counts against the
     *             change that made it, and is a note behind {@code applied} for the others
     *             (doc/specs/hub-more-commands.md M3)
     */
    synchronized List<HubNodeResultData> results(String fleetKey, long revision,
            java.util.function.Function<String, String> describe, Set<String> made) {
        long now = nanoTime.getAsLong();
        List<HubNodeResultData> connected = new ArrayList<>();
        for (Session session : sessions.values()) {
            if (session.fleetKey.equals(fleetKey)) {
                connected.add(result(session.join.node(), session.join.instance(), session.status, revision, true,
                        null, describe, made));
            }
        }
        List<HubNodeResultData> gone = new ArrayList<>();
        for (Departed node : departed.values()) {
            if (node.fleetKey().equals(fleetKey) && now - node.leftAt() <= DEPARTED_KEPT_NANOS) {
                String ago = "disconnected " + FleetChanges.duration(
                        java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(now - node.leftAt())) + " ago";
                gone.add(result(node.node(), node.instance(), node.status(), revision, false, ago, describe, made));
            }
        }
        java.util.Comparator<HubNodeResultData> byName = java.util.Comparator.comparing(HubNodeResultData::getNode)
                .thenComparing(HubNodeResultData::getId);
        connected.sort(byName);
        gone.sort(byName);
        connected.addAll(gone);
        return connected;
    }

    /**
     * Whether {@code result} says the setting can never work on this node, rather than not yet: a kind or handler it
     * hasn't got, or rules on Logback. A handler still waited for counts too: it ends applied or as a handler the node
     * hasn't got, and in neither case is it a later change's doing.
     */
    static boolean lasting(Messages.SettingResult result) {
        return result.result() == Messages.Result.UNSUPPORTED || Messages.SettingResult.NO_SUCH_HANDLER.equals(
                result.code()) || Messages.SettingResult.HANDLER_NOT_YET.equals(result.code());
    }

    private static HubNodeResultData result(String node, String instance, Status status, long revision,
            boolean connected, String gone, java.util.function.Function<String, String> describe, Set<String> made) {
        long reported = status.sequence() == 0 ? -1 : status.revision();
        if (reported < revision) {
            String detail = gone != null ? gone : reported < 0 ? "hasn't reported yet" : "on revision " + reported;
            return new HubNodeResultData(instance, node, HubNodeResultData.OUT_OF_DATE, detail, connected, reported);
        }
        List<String> problems = new ArrayList<>();
        boolean allApplied = true;
        for (Messages.SettingResult result : status.results()) {
            if (result.result() == Messages.Result.APPLIED) {
                if (Messages.SettingResult.FORCED.equals(result.code()) && made != null
                        && !made.contains(result.id())) {
                    continue; // how many loggers a force set is news for its own change only (M6)
                }
                if (result.message() != null) { // applied, with a note (#478: the handlers didn't follow)
                    problems.add(describe.apply(result.id()) + ": " + result.message());
                }
            } else if (made != null && !made.contains(result.id()) && lasting(result)) {
                // an earlier change's, which said so then (M3): a note now
                problems.add(describe.apply(result.id()) + ": " + (result.code() == null ? "not here"
                        : result.code()) + (result.message() == null ? "" : ", " + result.message()));
            } else {
                allApplied = false;
                problems.add(describe.apply(result.id()) + ": " + result.result().name().toLowerCase(
                        java.util.Locale.ROOT) + (result.code() == null ? "" : " (" + result.code() + ")")
                        + (result.message() == null ? "" : ", " + result.message()));
            }
        }
        if (gone != null) {
            problems.add(gone);
        }
        String state = allApplied ? HubNodeResultData.APPLIED : HubNodeResultData.PARTLY;
        return new HubNodeResultData(instance, node, state, String.join("; ", problems), connected, reported);
    }

    // ---- helpers, all called with the lock held unless named otherwise

    private Reply checkSession(Session session, String secret, String fleet, String node, String request) {
        if (session == null) {
            return refusal(410, Refusal.SESSION_ENDED, "The session has ended; join again.", request);
        }
        if (secret == null || !MessageDigest.isEqual(session.secret, Tokens.fingerprint(secret))) {
            return refusal(403, Refusal.BAD_SECRET, "The session secret doesn't match.", request);
        }
        if (!session.fleetKey.equals(Names.key(fleet)) || !session.join.node().equals(node)) {
            return refusal(400, Refusal.BAD_MESSAGE, "The session belongs to another node or fleet.", request);
        }
        return null;
    }

    private Reply snapshotReply(Session session, FleetView fleet, String request) {
        Snapshot snapshot = nextSnapshot(session, fleet);
        return new Reply(200, new PollReply(session.join.fleet(), session.join.node(), session.id, request, snapshot,
                takeReads(session)).toJson(), null);
    }

    /**
     * The reads queued for the node, which this reply carries, each with the time the hub still waits for it (Q4).
     * One the hub has stopped waiting for is dropped.
     */
    private List<Read> takeReads(Session session) {
        long now = nanoTime.getAsLong();
        List<Read> reads = new ArrayList<>();
        for (Queued queued : session.queued) {
            long left = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(queued.deadline() - now);
            Read read = queued.read();
            if (left <= 0) {
                session.asked.remove(read.request());
            } else {
                reads.add(new Read(read.request(), read.operation(), read.args(), Math.min(left,
                        read.timeLeftMillis())));
            }
        }
        session.queued.clear();
        return reads;
    }

    private Snapshot nextSnapshot(Session session, FleetView fleet) {
        long now = wallMillis.getAsLong();
        List<Setting> settings = new ArrayList<>();
        for (Map<String, Object> stored : fleet.storedSettings()) {
            Setting setting = Setting.fromStored(stored, now);
            if (setting != null) {
                settings.add(setting);
            }
        }
        Snapshot snapshot = new Snapshot(session.sequence + 1, fleet.revision(), settings, fleet.request(),
                fleet.operator()); // may throw: built first
        session.sequence = snapshot.sequence();
        session.sentRevision = fleet.revision();
        return snapshot;
    }

    private Reply idle(Session session, String request) {
        return new Reply(200, new PollReply(session.join.fleet(), session.join.node(), session.id, request, null,
                takeReads(session)).toJson(), null);
    }

    private void end(Session session, List<Pending> pending, int status, String code, String why) {
        remove(session);
        if (session.waiting != null) {
            pending.add(new Pending(session.waiting.out, refusal(status, code, why, session.waiting.request)));
            session.waiting = null;
        }
    }

    private void remove(Session session) {
        for (CompletableFuture<Answer> waiting : session.asked.values()) {
            // nobody waits on these with dependent actions, so completing them under the lock runs nothing else
            waiting.completeExceptionally(new Refused(410, Refusal.SESSION_ENDED, "Node " + session.join.instance()
                    + " disconnected before it answered."));
        }
        session.asked.clear();
        session.queued.clear();
        sessions.remove(session.id);
        byNode.remove(session.join.node(), session);
        long now = nanoTime.getAsLong();
        departed.remove(session.join.node());
        departed.put(session.join.node(), new Departed(session.join.node(), session.join.instance(), session.fleetKey,
                session.status, now));
        departed.values().removeIf(gone -> now - gone.leftAt() > DEPARTED_KEPT_NANOS);
        while (departed.size() > MAX_DEPARTED) {
            departed.remove(departed.keySet().iterator().next());
        }
    }

    private static Reply refusal(int status, String code, String message, String request) {
        return new Reply(status, new Refusal(code, message, request).toJson(), null);
    }

    /** Refuses, logging refused joins and tokens at most once a minute for each peer and reason. Takes the lock. */
    private void refuse(Responder out, String peer, int status, String code, String message, String request) {
        synchronized (this) {
            logRefusal(peer, code, message);
        }
        out.send(refusal(status, code, message, request));
    }

    private void logRefusal(String peer, String code, String message) {
        if (code.equals(Refusal.MAINTENANCE)) {
            return;
        }
        long now = nanoTime.getAsLong();
        String key = peer + " " + code;
        Long last = loggedRefusals.get(key);
        if (last != null && now - last < LOG_REFUSALS_EVERY_NANOS) {
            return;
        }
        if (loggedRefusals.size() > 1000) {
            loggedRefusals.clear();
        }
        loggedRefusals.put(key, now);
        Log.info("refused a node at " + peer + " (" + code + "): " + message);
    }

    /**
     * Sends replies to polls other than the caller's own, each on a thread of its own, so a node that stops reading
     * its connection holds up nobody else: not the hub's lock, the tick, nor another node's reply.
     */
    private void send(List<Pending> pending) {
        for (Pending reply : pending) {
            Runnable sendIt = () -> {
                try {
                    reply.out.send(reply.reply);
                } catch (RuntimeException e) {
                    // the connection is gone; the node polls or joins again
                }
            };
            try {
                replies.execute(sendIt);
            } catch (java.util.concurrent.RejectedExecutionException stopping) {
                sendIt.run();
            }
        }
    }

    /** Daemon threads, one per reply in flight, kept a minute when idle. */
    private static java.util.concurrent.Executor replyThreads() {
        java.util.concurrent.ThreadFactory daemons = task -> {
            Thread thread = new Thread(task, "hub-reply");
            thread.setDaemon(true);
            return thread;
        };
        return java.util.concurrent.Executors.newCachedThreadPool(daemons);
    }

    private static String request(Map<String, Object> body) {
        Object request = body == null ? null : body.get("request");
        return request instanceof String text && text.length() <= 64 ? text : null;
    }

    private static String newId() {
        byte[] id = new byte[16];
        RANDOM.nextBytes(id);
        return HexFormat.of().formatHex(id);
    }
}
