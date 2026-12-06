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

import java.util.Properties;

/**
 * Managed nodes, as {@code logctl} sees them (doc/specs/hub.md S6, #13): a JVM started with {@code --hub} takes its
 * settings only from its hub, so every direct command, {@code attach} included, is refused with exit 6, naming the
 * fleet and the hub where its logging is changed instead. Read from the node's own markers, which reading starts
 * nothing in the target.
 */
final class ManagedNodes {

    /** The agent's {@code ManagedMode.FLEET_PROPERTY}. */
    static final String FLEET_PROPERTY = "logaperture.managed.fleet";

    /** The agent's {@code ManagedMode.HUB_PROPERTY}. */
    static final String HUB_PROPERTY = "logaperture.managed.hub";

    private ManagedNodes() {
    }

    /** {@code fleet <name> on hub <address>} for a managed JVM, else {@code null}. */
    static String managedBy(Properties target) {
        String fleet = target.getProperty(FLEET_PROPERTY);
        if (fleet == null) {
            return null;
        }
        return "fleet " + fleet + " on hub " + target.getProperty(HUB_PROPERTY, "?");
    }

    /** Throws the refusal when {@code target} is a managed node's properties. */
    static void refuseIfManaged(long pid, Properties target) {
        String managedBy = managedBy(target);
        if (managedBy != null) {
            throw refusal(pid, managedBy);
        }
    }

    /** The message when the only LogAperture JVMs found are several managed nodes, each named, in PID order. */
    static String severalRefused(java.util.Map<Long, String> managed) {
        StringBuilder message = new StringBuilder("Every LogAperture JVM found is managed by LogAperture Hub, so "
                + "logctl can't change them directly:");
        for (java.util.Map.Entry<Long, String> node : new java.util.TreeMap<>(managed).entrySet()) {
            message.append("\nPID ").append(node.getKey()).append(": ").append(node.getValue());
        }
        return message.append("\nChange a fleet's logging on its hub's host with logctl --fleet.").toString();
    }

    /** Exit 6, naming where the node's logging is changed. */
    static CliError refusal(long pid, String managedBy) {
        return new CliError(CliError.REFUSED, "PID " + pid + " is managed by LogAperture Hub (" + managedBy
                + "), so logctl can't change it directly. Change the fleet's logging on the hub's host with "
                + "logctl --fleet, or restart the application without --hub.");
    }
}
