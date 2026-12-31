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

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Function;

/** {@code --target} for a guided command: its choices come from each instance's {@code logctl … --json}. */
final class TargetMode extends Mode implements AutoCloseable {

    /** Runs one confirmed command line on the target's instances. */
    @FunctionalInterface
    interface Runner {
        int run(String[] argv);
    }

    private final FanOutRequest request;
    private final FanOutPlatform.Listing listing;
    private final Runner runner;
    private final PrintStream notes;
    private final ExecutorService pool;
    private final List<TargetAgent> agents = new ArrayList<>();
    private final Instances instances;
    private boolean saidReading;

    TargetMode(FanOutRequest request, FanOutPlatform.Listing listing, FanOutPlatform platform, PrintStream notes,
            Runner runner) {
        this.request = request;
        this.listing = listing;
        this.runner = runner;
        this.notes = notes;
        ThreadFactory daemons = task -> {
            Thread thread = new Thread(task, "logctl-fan-out-read");
            thread.setDaemon(true);
            return thread;
        };
        // --parallel limits what runs on the instances at once; waiting for an answer takes no place of its own
        this.pool = Executors.newFixedThreadPool(request.parallel(), daemons);
        List<Instances.One> each = new ArrayList<>();
        for (String name : listing.instances()) {
            TargetAgent agent = new TargetAgent(args -> FanOut.runSafely(platform, request, name, args), pool);
            agents.add(agent);
            each.add(new Instances.One(name, agent::agent));
        }
        this.instances = new Instances(each, "instance", notes, each.size());
    }

    private void sayReading() {
        if (!saidReading) {
            saidReading = true;
            int n = listing.instances().size();
            notes.println("Reading from " + n + (n == 1 ? " instance…" : " instances…"));
        }
    }

    @Override
    void readAhead(String... nouns) {
        sayReading();
        agents.forEach(agent -> agent.readAhead(nouns));
    }

    @Override
    LevelControlMXBean agent() {
        sayReading();
        return instances.combined();
    }

    @Override
    <T> List<T> each(Function<LevelControlMXBean, T> read) {
        return instances.each(read);
    }

    @Override
    <T> Map<String, T> changes(Function<LevelControlMXBean, T> read) {
        sayReading();
        return instances.byName(read);
    }

    @Override
    List<String> exactly(List<String> names) {
        return names.size() == listing.instances().size() ? null : names;
    }

    @Override
    String describe(LoggerInfoData row, Function<LoggerInfoData, String> detail) {
        return instances.describe(row, detail);
    }

    @Override
    String describe(HandlerInfoData row, Function<HandlerInfoData, String> detail) {
        return instances.describe(row, detail);
    }

    @Override
    List<String> onlyWith(List<String> handlers) {
        return instances.onlyWith(handlers);
    }

    @Override
    List<String> options(Line line) {
        List<String> options = new ArrayList<>(request.modeOptions());
        List<String> only = line.instances() != null ? line.instances()
                : request.instances().isEmpty() ? null
                : listing.instances(); // already cut down to --instance, with the names in full
        if (only != null) {
            options.add("--instance");
            options.add(String.join(",", only));
        }
        return options;
    }

    @Override
    String applyQuestion(List<Line> lines) {
        Set<String> affected = new LinkedHashSet<>();
        lines.forEach(line -> affected.addAll(line.instances() != null ? line.instances() : listing.instances()));
        return "Apply to " + affected.size() + (affected.size() == 1 ? " instance?" : " instances?");
    }

    @Override
    int run(List<Line> lines, PrintStream out, PrintStream err) {
        int exitCode = CliError.OK;
        for (Line line : lines) {
            if (lines.size() > 1) {
                out.println();
                out.println(text(line));
            }
            List<String> argv = new ArrayList<>(options(line));
            argv.addAll(line.args());
            int code;
            try {
                code = runner.run(argv.toArray(String[]::new));
            } catch (CliError e) {
                err.println(e.getMessage());
                code = e.exitCode();
            }
            if (exitCode == CliError.OK) {
                exitCode = code;
            }
        }
        return exitCode;
    }

    @Override
    public void close() {
        instances.close();
        pool.shutdownNow();
    }
}
