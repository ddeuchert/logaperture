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
import org.logaperture.hub.control.HubControlMXBean;
import org.logaperture.hub.control.HubNodeData;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** {@code --fleet} for a guided command: its choices come from the connected nodes, its changes go to the hub. */
final class FleetMode extends Mode implements AutoCloseable {

    private final HubControlMXBean hub;
    private final String fleet;
    private final List<String> options;
    private final Instances nodes;
    private final int connected;

    /** @param options {@code --fleet} and the mode's other options as given, for the printed command */
    FleetMode(HubControlMXBean hub, String fleet, List<String> options, PrintStream notes) {
        this.hub = hub;
        this.fleet = fleet;
        this.options = List.copyOf(options);
        List<HubNodeData> all = hub.nodes(fleet);
        Map<String, Integer> names = new HashMap<>();
        all.forEach(node -> names.merge(node.getNode(), 1, Integer::sum));
        List<Instances.One> each = new ArrayList<>();
        for (HubNodeData node : all) {
            String name = names.get(node.getNode()) > 1 ? node.getNode() + " (" + node.getId() + ")" : node.getNode();
            each.add(new Instances.One(name, () -> {
                if (!node.isReads()) {
                    throw new Instances.Unanswered("it runs LogAperture " + node.getAgentVersion()
                            + ", which doesn't answer reads through the hub", null);
                }
                // a new one for each read: it remembers a read that failed
                return HubNodeControl.open(hub, fleet, node.getId(), HubNodeControl.READ_LIMIT).agent();
            }));
        }
        this.connected = all.size();
        this.nodes = new Instances(each, "node", notes, FleetReads.PARALLEL);
    }

    /** How many nodes were connected when this was made. */
    int connected() {
        return connected;
    }

    /** {@code Fleet shop: 3 nodes connected.}, shown before the first question; none is said when it matters. */
    void introduce(PrintStream out) {
        if (connected > 0) {
            out.println("Fleet " + fleet + ": " + connected + (connected == 1 ? " node" : " nodes") + " connected.");
        }
    }

    @Override
    LevelControlMXBean agent() {
        return nodes.combined();
    }

    @Override
    <T> List<T> each(Function<LevelControlMXBean, T> read) {
        return nodes.each(read);
    }

    @Override
    <T> Map<String, T> changes(Function<LevelControlMXBean, T> read) {
        return Map.of("", read.apply(FleetSettings.agent(hub, fleet)));
    }

    @Override
    String describe(LoggerInfoData row, Function<LoggerInfoData, String> detail) {
        return nodes.describe(row, detail);
    }

    @Override
    String describe(HandlerInfoData row, Function<HandlerInfoData, String> detail) {
        return nodes.describe(row, detail);
    }

    @Override
    List<String> options(Line line) {
        return options;
    }

    @Override
    String applyQuestion(List<Line> lines) {
        return "Apply to fleet " + fleet + "?";
    }

    @Override
    boolean isFleet() {
        return true;
    }

    @Override
    int run(List<Line> lines, PrintStream out, PrintStream err) {
        List<String[]> commands = new ArrayList<>();
        for (Line line : lines) {
            List<String> argv = new ArrayList<>(options);
            argv.addAll(line.args());
            commands.add(argv.toArray(String[]::new));
        }
        return FleetCommand.runConfirmed(hub, fleet, commands, out, err);
    }

    @Override
    public void close() {
        nodes.close();
    }
}
