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
import org.logaperture.core.NameFilter;

import java.io.PrintStream;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Several instances read as one, for a guided command's choices (doc/specs/guided-commands-every-mode.md P1 to P3):
 * every instance is asked at once, the answers are combined, and one that doesn't answer is named and left out.
 */
final class Instances implements AutoCloseable {

    /** An instance, and how to reach its agent for one read. */
    record One(String name, Supplier<LevelControlMXBean> agent) {
    }

    /** A read an instance didn't answer. */
    static final class Unanswered extends RuntimeException {
        private final Integer exitCode;

        /** @param exitCode the code its own {@code logctl} gave, or {@code null} when it never answered */
        Unanswered(String message, Integer exitCode) {
            super(message);
            this.exitCode = exitCode;
        }
    }

    /** No instance answered, so there is nothing to choose from. */
    static final class NoneAnswered extends CliError {
        NoneAnswered(int exitCode, String message) {
            super(exitCode, message);
        }
    }

    /** Nothing could be listed because this search matches more than an instance may send: a narrower one works. */
    static final class TooMany extends CliError {
        TooMany() {
            super(CliError.UNEXPECTED, "That matches too many loggers to list.");
        }
    }

    private record Answer<T>(One instance, T value, RuntimeException failure) {
    }

    private final int total;
    private final String noun;
    private final PrintStream notes;
    private final ExecutorService pool;
    private final LevelControlMXBean combined;
    private List<One> answering;
    /** Why each one left out didn't answer, by name. */
    private final Map<String, RuntimeException> unanswered = new LinkedHashMap<>();
    /** What each instance said about each logger and handler listed so far: name, then instance. */
    private final Map<String, Map<String, LoggerInfoData>> loggers = new LinkedHashMap<>();
    private final Map<String, Map<String, HandlerInfoData>> handlers = new LinkedHashMap<>();

    /**
     * @param noun  what they are called: {@code node} or {@code instance}
     * @param notes where an instance that doesn't answer is named
     * @param atOnce how many are asked at a time
     */
    Instances(List<One> instances, String noun, PrintStream notes, int atOnce) {
        this.total = instances.size();
        this.noun = noun;
        this.notes = notes;
        this.answering = List.copyOf(instances);
        ThreadFactory daemons = task -> {
            Thread thread = new Thread(task, "logctl-choices");
            thread.setDaemon(true);
            return thread;
        };
        this.pool = Executors.newFixedThreadPool(Math.max(1, Math.min(atOnce, total)), daemons);
        InvocationHandler reads = (proxy, method, args) -> switch (method.getName()) {
            case "listLoggers" -> listLoggers((String) args[0]);
            case "listHandlers" -> listHandlers();
            case "toString" -> total + " " + noun + "s";
            default -> throw new UnsupportedOperationException(method.getName() + " on several instances");
        };
        this.combined = (LevelControlMXBean) Proxy.newProxyInstance(Instances.class.getClassLoader(),
                new Class<?>[] {LevelControlMXBean.class}, reads);
    }

    /** Every instance's loggers and handlers, each once. Anything else isn't a choice, and is refused. */
    LevelControlMXBean combined() {
        return combined;
    }

    /** {@code read} on each instance that answers, for a detail worth having but not worth losing an instance over. */
    <T> List<T> each(Function<LevelControlMXBean, T> read) {
        return ask(read).stream().filter(answer -> answer.failure() == null).map(Answer::value).toList();
    }

    /** {@code read} on each instance, by its name. One that doesn't answer is named once and left out. */
    <T> Map<String, T> byName(Function<LevelControlMXBean, T> read) {
        Map<String, T> answers = new LinkedHashMap<>();
        askFor(read).forEach(answer -> answers.put(answer.instance().name(), answer.value()));
        return answers;
    }

    private List<LoggerInfoData> listLoggers(String filter) {
        NameFilter.compile(filter); // an invalid pattern is the operator's mistake, not an instance's failure
        Map<String, LoggerInfoData> byName = new LinkedHashMap<>();
        for (Answer<List<LoggerInfoData>> answer : askFor(agent -> agent.listLoggers(filter))) {
            Set<String> seen = new LinkedHashSet<>();
            for (LoggerInfoData row : answer.value()) {
                if (seen.add(row.getName())) { // once per instance, however many logging contexts have it
                    loggers.computeIfAbsent(row.getName(), name -> new LinkedHashMap<>())
                            .put(answer.instance().name(), row);
                    byName.putIfAbsent(row.getName(), row);
                }
            }
        }
        return new ArrayList<>(byName.values());
    }

    private List<HandlerInfoData> listHandlers() {
        Map<String, HandlerInfoData> byRef = new LinkedHashMap<>();
        for (Answer<List<HandlerInfoData>> answer : askFor(LevelControlMXBean::listHandlers)) {
            for (HandlerInfoData row : answer.value()) {
                handlers.computeIfAbsent(row.getRef(), ref -> new LinkedHashMap<>())
                        .putIfAbsent(answer.instance().name(), row);
                byRef.putIfAbsent(row.getRef(), row);
            }
        }
        return new ArrayList<>(byRef.values());
    }

    /** {@code detail} on each instance that has the logger: once when they agree, else with how many say each (P2). */
    String describe(LoggerInfoData row, Function<LoggerInfoData, String> detail) {
        return summary(loggers.getOrDefault(row.getName(), Map.of("", row)).values().stream().map(detail).toList());
    }

    /** As for a logger, with {@code on 1 of 2} when not every instance has the handler. */
    String describe(HandlerInfoData row, Function<HandlerInfoData, String> detail) {
        Collection<HandlerInfoData> rows = handlers.getOrDefault(row.getRef(), Map.of("", row)).values();
        String text = summary(rows.stream().map(detail).toList());
        return rows.size() < answering.size() ? text + (text.isEmpty() ? "" : ", ") + "on " + rows.size() + " of "
                + answering.size() : text;
    }

    /** The instances that have every one of {@code refs}, or {@code null} when all that answered do. */
    List<String> onlyWith(List<String> refs) {
        List<String> names = new ArrayList<>();
        for (One one : answering) {
            if (refs.stream().allMatch(ref -> handlers.getOrDefault(ref, Map.of()).containsKey(one.name()))) {
                names.add(one.name());
            }
        }
        return names.size() == answering.size() ? null : names;
    }

    /** One text when all are the same, else each with its count, the most common first. */
    static String summary(List<String> texts) {
        return summary(texts, Function.identity());
    }

    /** As above; texts with the same {@code key} count as the same, shown as the first of them. */
    static String summary(List<String> texts, Function<String, String> key) {
        Map<String, String> shown = new LinkedHashMap<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String text : texts) {
            counts.merge(shown.computeIfAbsent(key.apply(text), unseen -> text), 1, Integer::sum);
        }
        if (counts.size() == 1) {
            return texts.get(0);
        }
        return counts.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue())
                .map(entry -> entry.getKey() + " on " + entry.getValue())
                .collect(java.util.stream.Collectors.joining("; "));
    }

    /**
     * {@code read} on each instance still answering, for a list to choose from. One that fails is named once and left
     * out from then on; one whose answer was only too large is asked again by the next, narrower search.
     *
     * @throws NoneAnswered when none does
     * @throws TooMany when the search was too wide for every one that did
     */
    private <T> List<Answer<T>> askFor(Function<LevelControlMXBean, T> read) {
        List<Answer<T>> answers = ask(read);
        List<Answer<T>> good = answers.stream().filter(answer -> answer.failure() == null).toList();
        List<String> tooLarge = answers.stream().filter(answer -> answer.failure() instanceof HubNodeControl.TooLarge)
                .map(answer -> answer.instance().name()).toList();
        if (good.size() + tooLarge.size() < answers.size() || answers.isEmpty()) {
            List<One> left = new ArrayList<>();
            for (Answer<T> answer : answers) {
                if (answer.failure() == null || answer.failure() instanceof HubNodeControl.TooLarge) {
                    left.add(answer.instance());
                } else {
                    unanswered.put(answer.instance().name(), answer.failure());
                }
            }
            answering = List.copyOf(left);
            if (left.isEmpty()) {
                throw noneAnswered();
            }
            List<String> why = unanswered.entrySet().stream()
                    .map(entry -> entry.getKey() + ": " + reason(entry.getValue())).toList();
            notes.println(unanswered.size() + " of " + total + " " + noun + "s didn't answer ("
                    + String.join("; ", why) + "). The list is from the other " + answering.size() + ".");
        }
        if (!tooLarge.isEmpty()) {
            if (good.isEmpty()) {
                throw new TooMany();
            }
            notes.println("Too many loggers match to list those of " + String.join(", ", tooLarge)
                    + ": a narrower name shows them too.");
        }
        return good;
    }

    private <T> List<Answer<T>> ask(Function<LevelControlMXBean, T> read) {
        List<CompletableFuture<Answer<T>>> pending = new ArrayList<>();
        for (One one : answering) {
            Supplier<Answer<T>> askOne = () -> {
                try {
                    return new Answer<>(one, read.apply(one.agent().get()), null);
                } catch (RuntimeException e) {
                    return new Answer<>(one, null, e);
                }
            };
            pending.add(CompletableFuture.supplyAsync(askOne, pool));
        }
        return pending.stream().map(CompletableFuture::join).toList();
    }

    private NoneAnswered noneAnswered() {
        if (total == 0) {
            return new NoneAnswered(CliError.NO_JVM, "No " + noun + " is connected.");
        }
        StringBuilder message = new StringBuilder(total == 1 ? "The " + noun + " didn't answer:"
                : "None of the " + total + " " + noun + "s answered:");
        unanswered.forEach((name, why) -> message.append("\n  ").append(name).append(": ").append(reason(why)));
        List<Integer> codes = unanswered.values().stream().map(Instances::exitCode).distinct().toList();
        return new NoneAnswered(codes.size() == 1 && codes.get(0) != null ? codes.get(0) : CliError.MIXED,
                message.toString());
    }

    private static Integer exitCode(RuntimeException failure) {
        if (failure instanceof Unanswered known) {
            return known.exitCode;
        }
        return failure instanceof HubNodeControl.Unanswered ? null : (Integer) Main.failureOf(failure).exitCode();
    }

    private static String reason(RuntimeException failure) {
        String message = failure instanceof Unanswered || failure instanceof HubNodeControl.Unanswered
                || failure instanceof HubNodeControl.NotAvailable ? failure.getMessage()
                : Main.failureOf(failure).message();
        String line = message.strip().lines().findFirst().orElse("no reason given");
        return line.endsWith(".") ? line.substring(0, line.length() - 1) : line;
    }

    @Override
    public void close() {
        pool.shutdownNow();
    }
}
