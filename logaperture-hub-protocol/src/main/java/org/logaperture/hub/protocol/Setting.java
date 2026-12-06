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

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One fleet setting (doc/specs/hub.md "Settings on a managed node"): a logger's level, or a {@code drop} or {@code
 * trim} rule on a logger, with its tier and who set it and why.
 *
 * <p>On the wire a {@code for} setting carries the time it has left, not when it ends, so the node and hub clocks
 * needn't agree (#6); the hub keeps when it ends ({@link #toStored}, {@link #fromStored}). The {@link #id} is random
 * and never given to another setting (#4); {@code alter rule} keeps a rule's id for its new contents. Nodes compare
 * whole settings ({@link #sameAs}), never ids.
 *
 * @param id               random; names one level or rule, and stays with a rule through {@code alter rule}
 * @param kind             what it sets
 * @param logger           the exact logger name (patterns are not in 1.1.0)
 * @param level            {@link Kind#LEVEL}: the level; otherwise {@code null}
 * @param match            {@link Kind#DROP} and {@link Kind#TRIM}: which records; otherwise {@code null}
 * @param sampleEveryMillis {@link Kind#DROP}: keep one full record this often, or {@code null} for none
 * @param frames           {@link Kind#TRIM}: frames kept per trace
 * @param collapseCauses   {@link Kind#TRIM}: whether causes are collapsed
 * @param tier             {@code for} or {@code sticky}; never {@code session} (#7)
 * @param timeLeftMillis   {@link Tier#FOR}: the time it has left, more than zero; otherwise {@code null}
 * @param reason           why, or {@code null}
 * @param operator         who set it, as claimed by {@code logctl} (C17)
 * @param setAtMillis      when the hub saved it, epoch milliseconds
 * @param request          the id of the {@code logctl} request that made it, or {@code null} (C17)
 */
public record Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
        int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
        long setAtMillis, String request) {

    /** A setting with no request id. */
    public Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
            int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
            long setAtMillis) {
        this(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier, timeLeftMillis, reason,
                operator, setAtMillis, null);
    }

    /** The levels a setting may set: the engine's own. */
    public static final Set<String> LEVELS = Set.of("ALL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");

    /** What a setting sets. */
    public enum Kind {
        LEVEL, DROP, TRIM;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /** How long a setting lasts (#7). */
    public enum Tier {
        FOR, STICKY;

        String wire() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    /**
     * Which records a rule applies to, as {@code logctl add rule} takes them.
     *
     * @param message          text the message contains, or {@code null}
     * @param ignoreCase       whether {@code message} ignores case
     * @param throwable        the throwable's type, or {@code null}
     * @param throwableMessage text the throwable's message contains, or {@code null}
     * @param anyCause         whether a cause may match {@code throwable} and {@code throwableMessage}
     * @param below            the most severe level the rule applies to, or {@code null} for every level: {@code
     *                         logctl}'s {@code --below ERROR} is {@code WARN}
     */
    public record Match(String message, boolean ignoreCase, String throwable, String throwableMessage,
            boolean anyCause, String below) {

        public Match {
            Protocol.optionalText(message, "the message to match", Protocol.MAX_TEXT_CHARS);
            Protocol.optionalText(throwable, "the throwable type", Protocol.MAX_LOGGER_CHARS);
            Protocol.optionalText(throwableMessage, "the throwable message to match", Protocol.MAX_TEXT_CHARS);
            if (below != null && !LEVELS.contains(below)) {
                throw new JsonException("'" + below + "' is not a level");
            }
        }

        Map<String, Object> toJson() {
            Map<String, Object> json = new LinkedHashMap<>();
            putIfPresent(json, "message", message);
            if (ignoreCase) {
                json.put("ignoreCase", true);
            }
            putIfPresent(json, "throwable", throwable);
            putIfPresent(json, "throwableMessage", throwableMessage);
            if (anyCause) {
                json.put("anyCause", true);
            }
            putIfPresent(json, "below", below);
            return json;
        }

        static Match read(Map<String, Object> json) {
            return new Match(Json.stringOr(json, "message", null), Json.boolOr(json, "ignoreCase", false),
                    Json.stringOr(json, "throwable", null), Json.stringOr(json, "throwableMessage", null),
                    Json.boolOr(json, "anyCause", false), Json.stringOr(json, "below", null));
        }
    }

    public Setting {
        text(id, "the setting id", 64);
        Objects.requireNonNull(kind, "kind");
        Protocol.text(logger, "the logger name", Protocol.MAX_LOGGER_CHARS);
        Objects.requireNonNull(tier, "tier");
        switch (kind) {
            case LEVEL -> {
                if (level == null || !LEVELS.contains(level)) {
                    throw new JsonException("a level setting needs a level, one of " + LEVELS);
                }
                if (match != null || sampleEveryMillis != null || frames != 0 || collapseCauses) {
                    throw new JsonException("a level setting has no rule members");
                }
            }
            case DROP -> {
                requireRule(level, match);
                if (match.message() == null && match.throwable() == null && match.throwableMessage() == null) {
                    throw new JsonException("a drop rule needs a message or throwable to match");
                }
                if (sampleEveryMillis != null && sampleEveryMillis <= 0) {
                    throw new JsonException("sampleEveryMillis must be more than zero");
                }
                if (frames != 0 || collapseCauses) {
                    throw new JsonException("a drop rule has no trim members");
                }
            }
            case TRIM -> {
                requireRule(level, match);
                if (frames < 0) {
                    throw new JsonException("frames must not be negative");
                }
                if (sampleEveryMillis != null) {
                    throw new JsonException("a trim rule has no sampleEveryMillis");
                }
            }
        }
        if (tier == Tier.FOR) {
            if (timeLeftMillis == null || timeLeftMillis <= 0) {
                throw new JsonException("a 'for' setting needs a time left of more than zero");
            }
        } else if (timeLeftMillis != null) {
            throw new JsonException("only a 'for' setting has a time left");
        }
        Protocol.optionalText(reason, "the reason", Protocol.MAX_TEXT_CHARS);
        Protocol.text(operator, "the operator", Protocol.MAX_TEXT_CHARS);
        if (request != null) {
            text(request, "the request id", 64);
        }
    }

    private static void requireRule(String level, Match match) {
        if (level != null) {
            throw new JsonException("a rule setting has no level");
        }
        if (match == null) {
            throw new JsonException("a rule setting needs a match");
        }
    }

    private static void text(String text, String what, int maxChars) {
        Protocol.text(text, what, maxChars);
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-' || c == '_')) {
                throw new JsonException(what + " may use only letters, digits, '-' and '_'");
            }
        }
    }

    /** This setting with {@code timeLeftMillis}, as the hub sends it after counting down. */
    public Setting withTimeLeft(Long timeLeftMillis) {
        return new Setting(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier,
                timeLeftMillis, reason, operator, setAtMillis, request);
    }

    /**
     * Whether {@code other} sets the same thing in the same way, ignoring the id, when it was saved, the request that
     * made it and how much time it has left (#4). Time left is compared by the caller, which knows how much its
     * own copy has left.
     */
    public boolean sameAs(Setting other) {
        return other != null && kind == other.kind && logger.equals(other.logger)
                && Objects.equals(level, other.level) && Objects.equals(match, other.match)
                && Objects.equals(sampleEveryMillis, other.sampleEveryMillis) && frames == other.frames
                && collapseCauses == other.collapseCauses && tier == other.tier
                && Objects.equals(reason, other.reason) && operator.equals(other.operator);
    }

    /** The wire form. */
    public Map<String, Object> toJson() {
        Map<String, Object> json = body();
        if (timeLeftMillis != null) {
            json.put("timeLeftMillis", timeLeftMillis);
        }
        return json;
    }

    /** The hub's stored form: as on the wire, but with when a {@code for} setting ends instead of its time left. */
    public Map<String, Object> toStored(long nowMillis) {
        Map<String, Object> json = body();
        if (timeLeftMillis != null) {
            json.put("expiresAtMillis", nowMillis + timeLeftMillis);
        }
        return json;
    }

    private Map<String, Object> body() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("id", id);
        json.put("kind", kind.wire());
        json.put("logger", logger);
        putIfPresent(json, "level", level);
        if (match != null) {
            json.put("match", match.toJson());
        }
        putIfPresent(json, "sampleEveryMillis", sampleEveryMillis);
        if (kind == Kind.TRIM) {
            json.put("frames", (long) frames);
            json.put("collapseCauses", collapseCauses);
        }
        json.put("tier", tier.wire());
        putIfPresent(json, "reason", reason);
        json.put("operator", operator);
        json.put("setAtMillis", setAtMillis);
        putIfPresent(json, "request", request);
        return json;
    }

    /** Reads the wire form. */
    public static Setting read(Map<String, Object> json) {
        return read(json, Json.numberOrNull(json, "timeLeftMillis"));
    }

    /**
     * Reads the stored form. A {@code for} setting that has ended by {@code nowMillis} is {@code null}: it no longer
     * applies.
     */
    public static Setting fromStored(Map<String, Object> json, long nowMillis) {
        Long expiresAt = Json.numberOrNull(json, "expiresAtMillis");
        if (expiresAt == null) {
            return read(json, null);
        }
        if (expiresAt <= nowMillis) {
            read(json, 1L); // still checked, so a damaged entry is reported, not silently dropped
            return null;
        }
        return read(json, expiresAt - nowMillis);
    }

    private static Setting read(Map<String, Object> json, Long timeLeftMillis) {
        Map<String, Object> match = Json.objectOrNull(json, "match");
        Long frames = Json.numberOrNull(json, "frames");
        if (frames != null && (frames < 0 || frames > Integer.MAX_VALUE)) {
            throw new JsonException("frames is out of range");
        }
        return new Setting(Json.string(json, "id"), enumValue(Kind.class, Json.string(json, "kind"), "kind"),
                Json.string(json, "logger"), Json.stringOr(json, "level", null),
                match == null ? null : Match.read(match), Json.numberOrNull(json, "sampleEveryMillis"),
                frames == null ? 0 : frames.intValue(), Json.boolOr(json, "collapseCauses", false),
                enumValue(Tier.class, Json.string(json, "tier"), "tier"), timeLeftMillis,
                Json.stringOr(json, "reason", null), Json.string(json, "operator"), Json.number(json, "setAtMillis"),
                Json.stringOr(json, "request", null));
    }

    static <E extends Enum<E>> E enumValue(Class<E> type, String wire, String what) {
        for (E value : type.getEnumConstants()) {
            if (value.name().toLowerCase(Locale.ROOT).equals(wire)) {
                return value;
            }
        }
        throw new JsonException("'" + wire + "' is not a " + what);
    }

    static void putIfPresent(Map<String, Object> json, String key, Object value) {
        if (value != null) {
            json.put(key, value);
        }
    }
}
