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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * The messages between a node and its hub (doc/specs/hub.md "The connection", C3, Q8). Each is one JSON object with
 * {@code protocol}, {@code type}, the fleet, the node id, the session id once there is one, and a request id; a reply
 * echoes the request id. A reader ignores members it doesn't know (C16), and refuses a message that is missing one it
 * needs or holds one it can't use, with a {@link JsonException}.
 *
 * <ul>
 *   <li>{@link Join} (node to hub, {@link Protocol#JOIN_PATH}): answered by {@link Joined} or a {@link Refusal}.
 *   <li>{@link Poll} ({@link Protocol#POLL_PATH}): the node's heartbeat and status; answered, once the hub has
 *       something or the hold ends, by {@link PollReply}.
 *   <li>{@link Leave} ({@link Protocol#LEAVE_PATH}): the goodbye on a clean stop.
 * </ul>
 */
public final class Messages {

    private Messages() {
    }

    /** What a node sends to join its fleet. */
    public record Join(String fleet, String node, String request, String instance, String agentVersion,
            String javaVersion, String delivery, String container, List<String> backends,
            List<String> capabilities) {

        public static final String TYPE = "join";

        public Join {
            requireName(fleet);
            requireId(node, "node");
            requireId(request, "request");
            Protocol.text(instance, "the instance name", 256);
            Protocol.text(agentVersion, "the agent version", 64);
            Protocol.text(javaVersion, "the Java version", 64);
            Protocol.text(delivery, "the delivery", 32);
            Protocol.text(container, "the container", 32);
            backends = texts(backends, "a backend", 32);
            capabilities = texts(capabilities, "a capability", 32);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = envelope(TYPE, fleet, node, null, request);
            json.put("instance", instance);
            json.put("agentVersion", agentVersion);
            json.put("javaVersion", javaVersion);
            json.put("delivery", delivery);
            json.put("container", container);
            json.put("backends", new ArrayList<Object>(backends));
            json.put("capabilities", new ArrayList<Object>(capabilities));
            return json;
        }

        public static Join read(Map<String, Object> json) {
            expect(json, TYPE);
            return new Join(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "request"),
                    Json.string(json, "instance"), Json.string(json, "agentVersion"), Json.string(json, "javaVersion"),
                    Json.string(json, "delivery"), Json.string(json, "container"), strings(json, "backends"),
                    strings(json, "capabilities"));
        }
    }

    /**
     * The hub's answer to a join: the session, and the fleet's snapshot, or {@code null} while the fleet is
     * unavailable (#8). The session secret comes in {@link Protocol#SECRET_HEADER}, not here.
     */
    public record Joined(String fleet, String node, String session, String request, String hubName, String hubVersion,
            List<String> capabilities, long pollHoldMillis, Snapshot snapshot) {

        public static final String TYPE = "joined";

        public Joined {
            requireName(fleet);
            requireId(node, "node");
            requireId(session, "session");
            requireId(request, "request");
            requireName(hubName);
            Protocol.text(hubVersion, "the hub version", 64);
            capabilities = texts(capabilities, "a capability", 32);
            if (pollHoldMillis <= 0) {
                throw new JsonException("pollHoldMillis must be more than zero");
            }
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = envelope(TYPE, fleet, node, session, request);
            json.put("hubName", hubName);
            json.put("hubVersion", hubVersion);
            json.put("capabilities", new ArrayList<Object>(capabilities));
            json.put("pollHoldMillis", pollHoldMillis);
            json.put("snapshot", snapshot == null ? null : snapshot.toJson());
            return json;
        }

        public static Joined read(Map<String, Object> json) {
            expect(json, TYPE);
            Map<String, Object> snapshot = Json.objectOrNull(json, "snapshot");
            return new Joined(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "session"),
                    Json.string(json, "request"), Json.string(json, "hubName"), Json.string(json, "hubVersion"),
                    strings(json, "capabilities"), Json.number(json, "pollHoldMillis"),
                    snapshot == null ? null : Snapshot.read(snapshot));
        }
    }

    /**
     * The fleet's complete settings (#4). {@code sequence} counts snapshots within the session, from 1; the node
     * takes its session's first whatever its {@code revision}, then only higher sequence numbers.
     *
     * <p>{@code request} and {@code operator} name the change that made the revision, when there was one (C17): a
     * node audits the settings it removes under them.
     */
    public record Snapshot(long sequence, long revision, List<Setting> settings, String request, String operator) {

        /** A snapshot of a revision no {@code logctl} change made (the empty fleet a join created). */
        public Snapshot(long sequence, long revision, List<Setting> settings) {
            this(sequence, revision, settings, null, null);
        }

        public Snapshot {
            if (sequence < 1) {
                throw new JsonException("a snapshot's sequence starts at 1");
            }
            if (revision < 0) {
                throw new JsonException("a snapshot's revision must not be negative");
            }
            settings = List.copyOf(settings);
            if (settings.size() > Protocol.MAX_SETTINGS) {
                throw new JsonException("a snapshot holds more than " + Protocol.MAX_SETTINGS + " settings");
            }
            if (request != null) {
                requireId(request, "request");
            }
            Protocol.optionalText(operator, "the operator", Protocol.MAX_TEXT_CHARS);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("sequence", sequence);
            json.put("revision", revision);
            List<Object> list = new ArrayList<>();
            for (Setting setting : settings) {
                list.add(setting.toJson());
            }
            json.put("settings", list);
            Setting.putIfPresent(json, "request", request);
            Setting.putIfPresent(json, "operator", operator);
            return json;
        }

        public static Snapshot read(Map<String, Object> json) {
            List<Setting> settings = new ArrayList<>();
            for (Object item : Json.list(json, "settings")) {
                settings.add(Setting.read(Json.asObject(item, "a setting")));
            }
            return new Snapshot(Json.number(json, "sequence"), Json.number(json, "revision"), settings,
                    Json.stringOr(json, "request", null), Json.stringOr(json, "operator", null));
        }
    }

    /** How one setting fared on the node (#9). */
    public enum Result {
        APPLIED, FAILED, WAITING, UNSUPPORTED
    }

    /**
     * One setting's result, with a coded reason when it isn't {@link Result#APPLIED}.
     *
     * @param code    a short code ({@code rules-unsupported}, {@code no-context}, …), or {@code null} when applied
     * @param message for people, or {@code null}
     */
    public record SettingResult(String id, Result result, String code, String message) {

        public SettingResult {
            requireId(id, "setting");
            Objects.requireNonNull(result, "result");
            Protocol.optionalText(code, "a result code", 64);
            if (message != null && message.length() > Protocol.MAX_TEXT_CHARS) {
                message = message.substring(0, Protocol.MAX_TEXT_CHARS);
            }
        }

        Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("id", id);
            json.put("result", result.name().toLowerCase(java.util.Locale.ROOT));
            Setting.putIfPresent(json, "code", code);
            Setting.putIfPresent(json, "message", message);
            return json;
        }

        static SettingResult read(Map<String, Object> json) {
            return new SettingResult(Json.string(json, "id"),
                    Setting.enumValue(Result.class, Json.string(json, "result"), "result"),
                    Json.stringOr(json, "code", null), Json.stringOr(json, "message", null));
        }
    }

    /** A named logger's level as it is on the node (Q8's effective, against the offered settings). */
    public record Effective(String logger, String level) {

        public Effective {
            Protocol.text(logger, "the logger name", Protocol.MAX_LOGGER_CHARS);
            Protocol.text(level, "the level", 16);
        }
    }

    /**
     * What a node reports after a snapshot: which one it applied ({@code sequence} 0 before the first), and how each
     * setting fared.
     */
    public record Status(long sequence, long revision, List<SettingResult> results, List<Effective> effective) {

        public Status {
            if (sequence < 0 || revision < 0) {
                throw new JsonException("a status's sequence and revision must not be negative");
            }
            results = List.copyOf(results);
            effective = List.copyOf(effective);
            if (results.size() > Protocol.MAX_SETTINGS || effective.size() > Protocol.MAX_SETTINGS) {
                throw new JsonException("a status reports more than " + Protocol.MAX_SETTINGS + " settings");
            }
        }

        /** Before any snapshot. */
        public static Status none() {
            return new Status(0, 0, List.of(), List.of());
        }

        Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("sequence", sequence);
            json.put("revision", revision);
            List<Object> list = new ArrayList<>();
            for (SettingResult result : results) {
                list.add(result.toJson());
            }
            json.put("results", list);
            List<Object> levels = new ArrayList<>();
            for (Effective level : effective) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("logger", level.logger());
                item.put("level", level.level());
                levels.add(item);
            }
            json.put("effective", levels);
            return json;
        }

        static Status read(Map<String, Object> json) {
            List<SettingResult> results = new ArrayList<>();
            for (Object item : Json.listOrEmpty(json, "results")) {
                results.add(SettingResult.read(Json.asObject(item, "a result")));
            }
            List<Effective> effective = new ArrayList<>();
            for (Object item : Json.listOrEmpty(json, "effective")) {
                Map<String, Object> level = Json.asObject(item, "an effective level");
                effective.add(new Effective(Json.string(level, "logger"), Json.string(level, "level")));
            }
            return new Status(Json.number(json, "sequence"), Json.number(json, "revision"), results, effective);
        }
    }

    /** A node's poll: its heartbeat, with its latest status. */
    public record Poll(String fleet, String node, String session, String request, Status status) {

        public static final String TYPE = "poll";

        public Poll {
            requireName(fleet);
            requireId(node, "node");
            requireId(session, "session");
            requireId(request, "request");
            Objects.requireNonNull(status, "status");
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = envelope(TYPE, fleet, node, session, request);
            json.put("status", status.toJson());
            return json;
        }

        public static Poll read(Map<String, Object> json) {
            expect(json, TYPE);
            return new Poll(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "session"),
                    Json.string(json, "request"), Status.read(Json.object(json, "status")));
        }
    }

    /** The answer to a poll: a new snapshot, or nothing new by the end of the hold ({@code snapshot} null). */
    public record PollReply(String fleet, String node, String session, String request, Snapshot snapshot) {

        public static final String TYPE = "poll-reply";

        public PollReply {
            requireName(fleet);
            requireId(node, "node");
            requireId(session, "session");
            requireId(request, "request");
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = envelope(TYPE, fleet, node, session, request);
            json.put("snapshot", snapshot == null ? null : snapshot.toJson());
            return json;
        }

        public static PollReply read(Map<String, Object> json) {
            expect(json, TYPE);
            Map<String, Object> snapshot = Json.objectOrNull(json, "snapshot");
            return new PollReply(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "session"),
                    Json.string(json, "request"), snapshot == null ? null : Snapshot.read(snapshot));
        }
    }

    /** The goodbye a node sends on a clean stop (C9). */
    public record Leave(String fleet, String node, String session, String request) {

        public static final String TYPE = "leave";

        public Leave {
            requireName(fleet);
            requireId(node, "node");
            requireId(session, "session");
            requireId(request, "request");
        }

        public Map<String, Object> toJson() {
            return envelope(TYPE, fleet, node, session, request);
        }

        public static Leave read(Map<String, Object> json) {
            expect(json, TYPE);
            return new Leave(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "session"),
                    Json.string(json, "request"));
        }
    }

    /**
     * Why the hub didn't do what was asked. The HTTP status says how the node goes on ({@link Refusal#code} is for
     * people and logs): 401 the token, 403 the session secret, 410 the session ended (join again), 400 a bad message,
     * 409 the protocol version, 429 a limit, 503 the hub is in maintenance.
     */
    public record Refusal(String code, String message, String request) {

        public static final String TYPE = "refused";

        public static final String BAD_TOKEN = "bad-token";
        public static final String BAD_SECRET = "bad-secret";
        public static final String SESSION_ENDED = "session-ended";
        public static final String BAD_MESSAGE = "bad-message";
        public static final String PROTOCOL = "protocol-version";
        public static final String LIMIT = "limit";
        public static final String MAINTENANCE = "maintenance";

        public Refusal {
            Protocol.text(code, "the refusal code", 64);
            Protocol.text(message, "the refusal message", Protocol.MAX_TEXT_CHARS);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("protocol", (long) Protocol.VERSION);
            json.put("type", TYPE);
            json.put("code", code);
            json.put("message", message);
            Setting.putIfPresent(json, "request", request);
            return json;
        }

        public static Refusal read(Map<String, Object> json) {
            if (!TYPE.equals(json.get("type"))) {
                throw new JsonException("not a refusal");
            }
            return new Refusal(Json.string(json, "code"), Json.string(json, "message"),
                    Json.stringOr(json, "request", null));
        }
    }

    /**
     * The message's protocol major, read before anything else, so a hub can refuse a newer node by name (C16).
     */
    public static long protocolOf(Map<String, Object> json) {
        return Json.number(json, "protocol");
    }

    private static Map<String, Object> envelope(String type, String fleet, String node, String session,
            String request) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("protocol", (long) Protocol.VERSION);
        json.put("type", type);
        json.put("fleet", fleet);
        json.put("node", node);
        Setting.putIfPresent(json, "session", session);
        json.put("request", request);
        return json;
    }

    private static void expect(Map<String, Object> json, String type) {
        long protocol = protocolOf(json);
        if (protocol != Protocol.VERSION) {
            throw new JsonException("protocol " + protocol + " is not " + Protocol.VERSION);
        }
        String actual = Json.string(json, "type");
        if (!actual.equals(type)) {
            throw new JsonException("expected a '" + type + "' message, not '" + actual + "'");
        }
    }

    private static void requireName(String name) {
        String problem = Names.problem(name, "fleet");
        if (problem != null) {
            throw new JsonException(problem);
        }
    }

    /** Ids are generated: letters, digits and '-', at most 64. */
    private static void requireId(String id, String what) {
        Protocol.text(id, "the " + what + " id", 64);
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-')) {
                throw new JsonException("the " + what + " id may use only letters, digits and '-'");
            }
        }
    }

    private static List<String> texts(List<String> values, String what, int maxChars) {
        List<String> copy = List.copyOf(values);
        if (copy.size() > 64) {
            throw new JsonException("too many items: " + copy.size());
        }
        for (String value : copy) {
            Protocol.text(value, what, maxChars);
        }
        return copy;
    }

    private static List<String> strings(Map<String, Object> json, String key) {
        List<String> values = new ArrayList<>();
        for (Object item : Json.listOrEmpty(json, key)) {
            if (!(item instanceof String text)) {
                throw new JsonException("\"" + key + "\" holds something that isn't a string");
            }
            values.add(text);
        }
        return values;
    }
}
