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

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.hub.control.HubNodeResultData;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.Messages;
import org.logaperture.hub.protocol.Messages.Join;
import org.logaperture.hub.protocol.Messages.Joined;
import org.logaperture.hub.protocol.Messages.Leave;
import org.logaperture.hub.protocol.Messages.Poll;
import org.logaperture.hub.protocol.Messages.PollReply;
import org.logaperture.hub.protocol.Messages.Refusal;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Status;
import org.logaperture.hub.protocol.Names;
import org.logaperture.hub.protocol.Protocol;
import org.logaperture.hub.protocol.Setting;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The hub's sessions, held polls and snapshots (doc/specs/hub.md "The connection", S2.1, S5, #4, #8, C10, C11). */
class NodesTest {

    private static final String TOKEN = "join-token-0123456789";
    private static final String NEXT_TOKEN = "join-token-abcdefghij";

    @TempDir
    Path temp;

    private final AtomicLong nanos = new AtomicLong(1_000_000_000L);
    private final AtomicLong wall = new AtomicLong(1_700_000_000_000L);
    private final Map<String, Nodes.FleetView> fleets = new LinkedHashMap<>();
    private final List<String> created = new ArrayList<>();
    private boolean serving = true;
    private Path tokensFile;
    private Tokens tokens;
    private Nodes nodes;
    private HubConfig.NodeSettings settings;

    /** One request's reply, once it is sent. */
    private static final class Caught implements Nodes.Responder {
        Nodes.Reply reply;
        int calls;

        @Override
        public void send(Nodes.Reply reply) {
            this.reply = reply;
            calls++;
        }

        int status() {
            return reply == null ? -1 : reply.status();
        }

        String code() {
            return (String) reply.body().get("code");
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        Log.to(new PrintStream(OutputStream.nullOutputStream()));
        tokensFile = Files.writeString(temp.resolve("tokens"), "# current\n" + TOKEN + "\n");
        settings = new HubConfig.NodeSettings(tokensFile, Duration.ofSeconds(25), Duration.ofSeconds(90), 3, 2, 3);
        build();
    }

    /** Replies to other polls run on the caller's thread, so tests see them at once; one test uses threads. */
    private java.util.concurrent.Executor replies = Runnable::run;

    private void build() {
        HubConfig config = new HubConfig("test-hub", null, null, null, temp, Duration.ofSeconds(5),
                Duration.ofSeconds(15), Duration.ofSeconds(5), settings);
        tokens = new Tokens(tokensFile);
        tokens.reload();
        Nodes.Fleets view = new Nodes.Fleets() {
            @Override
            public boolean serving() {
                return serving;
            }

            @Override
            public Nodes.FleetView fleet(String key) {
                return fleets.get(key);
            }

            @Override
            public Nodes.FleetView fleetForJoin(String name, String byNode) throws Nodes.Refused {
                Nodes.FleetView known = fleets.get(Names.key(name));
                if (known != null) {
                    return known;
                }
                if (fleets.size() >= 3) {
                    throw new Nodes.Refused(429, Refusal.LIMIT, "too many fleets");
                }
                created.add(name);
                Nodes.FleetView fleet = new Nodes.FleetView(name, 0, List.of(), null);
                fleets.put(Names.key(name), fleet);
                return fleet;
            }
        };
        nodes = new Nodes(config, tokens, view, "test-hub", "1.1.0", nanos::get, wall::get, replies);
    }

    private static Map<String, Object> stored(Setting setting, long now) {
        return setting.toStored(now);
    }

    private void setFleet(String name, long revision, Setting... settings) {
        List<Map<String, Object>> stored = new ArrayList<>();
        for (Setting setting : settings) {
            stored.add(stored(setting, wall.get()));
        }
        fleets.put(Names.key(name), new Nodes.FleetView(name, revision, stored, null));
    }

    private static Setting level(String id, String logger, String level, Long timeLeft) {
        return new Setting(id, Setting.Kind.LEVEL, logger, level, null, null, 0, false,
                timeLeft == null ? Setting.Tier.STICKY : Setting.Tier.FOR, timeLeft, null, "alice", 1L);
    }

    private static Join join(String fleet, String node) {
        return new Join(fleet, node, "r-" + node, node + "-instance", "1.1.0", "21", "agent", "none",
                List.of("jul"), List.of("levels"));
    }

    private record Session(String id, String secret, Joined joined) {
    }

    private Session joinOk(String fleet, String node) {
        Caught out = new Caught();
        nodes.join("10.0.0.1", TOKEN, join(fleet, node).toJson(), out);
        assertEquals(200, out.status(), () -> String.valueOf(out.reply.body()));
        Joined joined = Joined.read(out.reply.body());
        assertNotNull(out.reply.secret());
        return new Session(joined.session(), out.reply.secret(), joined);
    }

    private Caught poll(Session session, String fleet, String node, Status status) {
        Caught out = new Caught();
        nodes.poll("10.0.0.1", TOKEN, session.secret(), new Poll(fleet, node, session.id(), "p-1", status).toJson(),
                out);
        return out;
    }

    @Test
    void aJoinCreatesTheFleetAndAlwaysGetsASnapshot() {
        Session session = joinOk("KeywordService", "n-1");
        assertEquals(List.of("KeywordService"), created);
        assertEquals(1, session.joined().snapshot().sequence());
        assertEquals(List.of(), session.joined().snapshot().settings(), "an empty snapshot all the same (#4)");
        assertEquals(25_000, session.joined().pollHoldMillis());
        joinOk("keywordservice", "n-2");
        assertEquals(List.of("KeywordService"), created, "names are compared without case");
        assertEquals(2, nodes.connected("keywordservice"));
    }

    @Test
    void aPollWithNothingNewIsHeldUntilTheHoldEnds() {
        Session session = joinOk("KeywordService", "n-1");
        Caught held = poll(session, "KeywordService", "n-1", Status.none());
        assertNull(held.reply, "held, not answered");
        nanos.addAndGet(Duration.ofSeconds(24).toNanos());
        nodes.tick(false);
        assertNull(held.reply);
        nanos.addAndGet(Duration.ofSeconds(1).toNanos());
        nodes.tick(false);
        assertEquals(200, held.status());
        assertNull(PollReply.read(held.reply.body()).snapshot(), "nothing new");
    }

    @Test
    void aChangeAnswersTheHeldPollWithTheNextSnapshot() {
        setFleet("KeywordService", 4, level("s1", "com.acme", "DEBUG", null));
        Session session = joinOk("KeywordService", "n-1");
        assertEquals(4, session.joined().snapshot().revision());
        Caught held = poll(session, "KeywordService", "n-1", Status.none());
        assertNull(held.reply);
        wall.addAndGet(10_000);
        setFleet("KeywordService", 5, level("s1", "com.acme", "DEBUG", null), level("s2", "org.x", "WARN", 60_000L));
        nodes.fleetChanged("keywordservice");
        PollReply reply = PollReply.read(held.reply.body());
        assertEquals(2, reply.snapshot().sequence());
        assertEquals(5, reply.snapshot().revision());
        assertEquals(2, reply.snapshot().settings().size());
        assertEquals(1, held.calls);
    }

    @Test
    void aSnapshotLeavesOutSettingsThatEndedAndCountsTimeDown() {
        setFleet("KeywordService", 1, level("s1", "com.acme", "DEBUG", 60_000L), level("s2", "org.x", "WARN", 5_000L));
        wall.addAndGet(20_000);
        Session session = joinOk("KeywordService", "n-1");
        List<Setting> settings = session.joined().snapshot().settings();
        assertEquals(1, settings.size());
        assertEquals(40_000L, settings.get(0).timeLeftMillis());
    }

    @Test
    void aPollAfterAMissedChangeGetsItAtOnce() {
        setFleet("KeywordService", 1);
        Session session = joinOk("KeywordService", "n-1");
        setFleet("KeywordService", 2, level("s1", "com.acme", "DEBUG", null));
        Caught out = poll(session, "KeywordService", "n-1", Status.none());
        assertEquals(2, PollReply.read(out.reply.body()).snapshot().revision());
    }

    @Test
    void theNodesStatusIsKept() {
        Session session = joinOk("KeywordService", "n-1");
        Status status = new Status(1, 0, List.of(new SettingResult("s1", Result.FAILED, "no-context", null)),
                List.of());
        poll(session, "KeywordService", "n-1", status);
        assertEquals(status, nodes.statuses("keywordservice").get("n-1"));
    }

    @Test
    void requestsOutsideTheSessionAreRefused() {
        Session session = joinOk("KeywordService", "n-1");
        Caught wrongSecret = new Caught();
        nodes.poll("10.0.0.1", TOKEN, "not-it", new Poll("KeywordService", "n-1", session.id(), "p", Status.none())
                .toJson(), wrongSecret);
        assertEquals(403, wrongSecret.status());
        Caught unknown = new Caught();
        nodes.poll("10.0.0.1", TOKEN, session.secret(), new Poll("KeywordService", "n-1", "nosuchsession", "p",
                Status.none()).toJson(), unknown);
        assertEquals(410, unknown.status());
        assertEquals(Refusal.SESSION_ENDED, unknown.code());
        Caught otherNode = poll(session, "KeywordService", "n-2", Status.none());
        assertEquals(400, otherNode.status());
        Caught badToken = new Caught();
        nodes.poll("10.0.0.1", "wrong-token-0123456789", session.secret(), new Poll("KeywordService", "n-1",
                session.id(), "p", Status.none()).toJson(), badToken);
        assertEquals(401, badToken.status());
        Caught garbage = new Caught();
        nodes.poll("10.0.0.1", TOKEN, session.secret(), Map.of("protocol", 1L, "type", "poll"), garbage);
        assertEquals(400, garbage.status());
    }

    @Test
    void joiningAgainReplacesTheOldSession() {
        Session first = joinOk("KeywordService", "n-1");
        Caught held = poll(first, "KeywordService", "n-1", Status.none());
        Session second = joinOk("KeywordService", "n-1");
        assertEquals(410, held.status(), "the old session's held poll ends");
        assertEquals(1, nodes.connected("keywordservice"));
        assertEquals(410, poll(first, "KeywordService", "n-1", Status.none()).status());
        assertNull(poll(second, "KeywordService", "n-1", Status.none()).reply);
    }

    @Test
    void limitsAreKept() {
        joinOk("A", "n-1");
        joinOk("A", "n-2");
        Caught perFleet = new Caught();
        nodes.join("10.0.0.1", TOKEN, join("A", "n-3").toJson(), perFleet);
        assertEquals(429, perFleet.status());
        assertTrue(((String) perFleet.reply.body().get("message")).contains("limits.nodes-per-fleet=2"));
        joinOk("B", "n-3");
        Caught total = new Caught();
        nodes.join("10.0.0.1", TOKEN, join("B", "n-4").toJson(), total);
        assertEquals(429, total.status());
        assertTrue(((String) total.reply.body().get("message")).contains("limits.nodes=3"));
        joinOk("A", "n-1"); // joining again doesn't count twice
        joinOk("C", "n-1"); // nor does moving fleet
        Caught fleetLimit = new Caught();
        nodes.join("10.0.0.1", TOKEN, join("D", "n-2").toJson(), fleetLimit);
        assertEquals(429, fleetLimit.status());
    }

    @Test
    void aQuietNodeIsDropped() {
        Session session = joinOk("KeywordService", "n-1");
        nanos.addAndGet(Duration.ofSeconds(91).toNanos());
        nodes.tick(false);
        assertEquals(0, nodes.connected("keywordservice"));
        assertEquals(410, poll(session, "KeywordService", "n-1", Status.none()).status());
    }

    @Test
    void aNodeWaitingOnAPollIsNotDropped() {
        Session session = joinOk("KeywordService", "n-1");
        for (int i = 0; i < 8; i++) {
            Caught held = poll(session, "KeywordService", "n-1", Status.none());
            nanos.addAndGet(Duration.ofSeconds(25).toNanos());
            nodes.tick(false);
            assertEquals(200, held.status());
        }
        assertEquals(1, nodes.connected("keywordservice"));
    }

    @Test
    void aRevokedTokenClosesItsSessions() throws Exception {
        Session moves = joinOk("KeywordService", "n-1");
        Session stays = joinOk("KeywordService", "n-2");
        Files.writeString(tokensFile, TOKEN + "\n" + NEXT_TOKEN + "\n");
        assertTrue(tokens.reload());
        nodes.tick(true);
        assertEquals(2, nodes.connected("keywordservice"), "two tokens during a change");
        Caught moved = new Caught();
        nodes.poll("10.0.0.1", NEXT_TOKEN, moves.secret(), new Poll("KeywordService", "n-1", moves.id(), "p",
                Status.none()).toJson(), moved);
        assertNull(moved.reply, "n-1 read the new token and polls with it");
        Caught oldToken = poll(stays, "KeywordService", "n-2", Status.none());
        assertNull(oldToken.reply);

        Files.writeString(tokensFile, NEXT_TOKEN + "\n");
        assertTrue(tokens.reload());
        nodes.tick(true);
        assertEquals(401, oldToken.status(), "n-2 still used the old token");
        assertNull(moved.reply);
        assertEquals(1, nodes.connected("keywordservice"));
        Caught refused = new Caught();
        nodes.join("10.0.0.1", TOKEN, join("KeywordService", "n-3").toJson(), refused);
        assertEquals(401, refused.status());
    }

    @Test
    void endingEverySessionAnswersHeldPollsWith503() {
        Session session = joinOk("KeywordService", "n-1");
        Caught held = poll(session, "KeywordService", "n-1", Status.none());
        nodes.endAll("stopping");
        assertEquals(503, held.status());
        assertEquals(0, nodes.connected("keywordservice"));
        serving = false;
        Caught join = new Caught();
        nodes.join("10.0.0.1", TOKEN, join("KeywordService", "n-1").toJson(), join);
        assertEquals(503, join.status());
    }

    @Test
    void aNewerProtocolIsRefusedByName() {
        Map<String, Object> json = join("KeywordService", "n-1").toJson();
        json.put("protocol", 2L);
        Caught out = new Caught();
        nodes.join("10.0.0.1", TOKEN, json, out);
        assertEquals(409, out.status());
        String message = (String) out.reply.body().get("message");
        assertTrue(message.contains("protocol 2") && message.contains("speaks 1") && message.contains("Upgrade the hub"),
                message);
    }

    @Test
    void anUnavailableFleetGetsNoSnapshotUntilItIsBack() {
        fleets.put("keywordservice", new Nodes.FleetView("KeywordService", 0, List.of(), "its file is missing"));
        Session session = joinOk("KeywordService", "n-1");
        assertNull(session.joined().snapshot(), "#8: no snapshot, so the node keeps its settings");
        Caught held = poll(session, "KeywordService", "n-1", Status.none());
        assertNull(held.reply);
        setFleet("KeywordService", 7, level("s1", "com.acme", "DEBUG", null));
        nodes.fleetChanged("keywordservice");
        assertEquals(7, PollReply.read(held.reply.body()).snapshot().revision());
    }

    @Test
    void aNodeThatStopsReadingHoldsUpNobodyElse() throws Exception {
        java.util.concurrent.ExecutorService threads = java.util.concurrent.Executors.newCachedThreadPool();
        replies = threads;
        build();
        try {
            Session stuck = joinOk("KeywordService", "n-1");
            Session fine = joinOk("KeywordService", "n-2");
            java.util.concurrent.CountDownLatch unblock = new java.util.concurrent.CountDownLatch(1);
            Nodes.Responder neverReads = reply -> {
                try {
                    unblock.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            nodes.poll("10.0.0.1", TOKEN, stuck.secret(), new Poll("KeywordService", "n-1", stuck.id(), "p",
                    Status.none()).toJson(), neverReads);
            java.util.concurrent.CompletableFuture<Nodes.Reply> answered = new java.util.concurrent.CompletableFuture<>();
            nodes.poll("10.0.0.1", TOKEN, fine.secret(), new Poll("KeywordService", "n-2", fine.id(), "p",
                    Status.none()).toJson(), answered::complete);
            setFleet("KeywordService", 1, level("s1", "com.acme", "DEBUG", null));
            long start = System.nanoTime();
            nodes.fleetChanged("keywordservice");
            assertTrue(System.nanoTime() - start < 1_000_000_000L, "fleetChanged doesn't wait for a reply");
            assertEquals(1, PollReply.read(answered.get(5, java.util.concurrent.TimeUnit.SECONDS).body()).snapshot()
                    .revision());
            assertEquals(2, nodes.connected("keywordservice"), "and the lock is free");
            unblock.countDown();
        } finally {
            threads.shutdownNow();
        }
    }

    @Test
    void aGoodbyeEndsTheSession() {
        Session session = joinOk("KeywordService", "n-1");
        Caught out = new Caught();
        nodes.leave("10.0.0.1", TOKEN, session.secret(), new Leave("KeywordService", "n-1", session.id(), "l")
                .toJson(), out);
        assertEquals(200, out.status());
        assertEquals(0, nodes.connected("keywordservice"));
    }

    @Test
    void badTokensFilesAcceptNothingAtFirst() throws Exception {
        Files.writeString(tokensFile, "short\n");
        Tokens fresh = new Tokens(tokensFile);
        assertFalse(fresh.reload());
        assertNotNull(fresh.problem());
        Files.writeString(tokensFile, TOKEN + "\n" + NEXT_TOKEN + "\njoin-token-third-one-xyz\n");
        fresh.reload();
        assertTrue(fresh.problem().contains("at most 2") && fresh.problem().contains("every node is refused"),
                fresh.problem());
        assertEquals(0, fresh.count());
        assertNull(fresh.accept(TOKEN));
    }

    @Test
    void aTokensFileCaughtHalfRewrittenKeepsTheLastGoodTokens() throws Exception {
        Session session = joinOk("KeywordService", "n-1");
        for (String bad : new String[] {"", "short\n", null}) {
            if (bad == null) {
                Files.delete(tokensFile);
            } else {
                Files.writeString(tokensFile, bad);
            }
            assertFalse(tokens.reload(), "nothing accepted changed: " + bad);
            nodes.tick(false);
            assertTrue(tokens.problem().contains("still accepted"), tokens.problem());
            assertEquals(1, tokens.count());
        }
        assertEquals(1, nodes.connected("keywordservice"));
        assertNull(poll(session, "KeywordService", "n-1", Status.none()).reply, "the session goes on");
        Files.writeString(tokensFile, TOKEN + "\n");
        tokens.reload();
        assertNull(tokens.problem());
        Caught out = new Caught();
        nodes.join("10.0.0.1", "not-the-join-token-xyz", join("KeywordService", "n-2").toJson(), out);
        assertEquals(401, out.status());
        assertEquals(Refusal.BAD_TOKEN, out.code());
        assertEquals(0, Json.write(out.reply.body()).indexOf("{"), "a JSON refusal");
    }

    // ---- slice 3: how each node stands with a change

    private static Status reported(long revision, SettingResult... results) {
        return new Status(1, revision, List.of(results), List.of());
    }

    @Test
    void eachNodeIsAppliedPartlyOrOutOfDate() {
        settings = new HubConfig.NodeSettings(tokensFile, Duration.ofSeconds(25), Duration.ofSeconds(90), 3, 3, 3);
        build();
        setFleet("KeywordService", 4, level("s1", "com.acme", "DEBUG", null));
        Session a = joinOk("KeywordService", "n-a");
        Session b = joinOk("KeywordService", "n-b");
        Session c = joinOk("KeywordService", "n-c");
        poll(a, "KeywordService", "n-a", reported(4, new SettingResult("s1", Result.APPLIED, null,
                null)));
        poll(b, "KeywordService", "n-b", reported(4, new SettingResult("s1", Result.UNSUPPORTED,
                "rules-unsupported", "Rules aren't available on Logback yet.")));
        poll(c, "KeywordService", "n-c", reported(3));
        java.util.function.Function<String, String> label = id -> "level on com.acme";
        List<HubNodeResultData> rows = nodes.results("keywordservice", 4, label);
        assertEquals(List.of("n-a-instance", "n-b-instance", "n-c-instance"),
                rows.stream().map(HubNodeResultData::getNode).toList(), "by name");
        assertEquals(HubNodeResultData.APPLIED, rows.get(0).getState());
        assertEquals("", rows.get(0).getDetail());
        assertEquals(HubNodeResultData.PARTLY, rows.get(1).getState());
        assertEquals("level on com.acme: unsupported (rules-unsupported), Rules aren't available on Logback yet.",
                rows.get(1).getDetail());
        assertEquals(HubNodeResultData.OUT_OF_DATE, rows.get(2).getState());
        assertEquals("on revision 3", rows.get(2).getDetail());
        assertTrue(rows.stream().allMatch(HubNodeResultData::isConnected));
    }

    @Test
    void anAppliedSettingWithANoteStaysAppliedAndShowsIt() {
        build();
        setFleet("KeywordService", 4, level("s1", "com.acme", "DEBUG", null));
        Session a = joinOk("KeywordService", "n-a");
        poll(a, "KeywordService", "n-a", reported(4, new SettingResult("s1", Result.APPLIED,
                "handlers-not-following", "the default handlers didn't follow: the node's policy doesn't grant "
                        + "handler.lower.")));
        HubNodeResultData row = nodes.results("keywordservice", 4, id -> "level on com.acme").get(0);
        assertEquals(HubNodeResultData.APPLIED, row.getState(), "#478: still applied");
        assertEquals("level on com.acme: the default handlers didn't follow: the node's policy doesn't grant "
                + "handler.lower.", row.getDetail());
    }

    /** doc/specs/hub-more-commands.md M3: a lasting failure counts only against the change that made it. */
    @Test
    void aLastingFailureCountsOnlyAgainstTheChangeThatMadeIt() {
        build();
        setFleet("KeywordService", 5, level("s1", "com.acme", "DEBUG", null), level("s2", "org.x", "WARN", null));
        Session a = joinOk("KeywordService", "n-a");
        poll(a, "KeywordService", "n-a", reported(5, new SettingResult("s1", Result.FAILED,
                SettingResult.NO_SUCH_HANDLER, "this node has no handler FILE; it has CONSOLE."),
                new SettingResult("s2", Result.APPLIED, null, null)));
        java.util.function.Function<String, String> label = id -> id.equals("s1") ? "handler FILE" : "level on org.x";

        HubNodeResultData made = nodes.results("keywordservice", 5, label, java.util.Set.of("s1")).get(0);
        assertEquals(HubNodeResultData.PARTLY, made.getState());

        HubNodeResultData later = nodes.results("keywordservice", 5, label, java.util.Set.of("s2")).get(0);
        assertEquals(HubNodeResultData.APPLIED, later.getState());
        assertTrue(later.getDetail().startsWith("handler FILE: "), later.getDetail());

        HubNodeResultData unknown = nodes.results("keywordservice", 5, label, null).get(0);
        assertEquals(HubNodeResultData.PARTLY, unknown.getState(), "not known which change made it: as before");
    }

    @Test
    void howManyLoggersAForceSetIsShownWithItsOwnChangeOnly() {
        build();
        setFleet("KeywordService", 5, level("s1", "com.acme", "DEBUG", null), level("s2", "org.x", "WARN", null));
        Session a = joinOk("KeywordService", "n-a");
        poll(a, "KeywordService", "n-a", reported(5, new SettingResult("s1", Result.APPLIED, SettingResult.FORCED,
                "also set 2 loggers under it."), new SettingResult("s2", Result.APPLIED, null, null)));
        java.util.function.Function<String, String> label = id -> "level on " + id;

        assertEquals("level on s1: also set 2 loggers under it.",
                nodes.results("keywordservice", 5, label, java.util.Set.of("s1")).get(0).getDetail());
        assertEquals("", nodes.results("keywordservice", 5, label, java.util.Set.of("s2")).get(0).getDetail());
    }

    @Test
    void aNodeThatLeftIsNamedForAnHour() {
        setFleet("KeywordService", 4);
        Session a = joinOk("KeywordService", "n-a");
        poll(a, "KeywordService", "n-a", reported(4));
        Caught out = new Caught();
        nodes.leave("10.0.0.1", TOKEN, a.secret(), new Leave("KeywordService", "n-a", a.id(), "l").toJson(), out);
        nanos.addAndGet(Duration.ofMinutes(4).toNanos());
        List<HubNodeResultData> rows = nodes.results("keywordservice", 5, id -> id);
        assertEquals(1, rows.size());
        assertFalse(rows.get(0).isConnected());
        assertEquals(HubNodeResultData.OUT_OF_DATE, rows.get(0).getState());
        assertEquals("disconnected 4m ago", rows.get(0).getDetail());
        assertEquals(HubNodeResultData.APPLIED, nodes.results("keywordservice", 4, id -> id).get(0).getState(),
                "it had applied revision 4 before it left");

        Session again = joinOk("KeywordService", "n-a");
        assertTrue(nodes.results("keywordservice", 5, id -> id).get(0).isConnected(), "back: one row, connected");
        assertEquals(1, nodes.results("keywordservice", 5, id -> id).size());

        nodes.leave("10.0.0.1", TOKEN, again.secret(), new Leave("KeywordService", "n-a", again.id(), "l").toJson(),
                out);
        nanos.addAndGet(Duration.ofMinutes(61).toNanos());
        assertEquals(List.of(), nodes.results("keywordservice", 5, id -> id), "forgotten after an hour");
    }

    @Test
    void aSnapshotNamesTheChangeThatMadeIt() {
        fleets.put("keywordservice", new Nodes.FleetView("KeywordService", 7, List.of(), null, "req-7", "alice"));
        Session session = joinOk("KeywordService", "n-1");
        assertEquals("req-7", session.joined().snapshot().request());
        assertEquals("alice", session.joined().snapshot().operator());
    }

    // ---- reads (slice 4)

    private Session joinReads(String fleet, String node) {
        Caught out = new Caught();
        Join join = new Join(fleet, node, "r-" + node, node + "-instance", "1.1.0", "21", "agent", "none",
                List.of("jul"), List.of("levels", Protocol.CAPABILITY_READS));
        nodes.join("10.0.0.1", TOKEN, join.toJson(), out);
        assertEquals(200, out.status(), () -> String.valueOf(out.reply.body()));
        Joined joined = Joined.read(out.reply.body());
        return new Session(joined.session(), out.reply.secret(), joined);
    }

    private Caught answer(Session session, String node, String to, Object result) {
        Caught out = new Caught();
        nodes.answer("10.0.0.1", TOKEN, session.secret(), Messages.Answer.of("KeywordService", node, session.id(),
                "a-1", to, result).toJson(), out);
        return out;
    }

    @Test
    void aReadGoesOutOnTheHeldPollAndItsAnswerCompletesIt() throws Exception {
        Session session = joinReads("KeywordService", "n-1");
        Caught held = poll(session, "KeywordService", "n-1", Status.none());
        assertNull(held.reply);
        Nodes.Asked asked = nodes.ask("keywordservice", "n-1", "diagnose", List.of(), 10_000);
        assertEquals(200, held.status(), "sent at once");
        PollReply reply = PollReply.read(held.reply.body());
        assertNull(reply.snapshot());
        assertEquals(1, reply.reads().size());
        assertEquals("diagnose", reply.reads().get(0).operation());
        assertEquals(asked.id(), reply.reads().get(0).request());
        assertFalse(asked.answer().isDone());
        Caught thanks = answer(session, "n-1", asked.id(), List.of("finding"));
        assertEquals(200, thanks.status());
        assertEquals(List.of("finding"), asked.answer().get(1, java.util.concurrent.TimeUnit.SECONDS).result());
    }

    @Test
    void aReadWaitsForTheNodesNextPoll() throws Exception {
        Session session = joinReads("KeywordService", "n-1");
        Nodes.Asked asked = nodes.ask("keywordservice", "n-1", "topLoggers", List.of(5L), 10_000);
        Caught next = poll(session, "KeywordService", "n-1", Status.none());
        assertEquals(200, next.status(), "a poll with a read queued is answered at once");
        Messages.Read read = PollReply.read(next.reply.body()).reads().get(0);
        assertEquals(List.of(5L), read.args());
        assertEquals(10_000, read.timeLeftMillis());
        Caught after = poll(session, "KeywordService", "n-1", Status.none());
        assertNull(after.reply, "sent once");
        answer(session, "n-1", asked.id(), Map.of());
        assertTrue(asked.answer().isDone());
    }

    @Test
    void readsNeedAConnectedNodeThatAnswersThem() {
        joinOk("KeywordService", "n-old");
        Nodes.Refused old = assertThrows(Nodes.Refused.class,
                () -> nodes.ask("keywordservice", "n-old", "diagnose", List.of(), 10_000));
        assertTrue(old.getMessage().contains("doesn't answer reads"), old.getMessage());
        Nodes.Refused gone = assertThrows(Nodes.Refused.class,
                () -> nodes.ask("keywordservice", "n-nobody", "diagnose", List.of(), 10_000));
        assertTrue(gone.getMessage().contains("isn't connected"), gone.getMessage());
        joinReads("Orders", "n-2");
        assertThrows(Nodes.Refused.class, () -> nodes.ask("keywordservice", "n-2", "diagnose", List.of(), 10_000),
                "a node of another fleet");
        assertEquals(List.of("n-old-instance"), nodes.nodes("keywordservice").stream()
                .map(org.logaperture.hub.control.HubNodeData::getNode).toList());
        assertFalse(nodes.nodes("keywordservice").get(0).isReads());
        assertTrue(nodes.nodes("orders").get(0).isReads());
    }

    @Test
    void aNodeThatLeavesFailsItsReads() throws Exception {
        Session session = joinReads("KeywordService", "n-1");
        Nodes.Asked asked = nodes.ask("keywordservice", "n-1", "diagnose", List.of(), 10_000);
        nodes.leave("10.0.0.1", TOKEN, session.secret(), new Leave("KeywordService", "n-1", session.id(), "l")
                .toJson(), new Caught());
        java.util.concurrent.ExecutionException failed = assertThrows(java.util.concurrent.ExecutionException.class,
                () -> asked.answer().get(1, java.util.concurrent.TimeUnit.SECONDS));
        assertTrue(failed.getCause().getMessage().contains("disconnected before it answered"),
                failed.getCause().getMessage());
    }

    @Test
    void aReadThatGaveUpIsNeitherSentNorCompleted() throws Exception {
        Session session = joinReads("KeywordService", "n-1");
        Nodes.Asked asked = nodes.ask("keywordservice", "n-1", "diagnose", List.of(), 10_000);
        nodes.forget("n-1", asked.id());
        Caught next = poll(session, "KeywordService", "n-1", Status.none());
        assertNull(next.reply, "nothing queued, so the poll is held");
        assertEquals(200, answer(session, "n-1", asked.id(), "late").status(), "a late answer is thanked");
        assertFalse(asked.answer().isDone());
        Caught stranger = new Caught();
        nodes.answer("10.0.0.1", TOKEN, "wrong", Messages.Answer.of("KeywordService", "n-1", session.id(), "a-2",
                asked.id(), "x").toJson(), stranger);
        assertEquals(403, stranger.status());
    }

    @Test
    void aQueuedReadGoesOutWithTheTimeLeftOrNotAtAll() throws Exception {
        Session session = joinReads("KeywordService", "n-1");
        Nodes.Asked late = nodes.ask("keywordservice", "n-1", "diagnose", List.of(), 2_000);
        Nodes.Asked soon = nodes.ask("keywordservice", "n-1", "diagnose", List.of(), 10_000);
        nanos.addAndGet(Duration.ofSeconds(3).toNanos());
        Caught next = poll(session, "KeywordService", "n-1", Status.none());
        List<Messages.Read> reads = PollReply.read(next.reply.body()).reads();
        assertEquals(List.of(soon.id()), reads.stream().map(Messages.Read::request).toList(),
                "the hub stopped waiting for the other");
        assertEquals(7_000, reads.get(0).timeLeftMillis());
        assertEquals(200, answer(session, "n-1", late.id(), "late").status());
        assertFalse(late.answer().isDone());
    }
}
