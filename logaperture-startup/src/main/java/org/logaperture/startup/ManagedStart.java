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
package org.logaperture.startup;

import org.logaperture.bridge.Diagnostics;
import org.logaperture.core.AggregateLevelControl;
import org.logaperture.core.ManagedMode;
import org.logaperture.hub.client.HubLink;
import org.logaperture.hub.client.HubSettings;

import java.util.List;

/**
 * A managed node's start (doc/specs/hub.md "Starting a managed node", S6, #12, Q3, Q9). {@link #configure} runs first,
 * before any container opens its state store: it makes the JVM managed whatever the settings, and states a problem with
 * them once. {@link #connect} runs when the control surface would be published, once the application's logging is
 * ready, and starts the client, which the JVM's shutdown sends a goodbye from (C9).
 */
public final class ManagedStart {

    private static HubSettings settings;
    private static HubLink link;

    private ManagedStart() {
    }

    /**
     * Makes this JVM a managed node of the hub {@code url} names (S6). Unusable settings still do (#12): the problem is
     * stated once on stderr, and the node never connects.
     *
     * @param tokenFile the join token's file, or {@code null}
     * @param tokenEnv  the join token's environment variable, or {@code null}
     */
    public static synchronized void configure(String url, List<String> pins, String tokenFile, String tokenEnv) {
        HubSettings checked = HubSettings.check(url, pins, tokenFile, tokenEnv);
        ManagedMode.enter(checked.fleet(), checked.base() != null ? checked.address() : url);
        if (!checked.usable()) {
            Diagnostics.error("LogAperture can't connect to the hub: " + checked.problem() + " This JVM is managed "
                    + "all the same, so logctl can't change it; fix the agent arguments and restart it.");
            return;
        }
        settings = checked;
    }

    /** Makes this JVM a managed node whose hub settings couldn't be read at all (#12). */
    public static synchronized void unreadable(String why) {
        ManagedMode.enter(null, null);
        Diagnostics.error("LogAperture can't read its hub settings: " + why + " This JVM is managed all the same, so "
                + "logctl can't change it; fix the agent arguments and restart it.");
    }

    /**
     * Starts the client, once, for {@code engine} (Q3: only once the application's logging is ready). Does nothing
     * without usable settings, or when this JVM has no {@code java.net.http} (a trimmed runtime), which is stated once.
     */
    static synchronized void connect(AggregateLevelControl engine, String delivery, String containerId) {
        if (settings == null || link != null) {
            return;
        }
        if (ModuleLayer.boot().findModule("java.net.http").isEmpty()) {
            Diagnostics.error("LogAperture can't connect to the hub: this Java runtime has no java.net.http module. "
                    + "Add it to the runtime image (jlink --add-modules java.net.http).");
            settings = null;
            return;
        }
        try {
            link = HubLink.start(settings, new HubEngine(engine, settings.fleet(), delivery, containerId),
                    Diagnostics::notice, System::getenv);
            HubLink started = link;
            Runnable sayGoodbye = started::stop;
            Runtime.getRuntime().addShutdownHook(new Thread(sayGoodbye, "logaperture-hub-goodbye"));
        } catch (Exception e) {
            Diagnostics.error("LogAperture can't start its hub client", e);
        }
    }

    /** The banner's part for a managed node. */
    static String bannerPart() {
        return "managed by hub " + System.getProperty(ManagedMode.HUB_PROPERTY) + ", fleet "
                + System.getProperty(ManagedMode.FLEET_PROPERTY);
    }
}
