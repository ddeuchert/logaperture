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
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * One fleet setting (doc/specs/hub.md "Settings on a managed node"): a logger's level, a {@code drop} or {@code trim}
 * rule on a logger, or a handler's level (doc/specs/hub-more-commands.md), with its tier and who set it and why.
 *
 * <p>On the wire a {@code for} setting carries the time it has left, not when it ends, so the node and hub clocks
 * needn't agree (#6); the hub keeps when it ends ({@link #toStored}, {@link #fromStored}). The {@link #id} is random
 * and never given to another setting (#4); {@code alter rule} keeps a rule's id for its new contents. Nodes compare
 * whole settings ({@link #sameAs}), never ids.
 *
 * @param id               random; names one level or rule, and stays with a rule through {@code alter rule}
 * @param kind             what it sets
 * @param logger           the exact logger name; {@code null} for {@link Kind#HANDLER}
 * @param level            {@link Kind#LEVEL}: the level; {@link Kind#HANDLER}: the level or {@code AUTO}; otherwise
 *                         {@code null}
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
 * @param handler          {@link Kind#HANDLER}: the handler's name, as {@code logctl list handlers} shows it, or {@code
 *                         ALL_HANDLERS} or {@code DEFAULT_HANDLERS}; otherwise {@code null}
 * @param keepHandlers     {@link Kind#LEVEL}: the default handlers don't follow it ({@code --keep-handlers})
 */
public record Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
        int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
        long setAtMillis, String request, String handler, boolean keepHandlers, boolean force,
        List<String> handlers, boolean enabled) {

    /** As before storm detection (doc/specs/hub-more-commands.md slice 3). */
    public Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
            int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
            long setAtMillis, String request, String handler, boolean keepHandlers, boolean force,
            List<String> handlers) {
        this(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier, timeLeftMillis, reason,
                operator, setAtMillis, request, handler, keepHandlers, force, handlers, false);
    }

    /** As before {@code --force} and the default handlers (doc/specs/hub-more-commands.md slice 2). */
    public Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
            int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
            long setAtMillis, String request, String handler, boolean keepHandlers) {
        this(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier, timeLeftMillis, reason,
                operator, setAtMillis, request, handler, keepHandlers, false, null);
    }

    /** A logger's level or a rule. */
    public Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
            int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
            long setAtMillis, String request) {
        this(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier, timeLeftMillis, reason,
                operator, setAtMillis, request, null, false);
    }

    /** A handler's level, or {@code AUTO}. */
    public static Setting handler(String id, String handler, String level, Tier tier, Long timeLeftMillis,
            String reason, String operator, long setAtMillis, String request) {
        return new Setting(id, Kind.HANDLER, null, level, null, null, 0, false, tier, timeLeftMillis, reason, operator,
                setAtMillis, request, handler, false);
    }

    /** The handlers that follow a raised logger ({@code set default-handler}): kept until reset, as on one JVM. */
    public static Setting defaultHandlers(String id, List<String> handlers, String operator, long setAtMillis,
            String request) {
        return new Setting(id, Kind.DEFAULT_HANDLERS, null, null, null, null, 0, false, Tier.STICKY, null, null,
                operator, setAtMillis, request, null, false, false, handlers, false);
    }

    /**
     * Storm detection on or off on every node ({@code enable|disable storms}, M11): one per fleet. When it ends, or is
     * removed, a node goes back to the position it started with.
     */
    public static Setting storms(String id, boolean enabled, Tier tier, Long timeLeftMillis, String reason,
            String operator, long setAtMillis, String request) {
        return new Setting(id, Kind.STORMS, null, null, null, null, 0, false, tier, timeLeftMillis, reason, operator,
                setAtMillis, request, null, false, false, null, enabled);
    }

    /** This level setting, with {@code --keep-handlers} or without. */
    public Setting withKeepHandlers(boolean keepHandlers) {
        return new Setting(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier,
                timeLeftMillis, reason, operator, setAtMillis, request, handler, keepHandlers, force, handlers, enabled);
    }

    /** This level setting, with {@code --force} or without: the loggers under it with a level of their own too. */
    public Setting withForce(boolean force) {
        return new Setting(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier,
                timeLeftMillis, reason, operator, setAtMillis, request, handler, keepHandlers, force, handlers, enabled);
    }

    /** The most names a default handlers setting may list. */
    public static final int MAX_HANDLERS = 64;

    /** A setting with no request id. */
    public Setting(String id, Kind kind, String logger, String level, Match match, Long sampleEveryMillis,
            int frames, boolean collapseCauses, Tier tier, Long timeLeftMillis, String reason, String operator,
            long setAtMillis) {
        this(id, kind, logger, level, match, sampleEveryMillis, frames, collapseCauses, tier, timeLeftMillis, reason,
                operator, setAtMillis, null);
    }

    /** The levels a setting may set: the engine's own. */
    public static final Set<String> LEVELS = Set.of("ALL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF");

    /** The levels a handler setting may set: the engine's own, and {@code AUTO}. */
    public static final Set<String> HANDLER_LEVELS = Set.of("ALL", "TRACE", "DEBUG", "INFO", "WARN", "ERROR", "OFF",
            "AUTO");

    /**
     * What a setting sets. A node that meets a kind it doesn't know reports that setting as unsupported and applies the
     * rest (doc/specs/hub-more-commands.md M13): see {@link Messages.Snapshot#unknown}.
     */
    public enum Kind {
        LEVEL, DROP, TRIM, HANDLER, DEFAULT_HANDLERS, STORMS;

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
        if (kind == Kind.HANDLER) {
            if (logger != null) {
                throw new JsonException("a handler setting has no logger");
            }
            Protocol.text(handler, "the handler name", Protocol.MAX_LOGGER_CHARS);
        } else if (kind == Kind.STORMS) {
            if (logger != null || handler != null || level != null) {
                throw new JsonException("a storm detection setting has only its position");
            }
        } else if (kind == Kind.DEFAULT_HANDLERS) {
            if (logger != null || handler != null || level != null) {
                throw new JsonException("a default handlers setting has only its handlers");
            }
            if (handlers == null || handlers.isEmpty() || handlers.size() > MAX_HANDLERS) {
                throw new JsonException("a default handlers setting names 1 to " + MAX_HANDLERS + " handlers");
            }
            for (String name : handlers) {
                Protocol.text(name, "a handler name", Protocol.MAX_LOGGER_CHARS);
            }
            handlers = List.copyOf(handlers);
            if (tier != Tier.STICKY) {
                throw new JsonException("a default handlers setting is sticky");
            }
        } else {
            Protocol.text(logger, "the logger name", Protocol.MAX_LOGGER_CHARS);
            if (handler != null) {
                throw new JsonException("only a handler setting names a handler");
            }
        }
        if (keepHandlers && kind != Kind.LEVEL) {
            throw new JsonException("only a level setting keeps the handlers");
        }
        if (force && kind != Kind.LEVEL) {
            throw new JsonException("only a level setting is forced");
        }
        if (handlers != null && kind != Kind.DEFAULT_HANDLERS) {
            throw new JsonException("only a default handlers setting lists handlers");
        }
        if (enabled && kind != Kind.STORMS) {
            throw new JsonException("only a storm detection setting is enabled");
        }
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
            case DEFAULT_HANDLERS -> {
                if (match != null || sampleEveryMillis != null || frames != 0 || collapseCauses) {
                    throw new JsonException("a default handlers setting has no rule members");
                }
            }
            case STORMS -> {
                if (match != null || sampleEveryMillis != null || frames != 0 || collapseCauses) {
                    throw new JsonException("a storm detection setting has no rule members");
                }
            }
            case HANDLER -> {
                if (level == null || !HANDLER_LEVELS.contains(level)) {
                    throw new JsonException("a handler setting needs a level, one of " + HANDLER_LEVELS);
                }
                if (match != null || sampleEveryMillis != null || frames != 0 || collapseCauses) {
                    throw new JsonException("a handler setting has no rule members");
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
                timeLeftMillis, reason, operator, setAtMillis, request, handler, keepHandlers, force, handlers, enabled);
    }

    /**
     * Whether {@code other} sets the same thing in the same way, ignoring the id, when it was saved, the request that
     * made it and how much time it has left (#4). Time left is compared by the caller, which knows how much its
     * own copy has left.
     */
    public boolean sameAs(Setting other) {
        return other != null && kind == other.kind && Objects.equals(logger, other.logger)
                && Objects.equals(handler, other.handler) && keepHandlers == other.keepHandlers
                && force == other.force && Objects.equals(handlers, other.handlers) && enabled == other.enabled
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
        putIfPresent(json, "logger", logger);
        putIfPresent(json, "handler", handler);
        putIfPresent(json, "level", level);
        if (keepHandlers) {
            json.put("keepHandlers", true);
        }
        if (force) {
            json.put("force", true);
            // an older node would set the logger alone, as if this were a plain level (M13)
            json.put("needs", List.of("force"));
        }
        if (handlers != null) {
            json.put("handlers", new java.util.ArrayList<Object>(handlers));
        }
        if (kind == Kind.STORMS) {
            json.put("enabled", enabled);
        }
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
                Json.stringOr(json, "logger", null), Json.stringOr(json, "level", null),
                match == null ? null : Match.read(match), Json.numberOrNull(json, "sampleEveryMillis"),
                frames == null ? 0 : frames.intValue(), Json.boolOr(json, "collapseCauses", false),
                enumValue(Tier.class, Json.string(json, "tier"), "tier"), timeLeftMillis,
                Json.stringOr(json, "reason", null), Json.string(json, "operator"), Json.number(json, "setAtMillis"),
                Json.stringOr(json, "request", null), Json.stringOr(json, "handler", null),
                Json.boolOr(json, "keepHandlers", false), Json.boolOr(json, "force", false), handlers(json),
                Json.boolOr(json, "enabled", false));
    }

    private static List<String> handlers(Map<String, Object> json) {
        if (!json.containsKey("handlers")) {
            return null;
        }
        List<String> names = new java.util.ArrayList<>();
        for (Object name : Json.list(json, "handlers")) {
            if (!(name instanceof String text)) {
                throw new JsonException("a handler name must be text");
            }
            names.add(text);
        }
        return names;
    }

    /**
     * What a node that reads {@code json} can't apply, or {@code null} when it can (doc/specs/hub-more-commands.md M13):
     * a kind it doesn't know, or a member listed in {@code needs} that it doesn't know. A later version that changes
     * what a known kind means lists the member that changes it in {@code needs}, so that an older node doesn't apply
     * the setting as if it meant what it used to.
     */
    public static String unknownTo(Map<String, Object> json) {
        String kind = Json.stringOr(json, "kind", null);
        if (kind != null) {
            boolean known = false;
            for (Kind candidate : Kind.values()) {
                known |= candidate.wire().equals(kind);
            }
            if (!known) {
                return "'" + kind + "' settings";
            }
        }
        Object needs = json.get("needs");
        if (needs instanceof java.util.List<?> list) {
            for (Object need : list) {
                if (!(need instanceof String name) || !KNOWN_NEEDS.contains(name)) {
                    return "'" + need + "' in a setting";
                }
            }
        }
        return null;
    }

    /** The members a setting's {@code needs} may list that this version knows. */
    static final Set<String> KNOWN_NEEDS = Set.of("force");

    static <E extends Enum<E>> E enumValue(Class<E> type, String wire, String what) {
        for (E value : type.getEnumConstants()) {
            if (value.name().toLowerCase(Locale.ROOT).equals(wire)) { // DEFAULT_HANDLERS is default_handlers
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
