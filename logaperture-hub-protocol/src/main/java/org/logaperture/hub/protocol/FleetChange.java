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

/**
 * One change to a fleet's settings, as {@code logctl --fleet} asks the hub for it (doc/specs/hub.md "{@code logctl} on
 * the hub host"). The hub works out the fleet's next settings from it; {@code logctl} fills in every default first
 * ({@code --below}, the sample interval, the tier), so the hub stores what was meant, not what was left out.
 *
 * <p>A member is {@code null} (or {@code false}) when not given. For {@link Kind#ALTER_RULE} that means "keep": the
 * {@code clear…} flags take a part away, and {@code tier} {@code null} keeps the rule's lifetime.
 *
 * @param kind          what to change
 * @param logger        the exact logger name, for the kinds about a logger
 * @param level         {@link Kind#SET_LEVEL}: the level
 * @param ruleId        {@link Kind#ALTER_RULE}, {@link Kind#RESET_RULE}: the rule's id
 * @param rule          {@link Kind#ADD_RULE}: {@link Setting.Kind#DROP} or {@link Setting.Kind#TRIM}
 * @param below         the most severe level a rule applies to (as in {@link Setting.Match#below})
 * @param sampleFull    {@code true} to keep one full record every {@code sampleEveryMillis}, {@code false} for none
 * @param tier          {@code for} or {@code sticky}; never {@code session} (#7)
 * @param forMillis     {@link Setting.Tier#FOR}: how long
 * @param includeSticky a reset removes {@code sticky} settings too
 * @param operator      who asks, as {@code logctl} claims it (C17)
 * @param request       a random id for this request, audited on the hub and on every node (C17)
 * @param handler       {@link Kind#SET_HANDLER}, {@link Kind#RESET_HANDLER}: the handler's name
 * @param keepHandlers  {@link Kind#SET_LEVEL}: {@code --keep-handlers}, the default handlers don't follow
 */
public record FleetChange(Kind kind, String logger, String level, String ruleId, Setting.Kind rule, String message,
        boolean ignoreCase, boolean clearMessage, String throwable, boolean clearThrowable, String throwableMessage,
        boolean clearThrowableMessage, Boolean anyCause, String below, Boolean sampleFull, Long sampleEveryMillis,
        Integer frames, Boolean collapseCauses, Setting.Tier tier, Long forMillis, boolean includeSticky,
        String reason, String operator, String request, String handler, boolean keepHandlers, boolean force,
        List<String> loggers, List<String> handlers) {

    /**
     * The most loggers one change sets or resets: a pattern that matches more is refused (doc/specs/
     * hub-more-commands.md M7).
     */
    public static final int MAX_LOGGERS = 100;

    /** What a change does. */
    public enum Kind {
        SET_LEVEL, RESET_LOGGER, RESET_LOGGERS, ADD_RULE, ALTER_RULE, RESET_RULE, RESET_RULES, SET_HANDLER,
        RESET_HANDLER, RESET_HANDLERS, SET_DEFAULT_HANDLERS, RESET_DEFAULT_HANDLERS, ENABLE_STORMS, DISABLE_STORMS;

        String wire() {
            return name().toLowerCase(Locale.ROOT).replace('_', '-');
        }
    }

    /** A change about loggers or rules. */
    public FleetChange(Kind kind, String logger, String level, String ruleId, Setting.Kind rule, String message,
            boolean ignoreCase, boolean clearMessage, String throwable, boolean clearThrowable, String throwableMessage,
            boolean clearThrowableMessage, Boolean anyCause, String below, Boolean sampleFull, Long sampleEveryMillis,
            Integer frames, Boolean collapseCauses, Setting.Tier tier, Long forMillis, boolean includeSticky,
            String reason, String operator, String request) {
        this(kind, logger, level, ruleId, rule, message, ignoreCase, clearMessage, throwable, clearThrowable,
                throwableMessage, clearThrowableMessage, anyCause, below, sampleFull, sampleEveryMillis, frames,
                collapseCauses, tier, forMillis, includeSticky, reason, operator, request, null, false);
    }

    /** As before {@code --force}, patterns and the default handlers (doc/specs/hub-more-commands.md slice 2). */
    public FleetChange(Kind kind, String logger, String level, String ruleId, Setting.Kind rule, String message,
            boolean ignoreCase, boolean clearMessage, String throwable, boolean clearThrowable, String throwableMessage,
            boolean clearThrowableMessage, Boolean anyCause, String below, Boolean sampleFull, Long sampleEveryMillis,
            Integer frames, Boolean collapseCauses, Setting.Tier tier, Long forMillis, boolean includeSticky,
            String reason, String operator, String request, String handler, boolean keepHandlers) {
        this(kind, logger, level, ruleId, rule, message, ignoreCase, clearMessage, throwable, clearThrowable,
                throwableMessage, clearThrowableMessage, anyCause, below, sampleFull, sampleEveryMillis, frames,
                collapseCauses, tier, forMillis, includeSticky, reason, operator, request, handler, keepHandlers, false,
                null, null);
    }

    public FleetChange {
        Objects.requireNonNull(kind, "kind");
        if (loggers != null) {
            loggers = List.copyOf(loggers);
        }
        if (handlers != null) {
            handlers = List.copyOf(handlers);
        }
        switch (kind) {
            case SET_LEVEL -> {
                requireLoggers(logger, loggers);
                if (level == null || !Setting.LEVELS.contains(level)) {
                    throw new JsonException("a level change needs a level, one of " + Setting.LEVELS);
                }
                requireTier(tier, forMillis);
            }
            case RESET_LOGGER -> requireLoggers(logger, loggers);
            case ADD_RULE -> {
                Protocol.text(logger, "the logger name", Protocol.MAX_LOGGER_CHARS);
                if (rule != Setting.Kind.DROP && rule != Setting.Kind.TRIM) {
                    throw new JsonException("a rule is 'drop' or 'trim'");
                }
                requireTier(tier, forMillis);
            }
            case ALTER_RULE, RESET_RULE -> Protocol.text(ruleId, "the rule id", 64);
            case SET_HANDLER -> {
                Protocol.text(handler, "the handler name", Protocol.MAX_LOGGER_CHARS);
                if (level == null || !Setting.HANDLER_LEVELS.contains(level)) {
                    throw new JsonException("a handler change needs a level, one of " + Setting.HANDLER_LEVELS);
                }
                requireTier(tier, forMillis);
            }
            case RESET_HANDLER -> Protocol.text(handler, "the handler name", Protocol.MAX_LOGGER_CHARS);
            case SET_DEFAULT_HANDLERS -> {
                if (handlers == null || handlers.isEmpty() || handlers.size() > Setting.MAX_HANDLERS) {
                    throw new JsonException("'set default-handler' names 1 to " + Setting.MAX_HANDLERS + " handlers");
                }
                for (String name : handlers) {
                    Protocol.text(name, "a handler name", Protocol.MAX_LOGGER_CHARS);
                }
                if (tier != null || forMillis != null) {
                    throw new JsonException("the default handlers are kept until reset: they take no tier");
                }
            }
            case ENABLE_STORMS, DISABLE_STORMS -> requireTier(tier, forMillis);
            case RESET_LOGGERS, RESET_RULES, RESET_HANDLERS, RESET_DEFAULT_HANDLERS -> {
                // nothing more to name
            }
        }
        if (loggers != null && kind != Kind.SET_LEVEL && kind != Kind.RESET_LOGGER) {
            throw new JsonException("only 'set logger' and 'reset logger' name several loggers");
        }
        if (handlers != null && kind != Kind.SET_DEFAULT_HANDLERS) {
            throw new JsonException("only 'set default-handler' lists handlers");
        }
        if (force && kind != Kind.SET_LEVEL) {
            throw new JsonException("only 'set logger' takes --force");
        }
        if (keepHandlers && kind != Kind.SET_LEVEL) {
            throw new JsonException("only 'set logger' keeps the handlers");
        }
        if (tier != null && tier == Setting.Tier.FOR && (forMillis == null || forMillis <= 0)) {
            throw new JsonException("a 'for' change needs a time of more than zero");
        }
        if (below != null && !Setting.LEVELS.contains(below)) {
            throw new JsonException("'" + below + "' is not a level");
        }
        if (sampleEveryMillis != null && sampleEveryMillis <= 0) {
            throw new JsonException("sampleEveryMillis must be more than zero");
        }
        if (frames != null && frames < 0) {
            throw new JsonException("frames must not be negative");
        }
        Protocol.optionalText(message, "the message to match", Protocol.MAX_TEXT_CHARS);
        Protocol.optionalText(throwable, "the throwable type", Protocol.MAX_LOGGER_CHARS);
        Protocol.optionalText(throwableMessage, "the throwable message to match", Protocol.MAX_TEXT_CHARS);
        Protocol.optionalText(reason, "the reason", Protocol.MAX_TEXT_CHARS);
        Protocol.text(operator, "the operator", Protocol.MAX_TEXT_CHARS);
        Protocol.text(request, "the request id", 64);
        for (int i = 0; i < request.length(); i++) {
            char c = request.charAt(i);
            if (!(c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '-')) {
                throw new JsonException("the request id may use only letters, digits and '-'");
            }
        }
    }

    /** One logger by name, or several (a pattern's matches, M7): never both. */
    private static void requireLoggers(String logger, List<String> loggers) {
        if (loggers == null) {
            Protocol.text(logger, "the logger name", Protocol.MAX_LOGGER_CHARS);
            return;
        }
        if (logger != null) {
            throw new JsonException("a change names one logger or several, not both");
        }
        if (loggers.isEmpty() || loggers.size() > MAX_LOGGERS) {
            throw new JsonException("a change names 1 to " + MAX_LOGGERS + " loggers");
        }
        for (String name : loggers) {
            Protocol.text(name, "a logger name", Protocol.MAX_LOGGER_CHARS);
        }
    }

    /** This change, removing sticky settings too. */
    public FleetChange withIncludeSticky() {
        return new FleetChange(kind, logger, level, ruleId, rule, message, ignoreCase, clearMessage, throwable,
                clearThrowable, throwableMessage, clearThrowableMessage, anyCause, below, sampleFull, sampleEveryMillis,
                frames, collapseCauses, tier, forMillis, true, reason, operator, request, handler, keepHandlers, force,
                loggers, handlers);
    }

    /** The loggers this change sets or resets: its one logger, or its several. */
    public List<String> loggerNames() {
        return loggers != null ? loggers : logger == null ? List.of() : List.of(logger);
    }

    private static void requireTier(Setting.Tier tier, Long forMillis) {
        if (tier == null) {
            throw new JsonException("a fleet setting needs a tier: 'for' or 'sticky' (#7)");
        }
        if (tier == Setting.Tier.STICKY && forMillis != null) {
            throw new JsonException("only a 'for' setting has a time");
        }
    }

    /** {@code set logger <logger> <level> for|sticky}. */
    public static FleetChange setLevel(String logger, String level, Setting.Tier tier, Long forMillis, String reason,
            String operator, String request) {
        return new FleetChange(Kind.SET_LEVEL, logger, level, null, null, null, false, false, null, false, null, false,
                null, null, null, null, null, null, tier, forMillis, false, reason, operator, request);
    }

    /** {@code set logger <logger> <level> for|sticky [--keep-handlers]}. */
    public static FleetChange setLevel(String logger, String level, Setting.Tier tier, Long forMillis,
            boolean keepHandlers, String reason, String operator, String request) {
        return new FleetChange(Kind.SET_LEVEL, logger, level, null, null, null, false, false, null, false, null, false,
                null, null, null, null, null, null, tier, forMillis, false, reason, operator, request, null,
                keepHandlers);
    }

    /** {@code set logger} with every option: several loggers (a pattern's matches), {@code --force}. */
    public static FleetChange setLevels(List<String> loggers, String level, Setting.Tier tier, Long forMillis,
            boolean keepHandlers, boolean force, String reason, String operator, String request) {
        boolean one = loggers.size() == 1;
        return new FleetChange(Kind.SET_LEVEL, one ? loggers.get(0) : null, level, null, null, null, false, false,
                null, false, null, false, null, null, null, null, null, null, tier, forMillis, false, reason, operator,
                request, null, keepHandlers, force, one ? null : loggers, null);
    }

    /** {@code reset logger} on several loggers: a pattern's matches among the fleet's settings (M7). */
    public static FleetChange resetLoggers(List<String> loggers, boolean includeSticky, String operator,
            String request) {
        boolean one = loggers.size() == 1;
        return new FleetChange(Kind.RESET_LOGGER, one ? loggers.get(0) : null, null, null, null, null, false, false,
                null, false, null, false, null, null, null, null, null, null, null, null, includeSticky, null,
                operator, request, null, false, false, one ? null : loggers, null);
    }

    /** {@code set default-handler <name>...}. */
    public static FleetChange setDefaultHandlers(List<String> handlers, String operator, String request) {
        return new FleetChange(Kind.SET_DEFAULT_HANDLERS, null, null, null, null, null, false, false, null, false,
                null, false, null, null, null, null, null, null, null, null, false, null, operator, request, null,
                false, false, null, handlers);
    }

    /** {@code reset default-handler}. */
    public static FleetChange resetDefaultHandlers(String operator, String request) {
        return new FleetChange(Kind.RESET_DEFAULT_HANDLERS, null, null, null, null, null, false, false, null, false,
                null, false, null, null, null, null, null, null, null, null, false, null, operator, request, null,
                false, false, null, null);
    }

    /** {@code enable storms} or {@code disable storms}, {@code for} or {@code sticky} (M11). */
    public static FleetChange storms(boolean enable, Setting.Tier tier, Long forMillis, String reason,
            String operator, String request) {
        return new FleetChange(enable ? Kind.ENABLE_STORMS : Kind.DISABLE_STORMS, null, null, null, null, null, false,
                false, null, false, null, false, null, null, null, null, null, null, tier, forMillis, false, reason,
                operator, request);
    }

    /** {@code set handler <name> <level>|AUTO for|sticky}. */
    public static FleetChange setHandler(String handler, String level, Setting.Tier tier, Long forMillis,
            String reason, String operator, String request) {
        return new FleetChange(Kind.SET_HANDLER, null, level, null, null, null, false, false, null, false, null, false,
                null, null, null, null, null, null, tier, forMillis, false, reason, operator, request, handler, false);
    }

    /** {@code reset handler <name>}. */
    public static FleetChange resetHandler(String handler, boolean includeSticky, String operator, String request) {
        return new FleetChange(Kind.RESET_HANDLER, null, null, null, null, null, false, false, null, false, null,
                false, null, null, null, null, null, null, null, null, includeSticky, null, operator, request, handler,
                false);
    }

    /** {@code reset logger <logger>}: its level and the rules on it. */
    public static FleetChange resetLogger(String logger, boolean includeSticky, String operator, String request) {
        return new FleetChange(Kind.RESET_LOGGER, logger, null, null, null, null, false, false, null, false, null,
                false, null, null, null, null, null, null, null, null, includeSticky, null, operator, request);
    }

    /** {@code reset loggers}: every level, {@code reset rules}: every rule, or {@code reset handlers}. */
    public static FleetChange resetAll(Kind kind, boolean includeSticky, String operator, String request) {
        if (kind != Kind.RESET_LOGGERS && kind != Kind.RESET_RULES && kind != Kind.RESET_HANDLERS) {
            throw new IllegalArgumentException(kind.toString());
        }
        return new FleetChange(kind, null, null, null, null, null, false, false, null, false, null, false, null, null,
                null, null, null, null, null, null, includeSticky, null, operator, request);
    }

    /** {@code reset rule <id>}. */
    public static FleetChange resetRule(String ruleId, boolean includeSticky, String operator, String request) {
        return new FleetChange(Kind.RESET_RULE, null, null, ruleId, null, null, false, false, null, false, null, false,
                null, null, null, null, null, null, null, null, includeSticky, null, operator, request);
    }

    /** The wire form: only the members given. */
    public Map<String, Object> toJson() {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("kind", kind.wire());
        Setting.putIfPresent(json, "logger", logger);
        Setting.putIfPresent(json, "level", level);
        Setting.putIfPresent(json, "ruleId", ruleId);
        if (rule != null) {
            json.put("rule", rule.wire());
        }
        Setting.putIfPresent(json, "message", message);
        flag(json, "ignoreCase", ignoreCase);
        flag(json, "clearMessage", clearMessage);
        Setting.putIfPresent(json, "throwable", throwable);
        flag(json, "clearThrowable", clearThrowable);
        Setting.putIfPresent(json, "throwableMessage", throwableMessage);
        flag(json, "clearThrowableMessage", clearThrowableMessage);
        Setting.putIfPresent(json, "anyCause", anyCause);
        Setting.putIfPresent(json, "below", below);
        Setting.putIfPresent(json, "sampleFull", sampleFull);
        Setting.putIfPresent(json, "sampleEveryMillis", sampleEveryMillis);
        Setting.putIfPresent(json, "frames", frames == null ? null : (long) frames);
        Setting.putIfPresent(json, "collapseCauses", collapseCauses);
        if (tier != null) {
            json.put("tier", tier.wire());
        }
        Setting.putIfPresent(json, "forMillis", forMillis);
        flag(json, "includeSticky", includeSticky);
        Setting.putIfPresent(json, "handler", handler);
        flag(json, "keepHandlers", keepHandlers);
        flag(json, "force", force);
        if (loggers != null) {
            json.put("loggers", new java.util.ArrayList<Object>(loggers));
        }
        if (handlers != null) {
            json.put("handlers", new java.util.ArrayList<Object>(handlers));
        }
        Setting.putIfPresent(json, "reason", reason);
        json.put("operator", operator);
        json.put("request", request);
        return json;
    }

    private static void flag(Map<String, Object> json, String key, boolean value) {
        if (value) {
            json.put(key, true);
        }
    }

    /** Reads the wire form. */
    public static FleetChange read(Map<String, Object> json) {
        String kindName = Json.string(json, "kind");
        Kind kind = null;
        for (Kind candidate : Kind.values()) {
            if (candidate.wire().equals(kindName)) {
                kind = candidate;
            }
        }
        if (kind == null) {
            throw new JsonException("'" + kindName + "' is not a change");
        }
        String rule = Json.stringOr(json, "rule", null);
        String tier = Json.stringOr(json, "tier", null);
        Long frames = Json.numberOrNull(json, "frames");
        if (frames != null && frames > Integer.MAX_VALUE) {
            throw new JsonException("frames is out of range");
        }
        return new FleetChange(kind, Json.stringOr(json, "logger", null), Json.stringOr(json, "level", null),
                Json.stringOr(json, "ruleId", null),
                rule == null ? null : Setting.enumValue(Setting.Kind.class, rule, "rule"),
                Json.stringOr(json, "message", null), Json.boolOr(json, "ignoreCase", false),
                Json.boolOr(json, "clearMessage", false), Json.stringOr(json, "throwable", null),
                Json.boolOr(json, "clearThrowable", false), Json.stringOr(json, "throwableMessage", null),
                Json.boolOr(json, "clearThrowableMessage", false), optionalBool(json, "anyCause"),
                Json.stringOr(json, "below", null), optionalBool(json, "sampleFull"),
                Json.numberOrNull(json, "sampleEveryMillis"), frames == null ? null : frames.intValue(),
                optionalBool(json, "collapseCauses"),
                tier == null ? null : Setting.enumValue(Setting.Tier.class, tier, "tier"),
                Json.numberOrNull(json, "forMillis"), Json.boolOr(json, "includeSticky", false),
                Json.stringOr(json, "reason", null), Json.string(json, "operator"), Json.string(json, "request"),
                Json.stringOr(json, "handler", null), Json.boolOr(json, "keepHandlers", false),
                Json.boolOr(json, "force", false), names(json, "loggers"), names(json, "handlers"));
    }

    private static List<String> names(Map<String, Object> json, String key) {
        if (!json.containsKey(key)) {
            return null;
        }
        List<String> names = new java.util.ArrayList<>();
        for (Object name : Json.list(json, key)) {
            if (!(name instanceof String text)) {
                throw new JsonException("each of " + key + " must be text");
            }
            names.add(text);
        }
        return names;
    }

    private static Boolean optionalBool(Map<String, Object> json, String key) {
        return json.get(key) == null ? null : Json.bool(json, key);
    }
}
