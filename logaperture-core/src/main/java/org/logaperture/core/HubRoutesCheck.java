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
package org.logaperture.core;

import org.logaperture.api.DoctorFinding;
import org.logaperture.api.Severity;

import java.util.List;

/**
 * {@code logctl doctor}'s {@code hub.routes} check (doc/specs/hub.md "doctor on a managed node", #12): the agent and
 * the Quarkus extension both in one JVM, with hub settings on the extension. The agent always wins, so the extension's
 * settings are ignored, and without the agent's own {@code --hub} the JVM isn't managed at all. Process-wide, like the
 * agent-order checks: its finding carries no context.
 */
public final class HubRoutesCheck {

    static final String CHECK = "hub.routes";

    /**
     * Set by the Quarkus extension when it starts nothing because the agent runs the JVM, though
     * {@code quarkus.logaperture.hub.*} is set. Its value is the extension's address as given (never secret, #14), or
     * empty.
     */
    public static final String IGNORED_PROPERTY = "logaperture.extension.ignoredHub";

    private HubRoutesCheck() {
    }

    static List<DoctorFinding> findings() {
        String ignored = System.getProperty(IGNORED_PROPERTY);
        if (ignored == null) {
            return List.of();
        }
        String named = ignored.isBlank() ? "a hub" : "the hub " + ignored;
        if (ManagedMode.isManaged()) {
            return List.of(new DoctorFinding(CHECK, Severity.INFO, "quarkus.logaperture.hub",
                    "the Quarkus extension's hub settings are ignored: the agent runs this JVM, and its --hub decides.",
                    "the extension names " + named + "; this JVM is managed by hub "
                            + System.getProperty(ManagedMode.HUB_PROPERTY) + ", fleet "
                            + System.getProperty(ManagedMode.FLEET_PROPERTY) + ".",
                    "choose one route: remove quarkus.logaperture.hub.*, or remove the agent's -javaagent."));
        }
        return List.of(new DoctorFinding(CHECK, Severity.WARNING, "quarkus.logaperture.hub",
                "the Quarkus extension names " + named + ", but this JVM isn't managed: the agent runs it, without "
                        + "--hub, so the extension's settings are ignored and logctl can change it.",
                "with both the agent and the extension in one JVM, the agent always runs it.",
                "choose one route: remove the agent's -javaagent so the extension connects, or give the agent the "
                        + "same settings as --hub, --hub-pin, and --hub-token-file or --hub-token-env."));
    }
}
