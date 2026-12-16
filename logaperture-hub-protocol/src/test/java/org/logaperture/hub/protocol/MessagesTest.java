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
import org.logaperture.hub.protocol.Messages.Effective;
import org.logaperture.hub.protocol.Messages.Join;
import org.logaperture.hub.protocol.Messages.Joined;
import org.logaperture.hub.protocol.Messages.Leave;
import org.logaperture.hub.protocol.Messages.Poll;
import org.logaperture.hub.protocol.Messages.PollReply;
import org.logaperture.hub.protocol.Messages.Refusal;
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Snapshot;
import org.logaperture.hub.protocol.Messages.Status;
import org.logaperture.hub.protocol.Setting.Kind;
import org.logaperture.hub.protocol.Setting.Match;
import org.logaperture.hub.protocol.Setting.Tier;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The node messages and settings (doc/specs/hub.md "The connection", #4, #6, C3, C16). */
class MessagesTest {

    static Setting level(String id, String logger, String level, Long timeLeft) {
        return new Setting(id, Kind.LEVEL, logger, level, null, null, 0, false,
                timeLeft == null ? Tier.STICKY : Tier.FOR, timeLeft, "incident 42", "alice", 1_700_000_000_000L);
    }

    static Setting drop(String id) {
        return new Setting(id, Kind.DROP, "com.acme.Noisy", null,
                new Match("connection reset", true, "java.io.IOException", null, true, "ERROR"), 60_000L, 0, false,
                Tier.STICKY, null, null, "bob", 1_700_000_000_000L);
    }

    static Setting trim(String id) {
        return new Setting(id, Kind.TRIM, "com.acme.Deep", null, new Match(null, false, null, null, false, null),
                null, 5, true, Tier.FOR, 30_000L, null, "bob", 1_700_000_000_000L);
    }

    private static <T> T viaText(Map<String, Object> json, java.util.function.Function<Map<String, Object>, T> read) {
        return read.apply(Json.parseObject(Json.write(json)));
    }

    @Test
    void everyMessageRoundTrips() {
        Snapshot snapshot = new Snapshot(3, 17, List.of(level("s1", "com.acme", "DEBUG", 1_000L), drop("s2"),
                trim("s3")));
        Join join = new Join("KeywordService", "n-1", "r-1", "orders-0", "1.1.0", "21.0.5", "agent", "none",
                List.of("logback"), List.of(Protocol.CAPABILITY_LEVELS));
        assertEquals(join, viaText(join.toJson(), Join::read));
        Joined joined = new Joined("KeywordService", "n-1", "sess-1", "r-1", "prod-hub", "1.1.0",
                List.of(Protocol.CAPABILITY_LEVELS), 25_000, snapshot);
        assertEquals(joined, viaText(joined.toJson(), Joined::read));
        Joined unavailable = new Joined("KeywordService", "n-1", "sess-1", "r-1", "prod-hub", "1.1.0", List.of(),
                25_000, null);
        assertEquals(unavailable, viaText(unavailable.toJson(), Joined::read));
        Poll poll = new Poll("KeywordService", "n-1", "sess-1", "r-2", new Status(3, 17,
                List.of(new SettingResult("s1", Result.APPLIED, null, null),
                        new SettingResult("s2", Result.UNSUPPORTED, "rules-unsupported", "Logback has no rules yet")),
                List.of(new Effective("com.acme", "DEBUG"))));
        assertEquals(poll, viaText(poll.toJson(), Poll::read));
        PollReply idle = new PollReply("KeywordService", "n-1", "sess-1", "r-2", null);
        assertEquals(idle, viaText(idle.toJson(), PollReply::read));
        PollReply news = new PollReply("KeywordService", "n-1", "sess-1", "r-2", snapshot);
        assertEquals(news, viaText(news.toJson(), PollReply::read));
        Leave leave = new Leave("KeywordService", "n-1", "sess-1", "r-3");
        assertEquals(leave, viaText(leave.toJson(), Leave::read));
        Refusal refusal = new Refusal(Refusal.BAD_TOKEN, "The join token isn't one this hub accepts.", "r-1");
        assertEquals(refusal, viaText(refusal.toJson(), Refusal::read));
    }

    @Test
    void unknownMembersAreIgnored() {
        Map<String, Object> json = new Leave("KeywordService", "n-1", "sess-1", "r-3").toJson();
        json.put("addedInALaterMinor", List.of(1L, 2L));
        assertEquals("sess-1", Leave.read(json).session());
    }

    @Test
    void anotherProtocolOrTypeIsRefused() {
        Map<String, Object> json = new Leave("KeywordService", "n-1", "sess-1", "r-3").toJson();
        json.put("protocol", 2L);
        assertEquals(2, Messages.protocolOf(json));
        assertTrue(assertThrows(JsonException.class, () -> Leave.read(json)).getMessage().contains("protocol 2"));
        json.put("protocol", 1L);
        assertThrows(JsonException.class, () -> Poll.read(json));
    }

    @Test
    void storedSettingsKeepWhenTheyEnd() {
        Setting setting = level("s1", "com.acme", "DEBUG", 60_000L);
        Map<String, Object> stored = setting.toStored(1_000_000L);
        assertEquals(1_060_000L, stored.get("expiresAtMillis"));
        assertFalse(stored.containsKey("timeLeftMillis"));
        assertEquals(15_000L, Setting.fromStored(stored, 1_045_000L).timeLeftMillis());
        assertNull(Setting.fromStored(stored, 1_060_000L), "an ended setting no longer applies");
        Setting sticky = drop("s2");
        assertEquals(sticky, Setting.fromStored(sticky.toStored(5), 99_999_999L));
    }

    @Test
    void settingsAreComparedWholeNotById() {
        assertTrue(level("a", "com.acme", "DEBUG", 1_000L).sameAs(level("b", "com.acme", "DEBUG", 9_000L)));
        assertFalse(level("a", "com.acme", "DEBUG", 1_000L).sameAs(level("a", "com.acme", "INFO", 1_000L)));
        assertFalse(level("a", "com.acme", "DEBUG", 1_000L).sameAs(level("a", "com.acme", "DEBUG", null)));
        assertTrue(drop("x").sameAs(drop("y")));
        assertFalse(drop("x").sameAs(trim("x")));
    }

    @Test
    void badSettingsAreRefused() {
        Map<String, Object> good = level("s1", "com.acme", "DEBUG", 1_000L).toJson();
        List<Map<String, Object>> bad = new ArrayList<>();
        for (Object[] change : new Object[][] {{"level", "LOUD"}, {"level", null}, {"kind", "mute"},
                {"tier", "session"}, {"timeLeftMillis", 0L}, {"timeLeftMillis", null}, {"logger", ""},
                {"id", "../x"}, {"operator", null}, {"match", Map.of()}, {"frames", 3L},
                // C17: no line break that could forge an audit line
                {"operator", "alice\n2026-12-05T10:00:00Z action=MUTATION principal=root"},
                {"reason", "incident\u2028forged"}, {"logger", "com.acme\r"}}) {
            Map<String, Object> copy = new java.util.LinkedHashMap<>(good);
            copy.put((String) change[0], change[1]);
            bad.add(copy);
        }
        for (Map<String, Object> json : bad) {
            assertThrows(JsonException.class, () -> Setting.read(json), json.toString());
        }
        Map<String, Object> sticky = level("s1", "com.acme", "DEBUG", null).toJson();
        sticky.put("timeLeftMillis", 5L);
        assertThrows(JsonException.class, () -> Setting.read(sticky));
        Map<String, Object> emptyDrop = drop("s2").toJson();
        emptyDrop.put("match", Map.of("below", "WARN"));
        assertThrows(JsonException.class, () -> Setting.read(emptyDrop), "a drop must match something");
    }

    /** doc/specs/hub-more-commands.md: a handler setting names a handler and no logger. */
    @Test
    void aHandlerSettingSurvivesTheWireAndIsChecked() {
        Setting handler = Setting.handler("h-1", "CONSOLE", "AUTO", Setting.Tier.FOR, 60_000L, "noisy", "alice", 5L,
                "req-1");
        assertEquals(handler, Setting.read(handler.toJson()));
        assertFalse(handler.toJson().containsKey("logger"));
        assertFalse(handler.sameAs(Setting.handler("h-2", "FILE", "AUTO", Setting.Tier.FOR, 60_000L, "noisy", "alice",
                5L, "req-1")));
        Setting kept = level("s1", "com.acme", "DEBUG", null).withKeepHandlers(true);
        assertEquals(kept, Setting.read(kept.toJson()));
        assertFalse(kept.sameAs(level("s1", "com.acme", "DEBUG", null)), "--keep-handlers changes what it does");

        for (Object[] change : new Object[][] {{"handler", null}, {"level", "LOUD"}, {"logger", "com.acme"}}) {
            Map<String, Object> copy = new java.util.LinkedHashMap<>(handler.toJson());
            copy.put((String) change[0], change[1]);
            assertThrows(JsonException.class, () -> Setting.read(copy), copy.toString());
        }
        Map<String, Object> keptHandler = new java.util.LinkedHashMap<>(handler.toJson());
        keptHandler.put("keepHandlers", true);
        assertThrows(JsonException.class, () -> Setting.read(keptHandler), "only a level keeps handlers");
    }

    /** doc/specs/hub-more-commands.md M11. */
    @Test
    void stormDetectionSurvivesTheWireAndIsChecked() {
        Setting on = Setting.storms("s-1", true, Setting.Tier.FOR, 60_000L, "incident", "alice", 5L, null);
        assertEquals(on, Setting.read(on.toJson()));
        assertEquals(true, on.toJson().get("enabled"));
        Setting off = Setting.storms("s-1", false, Setting.Tier.STICKY, null, null, "alice", 5L, null);
        assertEquals(false, off.toJson().get("enabled"));
        assertEquals(off, Setting.read(off.toJson()));
        assertFalse(on.sameAs(Setting.storms("s-1", false, Setting.Tier.FOR, 60_000L, "incident", "alice", 5L, null)));
        Map<String, Object> withLogger = new java.util.LinkedHashMap<>(off.toJson());
        withLogger.put("logger", "com.acme");
        assertThrows(JsonException.class, () -> Setting.read(withLogger));
        Map<String, Object> enabledLevel = new java.util.LinkedHashMap<>(level("l", "com.acme", "DEBUG", null).toJson());
        enabledLevel.put("enabled", true);
        assertThrows(JsonException.class, () -> Setting.read(enabledLevel));
    }

    /** doc/specs/hub-more-commands.md M6 and M10. */
    @Test
    void forceAndTheDefaultHandlersSurviveTheWireAndAreChecked() {
        Setting forced = level("s1", "com.acme", "DEBUG", null).withForce(true);
        Map<String, Object> json = forced.toJson();
        assertEquals(List.of("force"), json.get("needs"), "an older node mustn't apply it as a plain level");
        assertNull(Setting.unknownTo(json), "this version knows it");
        assertEquals(forced, Setting.read(json));
        assertFalse(forced.sameAs(level("s1", "com.acme", "DEBUG", null)));

        Setting members = Setting.defaultHandlers("d-1", List.of("FILE", "CONSOLE"), "alice", 5L, null);
        assertEquals(members, Setting.read(members.toJson()));
        assertEquals("default_handlers", members.toJson().get("kind"));
        assertEquals(Setting.Tier.STICKY, members.tier());
        for (Object[] change : new Object[][] {{"handlers", List.of()}, {"tier", "for"}, {"logger", "com.acme"},
                {"level", "INFO"}}) {
            Map<String, Object> copy = new java.util.LinkedHashMap<>(members.toJson());
            copy.put((String) change[0], change[1]);
            if (change[0].equals("tier")) {
                copy.put("timeLeftMillis", 1_000L);
            }
            assertThrows(JsonException.class, () -> Setting.read(copy), copy.toString());
        }
    }

    /** M13: a node reports what it doesn't know rather than refusing the whole snapshot. */
    @Test
    void aSnapshotKeepsWhatThisVersionDoesntKnowApart() {
        Map<String, Object> json = new Snapshot(3, 30, List.of(level("s1", "com.acme", "DEBUG", null))).toJson();
        @SuppressWarnings("unchecked")
        List<Object> settings = new ArrayList<>((List<Object>) json.get("settings"));
        settings.add(Map.of("id", "s-9", "kind", "spread", "tier", "sticky"));
        Map<String, Object> needs = new java.util.LinkedHashMap<>(level("s2", "org.x", "WARN", null).toJson());
        needs.put("needs", List.of("spread"));
        settings.add(needs);
        json.put("settings", settings);

        Snapshot read = Snapshot.read(json);

        assertEquals(List.of("s1"), read.settings().stream().map(Setting::id).toList());
        assertEquals(List.of(new Snapshot.Unknown("s-9", "'spread' settings"),
                new Snapshot.Unknown("s2", "'spread' in a setting")), read.unknown());
        assertNull(Setting.unknownTo(level("s1", "com.acme", "DEBUG", null).toJson()));
    }

    @Test
    void badEnvelopesAreRefused() {
        Map<String, Object> json = new Join("KeywordService", "n-1", "r-1", "orders-0", "1.1.0", "21", "agent",
                "none", List.of(), List.of()).toJson();
        json.put("fleet", "../etc");
        assertThrows(JsonException.class, () -> Join.read(json));
        json.put("fleet", "KeywordService");
        json.put("node", "n 1");
        assertThrows(JsonException.class, () -> Join.read(json));
        json.put("node", "n-1");
        json.put("backends", List.of(1L));
        assertThrows(JsonException.class, () -> Join.read(json));
    }

    @Test
    void aSnapshotHasLimits() {
        List<Setting> many = new ArrayList<>();
        for (int i = 0; i <= Protocol.MAX_SETTINGS; i++) {
            many.add(level("s" + i, "l" + i, "INFO", null));
        }
        assertThrows(JsonException.class, () -> new Snapshot(1, 1, many));
        assertThrows(JsonException.class, () -> new Snapshot(0, 1, List.of()));
    }

    @Test
    void readsGoOutInPollRepliesAndAnswersComeBack() {
        Messages.Read read = new Messages.Read("rd-1", "topLoggers", List.of(5L), 10_000);
        PollReply reply = new PollReply("Orders", "n-1", "s-1", "p-1", null, List.of(read));
        PollReply back = PollReply.read(Json.parseObject(Json.write(reply.toJson())));
        assertEquals(reply, back);
        assertFalse(Json.write(new PollReply("Orders", "n-1", "s-1", "p-1", null).toJson()).contains("reads"),
                "no reads, no member: an older node reads it as before");

        Messages.Answer answer = Messages.Answer.of("Orders", "n-1", "s-1", "a-1", "rd-1",
                Map.of("trackedCount", 3L));
        assertEquals(answer, Messages.Answer.read(Json.parseObject(Json.write(answer.toJson()))));
        Messages.Answer refused = Messages.Answer.refused("Orders", "n-1", "s-1", "a-2", "rd-1",
                Messages.Answer.REFUSED, "no");
        Messages.Answer refusedBack = Messages.Answer.read(Json.parseObject(Json.write(refused.toJson())));
        assertEquals(Messages.Answer.REFUSED, refusedBack.code());
        assertNull(refusedBack.result());
        assertEquals(Protocol.MAX_TEXT_CHARS, Messages.Answer.refused("Orders", "n-1", "s-1", "a-3", "rd-1",
                Messages.Answer.FAILED, "x".repeat(5000)).message().length(), "a long message is cut");
    }

    @Test
    void anUnknownOperationIsLeftForTheNodeToRefuse() {
        Messages.Read read = Messages.Read.read(Json.parseObject(
                "{\"request\":\"rd-1\",\"operation\":\"somethingNew\",\"timeLeftMillis\":1000}"));
        assertEquals("somethingNew", read.operation(), "reading the poll reply doesn't fail on it");
        assertEquals(List.of(), read.args());
        assertThrows(JsonException.class, () -> new Messages.Read("rd-1", "diagnose", List.of(Map.of()), 1000),
                "arguments are plain values");
        assertThrows(JsonException.class, () -> new Messages.Read("rd-1", "diagnose", List.of(), 0));
        assertThrows(JsonException.class, () -> new Messages.Read("rd-1", "diagnose", List.of(),
                Protocol.MAX_READ_MILLIS + 1));
    }

    @Test
    void aReadThisNodeCantTakeNeverFailsThePoll() {
        Map<String, Object> reply = new PollReply("Orders", "n-1", "s-1", "p-1",
                new Snapshot(2, 7, List.of())).toJson();
        List<Object> reads = new ArrayList<>();
        reads.add(Json.parseObject("{\"request\":\"rd-1\",\"operation\":\"diagnose\",\"timeLeftMillis\":1000}"));
        reads.add(Json.parseObject("{\"request\":\"rd-2\",\"operation\":\"diagnose\","
                + "\"timeLeftMillis\":99999999}")); // a newer hub's longer limit
        reads.add(Json.parseObject("{\"request\":\"rd-3\",\"operation\":\"x\",\"args\":[{\"a\":1}],"
                + "\"timeLeftMillis\":1000}")); // an argument type this node doesn't know
        reads.add(Json.parseObject("{\"request\":\"bad id!\",\"operation\":\"x\"}"));
        reads.add("not a read");
        reply.put("reads", reads);
        PollReply read = PollReply.read(Json.parseObject(Json.write(reply)));
        assertEquals(7, read.snapshot().revision(), "the snapshot is still taken");
        assertEquals(List.of("rd-1"), read.reads().stream().map(Messages.Read::request).toList());
        assertEquals(List.of("rd-2", "rd-3"), read.unreadable().stream().map(Messages.Unreadable::request).toList(),
                "refused in an answer; one with no usable id can't be answered");
    }

    @Test
    void aCutMessageIsStillOneTheHubReads() {
        String emoji = "\uD83D\uDE00";
        String cut = Protocol.cut("a".repeat(1022) + emoji + "tail", 1024);
        assertEquals(1023, cut.length(), "one short, rather than half a pair");
        assertTrue(cut.endsWith("a\u2026"), "the pair isn't split");
        assertEquals("a b \uFFFD", Protocol.cut("a\nb\t\uDC00", 100));
        Messages.Answer answer = Messages.Answer.refused("Orders", "n-1", "s-1", "a-1", "rd-1",
                Messages.Answer.FAILED, "x".repeat(1022) + emoji);
        Json.parse(Json.write(answer.toJson()), Protocol.LIMITS);
    }
}
