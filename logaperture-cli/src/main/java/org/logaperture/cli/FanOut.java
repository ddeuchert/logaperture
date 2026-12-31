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

import java.io.InputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Runs one {@code logctl} command on every instance of a target and merges what they say
 * (doc/specs/exec-fan-out.md). {@link Main} hands it any command line with {@code --target}.
 */
final class FanOut {

    /**
     * One instance's result, as the merged output shows it.
     *
     * @param instance the instance's name, as the platform lists it
     * @param exitCode the node-side {@code logctl}'s exit code, or {@code null} when it never answered
     * @param result   the node-side {@code --json} reply, unchanged, when it succeeded with {@code --json}; else
     *                 {@code null}
     * @param error    why it failed, or {@code null}
     * @param reply    what the instance printed, for the text output
     */
    record Outcome(String instance, Integer exitCode, String result, String error, FanOutPlatform.Reply reply) {

        boolean succeeded() {
            return error == null && exitCode != null && exitCode == 0;
        }
    }

    private FanOut() {
    }

    /** Builds the platform a target names, over the tool runner. */
    static Function<String, FanOutPlatform> platforms(ProcessRunner runner) {
        return platform -> switch (platform) {
            case FanOutTarget.KUBERNETES -> new KubernetesPlatform(runner);
            case FanOutTarget.APP_SERVICE -> new AppServicePlatform(runner);
            default -> throw new IllegalArgumentException(platform);
        };
    }

    /** As {@link #run(String[], PrintStream, PrintStream, InputStream, boolean, Function)} with the real tools. */
    static int run(String[] args, PrintStream out, PrintStream err, InputStream in, boolean interactive) {
        ProcessRunner runner = ProcessRunner.REAL;
        StopOnInterrupt stop = new StopOnInterrupt(runner);
        Runtime.getRuntime().addShutdownHook(stop.hook);
        try {
            return run(args, out, err, in, interactive, platforms(runner), stop::instancesStarted);
        } finally {
            stop.finished();
        }
    }

    static int run(String[] args, PrintStream out, PrintStream err, InputStream in, boolean interactive,
            Function<String, FanOutPlatform> platforms) {
        return run(args, out, err, in, interactive, platforms, () -> { });
    }

    /** @param instancesStarting called just before the instances start, once nothing more is asked */
    static int run(String[] args, PrintStream out, PrintStream err, InputStream in, boolean interactive,
            Function<String, FanOutPlatform> platforms, Runnable instancesStarting) {
        try {
            FanOutRequest request = FanOutRequest.parse(args, interactive);
            boolean mayAsk = interactive && !request.json();
            if (request.kind() == FanOutRequest.Kind.CHANGES && !request.yes() && !mayAsk) {
                throw new CliError(CliError.USAGE, "logctl: a change with --target needs --yes "
                        + (request.json() ? "with --json" : "when there is no terminal to ask on") + ". Nothing ran.");
            }
            FanOutPlatform platform = platforms.apply(request.target().platform());
            FanOutPlatform.Listing listing = chosen(platform.list(request.target()), request);
            if (listing.instances().isEmpty()) {
                throw new CliError(CliError.NO_TARGET, "logctl: " + request.target().text()
                        + " has no running instance to run on." + skippedNote(listing.skipped()) + " Nothing ran.");
            }
            if (request.guided() != null) {
                return guided(request, listing, platform, out, err, in, instancesStarting);
            }
            boolean confirmed = request.yes();
            if (request.kind() == FanOutRequest.Kind.CHANGES && !confirmed) {
                if (!confirm(request, listing, new Prompter(in, err))) {
                    err.println("Not applied.");
                    return CliError.OK;
                }
                confirmed = true;
            }
            return runConfirmed(request, listing, platform, confirmed, out, instancesStarting);
        } catch (CliError e) {
            err.println(e.getMessage());
            return e.exitCode();
        } catch (Prompter.Cancelled e) {
            err.println("Not applied.");
            return CliError.OK;
        } catch (RuntimeException e) {
            // as on one JVM: an invalid pattern, say, is a usage error of one line
            Main.Failure failure = Main.failureOf(e);
            err.println(failure.message());
            return failure.exitCode();
        }
    }

    /** Asks for the missing parts here, reading the choices from the instances, then runs what was confirmed. */
    private static int guided(FanOutRequest request, FanOutPlatform.Listing listing, FanOutPlatform platform,
            PrintStream out, PrintStream err, InputStream in, Runnable instancesStarting) {
        if (request.kind() == FanOutRequest.Kind.CHANGES) {
            printInstances(request, listing, out);
        }
        TargetMode.Runner runner = argv -> {
            FanOutRequest complete = FanOutRequest.parse(argv);
            return runConfirmed(complete, chosen(listing, complete), platform,
                    complete.kind() == FanOutRequest.Kind.CHANGES, out, instancesStarting);
        };
        try (TargetMode mode = new TargetMode(request, listing, platform, out, runner)) {
            return request.guided().run(mode, out, err, in);
        }
    }

    private static int runConfirmed(FanOutRequest request, FanOutPlatform.Listing listing, FanOutPlatform platform,
            boolean confirmed, PrintStream out, Runnable instancesStarting) {
        String operator = request.takesReason() ? platform.operator() : null;
        List<String> nodeArgs = request.nodeArgs(confirmed, operator);
        instancesStarting.run();
        int exitCode = runAll(request, listing, platform, nodeArgs, out);
        if (request.setLogger() != null && (exitCode == CliError.OK || exitCode == CliError.MIXED)) {
            RecentLoggers.record(request.setLogger());
        }
        if (exitCode == CliError.OK || exitCode == CliError.MIXED) { // remember-last-level.md M3
            request.recordLastLevel();
        }
        return exitCode;
    }

    /**
     * The listing cut down to {@code --instance}; an unknown name is a usage error before anything runs. An App Service
     * instance id can be cut to its first characters, when one instance has them (doc/specs/instance-identity.md I11).
     */
    static FanOutPlatform.Listing chosen(FanOutPlatform.Listing listing, FanOutRequest request) {
        if (request.instances().isEmpty()) {
            return listing;
        }
        List<String> all = new ArrayList<>(listing.instances());
        listing.skipped().forEach(skipped -> all.add(skipped.instance()));
        Set<String> wanted = new HashSet<>();
        List<String> unknown = new ArrayList<>();
        for (String name : request.instances()) {
            List<String> matches = matches(name, all, request.target());
            if (matches.size() > 1) {
                throw new CliError(CliError.USAGE, "logctl: " + name + " matches " + matches.size() + " instances of "
                        + request.target().text() + ": " + String.join(", ", matches)
                        + ". Give more of the id. Nothing ran.");
            }
            if (matches.isEmpty()) {
                unknown.add(name);
            }
            wanted.addAll(matches);
        }
        if (!unknown.isEmpty()) {
            Collections.sort(unknown);
            throw new CliError(CliError.USAGE, "logctl: " + request.target().text() + " has no instance named "
                    + String.join(", ", unknown) + ". Its instances: "
                    + (all.isEmpty() ? "none" : String.join(", ", all)) + ". Nothing ran.");
        }
        return new FanOutPlatform.Listing(
                listing.instances().stream().filter(wanted::contains).toList(),
                listing.skipped().stream().filter(skipped -> wanted.contains(skipped.instance())).toList());
    }

    /** The instance of that name, else, on App Service, those whose id starts with it. */
    private static List<String> matches(String name, List<String> all, FanOutTarget target) {
        if (all.contains(name)) {
            return List.of(name);
        }
        if (!target.platform().equals(FanOutTarget.APP_SERVICE)) {
            return List.of();
        }
        return all.stream().filter(id -> id.startsWith(name)).toList();
    }

    private static boolean confirm(FanOutRequest request, FanOutPlatform.Listing listing, Prompter prompter) {
        printInstances(request, listing, prompter.out());
        int n = listing.instances().size();
        return prompter.askYesNo("", "Run '" + request.commandText() + "' on " + n + (n == 1 ? " instance" : " instances")
                + " of " + request.target().name() + "?", false);
    }

    private static void printInstances(FanOutRequest request, FanOutPlatform.Listing listing, PrintStream to) {
        to.println("Instances of " + request.target().text() + ":");
        listing.instances().forEach(instance -> to.println("  " + instance));
        if (!listing.skipped().isEmpty()) {
            to.println("Skipped:");
            listing.skipped().forEach(skipped -> to.println("  " + skipped.instance() + " (" + skipped.reason() + ")"));
        }
    }

    private static int runAll(FanOutRequest request, FanOutPlatform.Listing listing, FanOutPlatform platform,
            List<String> nodeArgs, PrintStream out) {
        ThreadFactory daemons = task -> {
            Thread thread = new Thread(task, "logctl-fan-out");
            thread.setDaemon(true);
            return thread;
        };
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(request.parallel(), listing.instances().size()),
                daemons);
        List<CompletableFuture<Outcome>> pending = new ArrayList<>();
        try {
            for (String instance : listing.instances()) {
                Supplier<Outcome> runOne = () -> outcome(request, instance,
                        runSafely(platform, request, instance, nodeArgs));
                pending.add(CompletableFuture.supplyAsync(runOne, pool));
            }
            List<Outcome> outcomes = new ArrayList<>();
            for (CompletableFuture<Outcome> next : pending) {
                Outcome outcome = next.join();
                outcomes.add(outcome);
                if (!request.json()) {
                    printText(outcome, out); // in the platform's order, as each one and those before it finish
                }
            }
            int succeeded = (int) outcomes.stream().filter(Outcome::succeeded).count();
            int failed = outcomes.size() - succeeded;
            if (request.json()) {
                out.println(Json.fanOut(request.target().text(), outcomes, listing.skipped(), succeeded, failed));
            } else {
                printSummary(outcomes.size(), succeeded, failed, listing.skipped(), out);
            }
            out.flush();
            return exitCode(outcomes);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * One instance's run, where anything it throws (a temporary file that can't be written, an I/O error) is that
     * instance's failure, so the others' results are still shown.
     */
    static FanOutPlatform.Reply runSafely(FanOutPlatform platform, FanOutRequest request, String instance,
            List<String> nodeArgs) {
        try {
            return platform.run(request.target(), instance, request, nodeArgs);
        } catch (RuntimeException e) {
            return FanOutPlatform.Reply.failed("logctl: " + (e.getMessage() != null ? e.getMessage()
                    : e.getClass().getSimpleName()));
        }
    }

    /** Turns a platform's reply into what the merged output shows. */
    static Outcome outcome(FanOutRequest request, String instance, FanOutPlatform.Reply reply) {
        return outcome(request.json(), instance, reply);
    }

    /** As above, for a command run with {@code --json} or without (a fleet read's nodes too, hub.md slice 4). */
    static Outcome outcome(boolean json, String instance, FanOutPlatform.Reply reply) {
        if (reply.exitCode() == null) {
            return new Outcome(instance, null, null, reply.error(), reply);
        }
        if (reply.exitCode() != 0) {
            String message = reply.stderr().strip();
            return new Outcome(instance, reply.exitCode(), null,
                    message.isEmpty() ? "exit " + reply.exitCode() + ", with no message." : message, reply);
        }
        if (json) {
            if (!JsonCheck.isOneValue(reply.stdout())) {
                return new Outcome(instance, null, null, "the reply wasn't JSON: " + reply.stdout().strip(), reply);
            }
            return new Outcome(instance, 0, reply.stdout(), null, reply);
        }
        return new Outcome(instance, 0, null, null, reply);
    }

    /**
     * {@code 0} when every instance succeeded; the instances' code when every one failed with the same code; else
     * {@code 7} (E9). An instance that never answered has no code, so it counts as a code of its own.
     */
    static int exitCode(List<Outcome> outcomes) {
        if (outcomes.stream().allMatch(Outcome::succeeded)) {
            return CliError.OK;
        }
        if (outcomes.stream().noneMatch(Outcome::succeeded)) {
            Integer first = outcomes.get(0).exitCode();
            if (first != null && outcomes.stream().allMatch(o -> first.equals(o.exitCode()))) {
                return first;
            }
        }
        return CliError.MIXED;
    }

    static void printText(Outcome outcome, PrintStream out) {
        out.println("=== " + outcome.instance() + " ===");
        FanOutPlatform.Reply reply = outcome.reply();
        String stdout = reply.stdout();
        if (!stdout.isEmpty()) {
            out.print(stdout.endsWith("\n") ? stdout : stdout + "\n");
        }
        if (outcome.succeeded()) {
            if (!reply.stderr().isBlank()) {
                out.println(reply.stderr().strip());
            }
        } else if (outcome.exitCode() != null) {
            out.println("FAILED (exit " + outcome.exitCode() + "): " + outcome.error());
        } else {
            out.println("FAILED: " + outcome.error());
        }
        out.println();
        out.flush();
    }

    private static void printSummary(int ran, int succeeded, int failed, List<FanOutPlatform.Skipped> skipped,
            PrintStream out) {
        for (FanOutPlatform.Skipped row : skipped) {
            out.println("Skipped " + row.instance() + " (" + row.reason() + ").");
        }
        out.println(succeeded + " of " + ran + (ran == 1 ? " instance" : " instances") + " done"
                + (failed == 0 ? "." : ", " + failed + " failed."));
    }

    private static String skippedNote(List<FanOutPlatform.Skipped> skipped) {
        if (skipped.isEmpty()) {
            return "";
        }
        List<String> rows = skipped.stream().map(row -> row.instance() + " (" + row.reason() + ")").toList();
        return " Skipped: " + String.join(", ", rows) + ".";
    }

    /**
     * Ctrl-C: stops every tool still running and starts no more; once the instances have started, gives {@link
     * #run} a moment to print what finished. Before that (listing, the question) there is nothing to print, so the
     * process exits at once.
     */
    private static final class StopOnInterrupt {
        private final Thread hook;
        private final CompletableFuture<Void> done = new CompletableFuture<>();
        private volatile boolean started;

        StopOnInterrupt(ProcessRunner runner) {
            Runnable stopAndWait = () -> {
                runner.stopAll();
                if (!started) {
                    return;
                }
                try {
                    done.get(10, java.util.concurrent.TimeUnit.SECONDS);
                } catch (Exception gaveUp) {
                    // exit anyway
                }
            };
            hook = new Thread(stopAndWait, "logctl-fan-out-stop");
        }

        void instancesStarted() {
            started = true;
        }

        void finished() {
            done.complete(null);
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException alreadyShuttingDown) {
                // the hook is running: it waits on done
            }
        }
    }
}
