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

import com.sun.tools.attach.VirtualMachine;
import org.logaperture.hub.control.HubControl;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;

/**
 * Finds the LogAperture hub {@code logctl hub} talks to (doc/specs/hub.md C15). A hub is a JVM on this host that this
 * user can attach to and that sets {@link HubControl#VERSION_PROPERTY}. Scripts name one with {@code --hub <name>},
 * which stays the same across restarts, unlike a PID; on a terminal, with several running, {@code logctl} asks.
 */
final class HubDiscovery {

    /** One running hub. */
    record Found(long pid, String name, String version) {
    }

    /** Lists the hubs running here; a test supplies its own. */
    @FunctionalInterface
    interface Hubs {
        List<Found> find();
    }

    static final Hubs SYSTEM = () -> {
        List<Found> hubs = new ArrayList<>();
        long self = ProcessHandle.current().pid();
        for (Discovery.Listed listed : Discovery.SYSTEM_JVMS.listed()) {
            if (listed.pid() == self) {
                continue;
            }
            Found[] found = new Found[1];
            java.util.concurrent.Callable<Discovery.Probe> probeForHub = () -> {
                found[0] = probe(listed.pid());
                return Discovery.Probe.NOT_APPLICABLE;
            };
            Discovery.probeWithin(Discovery.PROBE_TIMEOUT_SECONDS, probeForHub);
            if (found[0] != null) {
                hubs.add(found[0]);
            }
        }
        hubs.sort(Comparator.comparing(Found::name, String.CASE_INSENSITIVE_ORDER));
        return hubs;
    };

    private HubDiscovery() {
    }

    private static Found probe(long pid) {
        VirtualMachine vm = null;
        try {
            SharedStorageAttach.beforeAttach(pid);
            vm = VirtualMachine.attach(Long.toString(pid));
            Properties properties = vm.getSystemProperties();
            String version = properties.getProperty(HubControl.VERSION_PROPERTY);
            if (version == null) {
                return null;
            }
            return new Found(pid, properties.getProperty(HubControl.NAME_PROPERTY, "?"), version);
        } catch (Exception notInspectable) {
            return null;
        } finally {
            Quietly.detach(vm);
        }
    }

    /**
     * The PID of the hub to use.
     *
     * @param pid      {@code --pid}, or {@code null}
     * @param name     {@code --hub}, or {@code null}
     * @param question asks which hub when several run and nothing named one, or {@code null} when nothing may be asked
     */
    static long resolve(Long pid, String name, Prompter question, Hubs hubs) {
        if (pid != null) {
            return pid;
        }
        List<Found> found = hubs.find();
        if (name != null) {
            for (Found hub : found) {
                if (hub.name().toLowerCase(Locale.ROOT).equals(name.toLowerCase(Locale.ROOT))) {
                    return hub.pid();
                }
            }
            throw new CliError(CliError.NO_JVM, "No hub named '" + name + "' is running here"
                    + (found.isEmpty() ? "" : "; running: " + names(found)) + ". " + ACCOUNT_HINT);
        }
        if (found.isEmpty()) {
            throw new CliError(CliError.NO_JVM, "No LogAperture hub is running here. " + ACCOUNT_HINT);
        }
        if (found.size() == 1) {
            return found.get(0).pid();
        }
        if (question == null) {
            throw new CliError(CliError.AMBIGUOUS, found.size() + " hubs are running here: " + names(found)
                    + ". Name one with --hub <name>.");
        }
        PrintStream out = question.out();
        out.println(found.size() + " hubs are running here:");
        List<List<String>> rows = new ArrayList<>();
        for (int i = 0; i < found.size(); i++) {
            Found hub = found.get(i);
            rows.add(List.of(Integer.toString(i + 1), hub.name(), Long.toString(hub.pid()), hub.version()));
        }
        out.println(Format.table(List.of("#", "NAME", "PID", "VERSION"), rows).indent(2).stripTrailing());
        while (true) {
            String answer;
            try {
                answer = question.ask("", "Which? (a number or a name; Enter to cancel)");
            } catch (Prompter.Cancelled endOfInput) {
                answer = "";
            }
            if (answer.isEmpty()) {
                throw new CliError(CliError.AMBIGUOUS, "No hub chosen.");
            }
            for (int i = 0; i < found.size(); i++) {
                Found hub = found.get(i);
                if (answer.equals(Integer.toString(i + 1)) || hub.name().equalsIgnoreCase(answer)) {
                    out.println("Using " + hub.name() + " — pass --hub " + hub.name() + " to skip this question.");
                    out.println();
                    return hub.pid();
                }
            }
            out.println("'" + answer + "' isn't in the list.");
        }
    }

    private static final String ACCOUNT_HINT = "logctl finds only hubs running as your own account: run it as the "
            + "hub's account, for example with sudo -u.";

    private static String names(List<Found> found) {
        return String.join(", ", found.stream().map(Found::name).toList());
    }
}
