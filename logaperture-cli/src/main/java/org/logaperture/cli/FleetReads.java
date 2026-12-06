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

import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubNodeData;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.function.Supplier;

/**
 * {@code logctl --fleet <name> status|list|doctor|top|env [--node <name or id>]}: a read on every connected node of a
 * fleet, or on one (doc/specs/hub.md "{@code logctl} on the hub host", slice 4). The command runs here, as it would
 * against one JVM, with each node's agent reached through the hub ({@link HubNodeControl}); its output is shown one
 * section per node, as {@code --target} shows its instances (#429 E2, E13), and {@code --json} gives the same
 * {@code instances} array under {@code fleet}.
 */
final class FleetReads {

    /** Nodes read at once. */
    static final int PARALLEL = 8;

    /** One node's read, with the node's id for the JSON document. */
    record NodeOutcome(String name, String id, FanOut.Outcome outcome) {
    }

    private FleetReads() {
    }

    /**
     * @param node {@code --node}: a node's name or id, or {@code null} for every connected node
     */
    static int run(HubControlMXBean hub, String fleet, Command read, boolean json, String node, Duration limit,
            PrintStream out) {
        List<HubNodeData> connected = hub.nodes(fleet);
        List<HubNodeData> nodes = chosen(fleet, connected, node);
        Map<String, Integer> names = new HashMap<>(); // over every connected node: a shared name is shown with its id
        for (HubNodeData data : connected) {
            names.merge(data.getNode(), 1, Integer::sum);
        }
        ThreadFactory daemons = task -> {
            Thread thread = new Thread(task, "logctl-fleet-read");
            thread.setDaemon(true);
            return thread;
        };
        ExecutorService pool = Executors.newFixedThreadPool(Math.min(PARALLEL, nodes.size()), daemons);
        try {
            List<CompletableFuture<NodeOutcome>> pending = new ArrayList<>();
            for (HubNodeData data : nodes) {
                String label = names.get(data.getNode()) > 1 ? data.getNode() + " (" + data.getId() + ")"
                        : data.getNode();
                Supplier<NodeOutcome> readOne = () -> new NodeOutcome(data.getNode(), data.getId(),
                        runOne(hub, fleet, data, label, read, json, limit));
                pending.add(CompletableFuture.supplyAsync(readOne, pool));
            }
            List<NodeOutcome> outcomes = new ArrayList<>();
            for (CompletableFuture<NodeOutcome> next : pending) {
                NodeOutcome outcome = next.join();
                outcomes.add(outcome);
                if (!json) {
                    FanOut.printText(outcome.outcome(), out); // by name, as each one and those before it finish
                }
            }
            List<FanOut.Outcome> plain = outcomes.stream().map(NodeOutcome::outcome).toList();
            int succeeded = (int) plain.stream().filter(FanOut.Outcome::succeeded).count();
            int failed = plain.size() - succeeded;
            if (json) {
                out.println(Json.fleetRead(fleet, outcomes, succeeded, failed));
            } else {
                out.println(succeeded + " of " + plain.size() + (plain.size() == 1 ? " node" : " nodes") + " done"
                        + (failed == 0 ? "." : ", " + failed + " failed."));
            }
            out.flush();
            return FanOut.exitCode(plain);
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The nodes to read: every connected one, or the one {@code --node} names, by id or by name (#3).
     *
     * @throws CliError {@link CliError#NO_JVM} when none is connected; {@link CliError#USAGE} when {@code --node}
     *                  names none of them, or a name two of them share
     */
    static List<HubNodeData> chosen(String fleet, List<HubNodeData> connected, String node) {
        if (connected.isEmpty()) {
            throw new CliError(CliError.NO_JVM, "No node of fleet " + fleet + " is connected to the hub.");
        }
        if (node == null) {
            return connected;
        }
        for (HubNodeData data : connected) {
            if (data.getId().equals(node)) {
                return List.of(data);
            }
        }
        List<HubNodeData> named = connected.stream().filter(data -> data.getNode().equals(node)).toList();
        if (named.size() == 1) {
            return named;
        }
        if (named.size() > 1) {
            List<String> ids = named.stream().map(HubNodeData::getId).toList();
            throw new CliError(CliError.USAGE, "Several nodes of fleet " + fleet + " are named " + node
                    + ". Give one's id with --node: " + String.join(", ", ids) + ".");
        }
        List<String> all = connected.stream().map(HubNodeData::getNode).distinct().toList();
        throw new CliError(CliError.USAGE, "Fleet " + fleet + " has no connected node named " + node + ". "
                + "Connected: " + String.join(", ", all) + ".");
    }

    /** One node's read. Never throws: a failure is that node's outcome, so the others are still shown. */
    static FanOut.Outcome runOne(HubControlMXBean hub, String fleet, HubNodeData node, String label, Command read,
            boolean json, Duration limit) {
        if (!node.isReads()) {
            return FanOut.outcome(json, label, FanOutPlatform.Reply.failed("this node runs LogAperture "
                    + node.getAgentVersion() + ", which doesn't answer reads through the hub."));
        }
        ByteArrayOutputStream stdout = new ByteArrayOutputStream();
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        PrintStream out = new PrintStream(stdout, true, StandardCharsets.UTF_8);
        PrintStream err = new PrintStream(stderr, true, StandardCharsets.UTF_8);
        int exitCode;
        HubNodeControl control = HubNodeControl.open(hub, fleet, node.getId(), limit);
        try {
            exitCode = read.run(control.agent(), out, err, InputStream.nullInputStream(), false);
        } catch (HubNodeControl.Unanswered e) {
            return FanOut.outcome(json, label, FanOutPlatform.Reply.failed(e.getMessage()));
        } catch (Exception e) {
            Main.Failure failure = Main.failureOf(e);
            err.println(failure.message());
            exitCode = failure.exitCode();
        }
        if (control.unanswered() != null) {
            // a call the command carried on past: what it printed is missing a part
            return FanOut.outcome(json, label, FanOutPlatform.Reply.failed(control.unanswered()));
        }
        return FanOut.outcome(json, label, new FanOutPlatform.Reply(exitCode, stdout.toString(StandardCharsets.UTF_8),
                stderr.toString(StandardCharsets.UTF_8), null));
    }
}
