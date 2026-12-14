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
package org.logaperture.cli;

import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.RuleData;
import org.logaperture.core.NameFilter;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * One {@code --target} instance's agent, read through its own {@code logctl … --json}. Each list is fetched once and
 * searched here, since every command on an instance is a new connection (guided-commands-every-mode.md P10). The JSON
 * output only gains fields within a major version (§11.1), so another 1.x {@code logctl} reads the same.
 */
final class TargetAgent {

    /** Room for the list of every logger a large application has. */
    private static final Json.Limits LIMITS = new Json.Limits(64 << 20, 32, 64 * 1024, 20_000_000);

    private final Function<List<String>, FanOutPlatform.Reply> logctl;
    private final Executor executor;
    private final LevelControlMXBean agent;
    private CompletableFuture<List<LoggerInfoData>> loggers;
    private CompletableFuture<List<HandlerInfoData>> handlers;
    private CompletableFuture<List<RuleData>> rules;

    /** @param logctl runs the instance's {@code logctl} with the arguments given */
    TargetAgent(Function<List<String>, FanOutPlatform.Reply> logctl, Executor executor) {
        this.logctl = logctl;
        this.executor = executor;
        InvocationHandler reads = (proxy, method, args) -> switch (method.getName()) {
            case "listLoggers" -> matching((String) args[0]);
            case "listHandlers" -> await(handlers());
            case "listRules" -> await(rules());
            default -> throw new UnsupportedOperationException(method.getName() + " through --target");
        };
        this.agent = (LevelControlMXBean) Proxy.newProxyInstance(TargetAgent.class.getClassLoader(),
                new Class<?>[] {LevelControlMXBean.class}, reads);
    }

    LevelControlMXBean agent() {
        return agent;
    }

    /** Fetches these lists at once: {@code loggers}, {@code handlers}, {@code rules}. */
    void readAhead(String... nouns) {
        for (String noun : nouns) {
            switch (noun) {
                case "loggers" -> loggers();
                case "handlers" -> handlers();
                case "rules" -> rules();
                default -> throw new IllegalArgumentException(noun);
            }
        }
    }

    private synchronized CompletableFuture<List<LoggerInfoData>> loggers() {
        if (loggers == null) {
            loggers = fetch("loggers", TargetAgent::logger, "--show-all");
        }
        return loggers;
    }

    private synchronized CompletableFuture<List<HandlerInfoData>> handlers() {
        if (handlers == null) {
            handlers = fetch("handlers", TargetAgent::handler, "--show-all");
        }
        return handlers;
    }

    private synchronized CompletableFuture<List<RuleData>> rules() {
        if (rules == null) {
            rules = fetch("rules", TargetAgent::rule);
        }
        return rules;
    }

    private <T> CompletableFuture<List<T>> fetch(String noun, Function<Map<String, Object>, T> row,
            String... options) {
        List<String> command = new ArrayList<>(List.of("list", noun, "--json"));
        command.addAll(List.of(options));
        Supplier<List<T>> list = () -> {
            try {
                return read(command, noun, row);
            } catch (JsonException once) {
                // A logctl before 1.1.0-alpha.2 can print a thread dump first when another runs beside it (#492).
                try {
                    return read(command, noun, row);
                } catch (JsonException e) {
                    throw new Instances.Unanswered("its list of " + noun + " can't be read: " + e.getMessage(), null);
                }
            }
        };
        return CompletableFuture.supplyAsync(list, executor);
    }

    private <T> List<T> read(List<String> command, String noun, Function<Map<String, Object>, T> row) {
        FanOutPlatform.Reply reply = logctl.apply(command);
        if (reply.exitCode() == null) {
            throw new Instances.Unanswered(reply.error(), null);
        }
        if (reply.exitCode() != 0) {
            throw new Instances.Unanswered(reply.stderr().isBlank() ? "exit " + reply.exitCode()
                    : reply.stderr().strip(), reply.exitCode());
        }
        return Json.list(Json.asObject(Json.parse(reply.stdout(), LIMITS), "the reply"), noun).stream()
                .map(value -> row.apply(Json.asObject(value, "a row"))).toList();
    }

    private List<LoggerInfoData> matching(String filter) {
        Predicate<String> matches = NameFilter.compile(filter);
        return await(loggers()).stream().filter(row -> matches.test(row.getName())).toList();
    }

    private static <T> T await(CompletableFuture<T> list) {
        try {
            return list.join();
        } catch (CompletionException e) {
            if (e.getCause() instanceof RuntimeException failure) {
                throw failure;
            }
            throw e;
        }
    }

    /** A row of {@code list loggers --json}, as {@code cli.Json} writes it. */
    private static LoggerInfoData logger(Map<String, Object> row) {
        return new LoggerInfoData(Json.string(row, "name"), text(row, "configuredLevel"), text(row, "effectiveLevel"),
                Json.boolOr(row, "overrideActive", false), text(row, "overrideSource"), text(row, "overrideReason"),
                text(row, "tier"), text(row, "expiresAt"), null, text(row, "vendorDefaultLevel"),
                Json.boolOr(row, "resetToNative", false), text(row, "recipe"), text(row, "forcedBy"));
    }

    /** A row of {@code list handlers --json}. */
    private static HandlerInfoData handler(Map<String, Object> row) {
        return new HandlerInfoData(Json.string(row, "ref"), text(row, "level"), Json.boolOr(row, "persistent", false),
                text(row, "targetPath"), row.get("autoFlush") instanceof Boolean flush ? flush : null,
                Json.boolOr(row, "overrideActive", false), text(row, "overrideLevel"), text(row, "overrideMode"),
                text(row, "overrideTier"), text(row, "overrideExpiresAt"), text(row, "membersSummary"),
                text(row, "context"), text(row, "vendorDefault"), Json.boolOr(row, "resetToNative", false),
                text(row, "recipe"), strings(row, "follows"), strings(row, "thenFollows"));
    }

    /** A row of {@code list rules --json}. */
    private static RuleData rule(Map<String, Object> row) {
        Long frames = Json.numberOrNull(row, "frames");
        return new RuleData(Json.string(row, "id"), Json.string(row, "loggerName"), Json.string(row, "action"),
                text(row, "levelAtMost"), text(row, "messageContains"), Json.boolOr(row, "messageIgnoreCase", false),
                text(row, "throwableType"), text(row, "throwableMessageContains"), Json.boolOr(row, "anyCause", false),
                text(row, "reason"), text(row, "tier"), text(row, "expiresAt"), text(row, "createdAt"),
                text(row, "context"), Json.number(row, "hitCount"), frames == null ? null : frames.intValue(),
                flag(row, "collapseCauses"), text(row, "origin"), Json.boolOr(row, "toNative", false),
                flag(row, "sampleFullEnabled"), Json.numberOrNull(row, "sampleFullEveryMillis"),
                Json.boolOr(row, "altered", false), text(row, "recipe"));
    }

    private static Boolean flag(Map<String, Object> row, String key) {
        return row.get(key) instanceof Boolean value ? value : null;
    }

    private static String text(Map<String, Object> row, String key) {
        return Json.stringOr(row, key, null);
    }

    private static List<String> strings(Map<String, Object> row, String key) {
        return Json.listOrEmpty(row, key).stream().map(String::valueOf).toList();
    }
}
