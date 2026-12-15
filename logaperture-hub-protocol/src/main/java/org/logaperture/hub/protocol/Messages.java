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
 *   <li>{@link Read} (hub to node, in a {@link PollReply}): a read {@code logctl} asked for; the node sends an
 *       {@link Answer} ({@link Protocol#ANSWER_PATH}).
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
    public record Snapshot(long sequence, long revision, List<Setting> settings, String request, String operator,
            List<Unknown> unknown) {

        /**
         * A setting in a snapshot that this node can't apply, because a later version made it (doc/specs/
         * hub-more-commands.md M13): reported as unsupported, while the rest are applied.
         *
         * @param what what it doesn't know, such as {@code 'storms' settings}
         */
        public record Unknown(String id, String what) {
        }

        /** A snapshot of a revision no {@code logctl} change made (the empty fleet a join created). */
        public Snapshot(long sequence, long revision, List<Setting> settings) {
            this(sequence, revision, settings, null, null);
        }

        /** A snapshot of settings this node knows. */
        public Snapshot(long sequence, long revision, List<Setting> settings, String request, String operator) {
            this(sequence, revision, settings, request, operator, List.of());
        }

        public Snapshot {
            if (sequence < 1) {
                throw new JsonException("a snapshot's sequence starts at 1");
            }
            if (revision < 0) {
                throw new JsonException("a snapshot's revision must not be negative");
            }
            settings = List.copyOf(settings);
            unknown = List.copyOf(unknown);
            if (settings.size() + unknown.size() > Protocol.MAX_SETTINGS) {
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
            List<Unknown> unknown = new ArrayList<>();
            for (Object item : Json.list(json, "settings")) {
                Map<String, Object> setting = Json.asObject(item, "a setting");
                String what = Setting.unknownTo(setting);
                if (what != null) {
                    String id = Json.string(setting, "id");
                    requireId(id, "setting");
                    unknown.add(new Unknown(id, what));
                } else {
                    settings.add(Setting.read(setting));
                }
            }
            return new Snapshot(Json.number(json, "sequence"), Json.number(json, "revision"), settings,
                    Json.stringOr(json, "request", null), Json.stringOr(json, "operator", null), unknown);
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

        /** The node has no handler of the setting's name (doc/specs/hub-more-commands.md M2). */
        public static final String NO_SUCH_HANDLER = "no-such-handler";
        /** In the node's first minute: the handler may yet be set up, and is waited for (M4). */
        public static final String HANDLER_NOT_YET = "handler-not-yet";
        /** Applied with a note: how many loggers under it a forced level set too (M6). */
        public static final String FORCED = "forced";
        /** Applied with a note: some of the default handlers' names aren't on this node (M10). */
        public static final String HANDLERS_MISSING = "handlers-missing";
        /** The setting is of a kind, or needs a member, that the node's version doesn't know (M13). */
        public static final String UNKNOWN_SETTING = "unknown-setting";
        /** The node's logging framework has no handler levels: Logback, say. */
        public static final String NO_HANDLER_LEVELS = "no-handler-levels";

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

    /**
     * The answer to a poll: a new snapshot, or nothing new by the end of the hold ({@code snapshot} null), and any
     * reads for the node to run (only to a node that declared {@link Protocol#CAPABILITY_READS}).
     *
     * <p>Reading it takes each read on its own: one this node can't take (a newer hub's argument type or time limit,
     * C16) is in {@code unreadable}, for the node to refuse, and never fails the poll and its snapshot.
     * {@code unreadable} is only ever read, never written.
     */
    public record PollReply(String fleet, String node, String session, String request, Snapshot snapshot,
            List<Read> reads, List<Unreadable> unreadable) {

        public static final String TYPE = "poll-reply";

        public PollReply {
            requireName(fleet);
            requireId(node, "node");
            requireId(session, "session");
            requireId(request, "request");
            reads = reads == null ? List.of() : List.copyOf(reads);
            unreadable = unreadable == null ? List.of() : List.copyOf(unreadable);
        }

        public PollReply(String fleet, String node, String session, String request, Snapshot snapshot,
                List<Read> reads) {
            this(fleet, node, session, request, snapshot, reads, List.of());
        }

        public PollReply(String fleet, String node, String session, String request, Snapshot snapshot) {
            this(fleet, node, session, request, snapshot, List.of(), List.of());
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = envelope(TYPE, fleet, node, session, request);
            json.put("snapshot", snapshot == null ? null : snapshot.toJson());
            if (!reads.isEmpty()) {
                List<Object> list = new ArrayList<>();
                for (Read read : reads) {
                    list.add(read.toJson());
                }
                json.put("reads", list);
            }
            return json;
        }

        public static PollReply read(Map<String, Object> json) {
            expect(json, TYPE);
            Map<String, Object> snapshot = Json.objectOrNull(json, "snapshot");
            List<Read> reads = new ArrayList<>();
            List<Unreadable> unreadable = new ArrayList<>();
            Object items = json.get("reads");
            if (items instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?>)) {
                        continue; // nothing to answer to
                    }
                    Map<String, Object> read = Json.asObject(item, "a read");
                    try {
                        reads.add(Read.read(read));
                    } catch (JsonException e) {
                        Object request = read.get("request");
                        if (request instanceof String id && isId(id)) {
                            unreadable.add(new Unreadable(id, e.getMessage()));
                        }
                    }
                }
            }
            return new PollReply(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "session"),
                    Json.string(json, "request"), snapshot == null ? null : Snapshot.read(snapshot), reads,
                    unreadable);
        }
    }

    /** A read in a poll reply that this node can't take, and why: the node refuses it in its {@link Answer}. */
    public record Unreadable(String request, String problem) {
    }

    /**
     * A read {@code logctl} asked of one node: an agent operation and its arguments (strings, numbers, booleans or
     * null). The operation isn't checked here, so a node can refuse one it doesn't know in its {@link Answer} rather
     * than fail the whole poll; it runs only {@link Protocol#READ_OPERATIONS}.
     *
     * @param timeLeftMillis how long the hub waits for the answer, counted from receipt (Q4). A {@code signature}
     *                       member is reserved (S2).
     */
    public record Read(String request, String operation, List<Object> args, long timeLeftMillis) {

        public Read {
            requireId(request, "request");
            Protocol.text(operation, "the operation", 64);
            args = args == null ? List.of() : java.util.Collections.unmodifiableList(new ArrayList<>(args));
            if (args.size() > 16) {
                throw new JsonException("a read has at most 16 arguments");
            }
            for (Object arg : args) {
                if (!(arg == null || arg instanceof String || arg instanceof Long || arg instanceof Boolean)) {
                    throw new JsonException("a read's arguments are strings, numbers, booleans or null");
                }
            }
            if (timeLeftMillis <= 0 || timeLeftMillis > Protocol.MAX_READ_MILLIS) {
                throw new JsonException("a read's timeLeftMillis must be from 1 to " + Protocol.MAX_READ_MILLIS);
            }
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            json.put("request", request);
            json.put("operation", operation);
            json.put("args", new ArrayList<>(args));
            json.put("timeLeftMillis", timeLeftMillis);
            return json;
        }

        public static Read read(Map<String, Object> json) {
            return new Read(Json.string(json, "request"), Json.string(json, "operation"),
                    Json.listOrEmpty(json, "args"), Json.number(json, "timeLeftMillis"));
        }
    }

    /**
     * What a node's read gave: {@code result}, any JSON value, or, when {@code code} is set, why there is none.
     *
     * @param to      the {@link Read}'s request id
     * @param code    {@link #REFUSED} (an operation this node doesn't run), {@link #INVALID} (the operation refused an
     *                argument), {@link #DENIED} (the JVM's policy doesn't allow it; {@code message} names the
     *                capability), {@link #FAILED} (the operation threw otherwise) or {@link #TOO_LARGE}; {@code null}
     *                when it worked
     * @param message for people, when {@code code} is set
     */
    public record Answer(String fleet, String node, String session, String request, String to, Object result,
            String code, String message) {

        public static final String TYPE = "answer";

        public static final String REFUSED = "refused";
        public static final String FAILED = "failed";
        public static final String TOO_LARGE = "too-large";
        public static final String INVALID = "invalid";
        public static final String DENIED = "denied";

        public Answer {
            requireName(fleet);
            requireId(node, "node");
            requireId(session, "session");
            requireId(request, "request");
            requireId(to, "read");
            if (code != null) {
                Protocol.text(code, "the answer code", 64);
                message = message == null || message.isEmpty() ? code : message;
                message = Protocol.cut(message, Protocol.MAX_TEXT_CHARS);
                result = null;
            }
        }

        public static Answer of(String fleet, String node, String session, String request, String to,
                Object result) {
            return new Answer(fleet, node, session, request, to, result, null, null);
        }

        public static Answer refused(String fleet, String node, String session, String request, String to,
                String code, String message) {
            return new Answer(fleet, node, session, request, to, null, code, message);
        }

        public Map<String, Object> toJson() {
            Map<String, Object> json = envelope(TYPE, fleet, node, session, request);
            json.put("to", to);
            json.put("result", result);
            Setting.putIfPresent(json, "code", code);
            Setting.putIfPresent(json, "message", code == null ? null : message);
            return json;
        }

        public static Answer read(Map<String, Object> json) {
            expect(json, TYPE);
            return new Answer(Json.string(json, "fleet"), Json.string(json, "node"), Json.string(json, "session"),
                    Json.string(json, "request"), Json.string(json, "to"), json.get("result"),
                    Json.stringOr(json, "code", null), Json.stringOr(json, "message", null));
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

    private static boolean isId(String id) {
        try {
            requireId(id, "read");
            return true;
        } catch (JsonException e) {
            return false;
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
