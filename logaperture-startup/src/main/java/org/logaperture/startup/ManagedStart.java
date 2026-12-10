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
import org.logaperture.core.CallOrigin;
import org.logaperture.core.ManagedMode;
import org.logaperture.hub.client.HubLink;
import org.logaperture.hub.client.HubSettings;

import java.util.List;

/**
 * A managed node's start (doc/specs/hub.md "Starting a managed node", S6, #12, Q3, Q9). {@link #configure} runs first,
 * before any container opens its state store: it makes the JVM managed whatever the settings, and states a problem with
 * them once. {@link #connect} runs when the control surface would be published, once the application's logging is
 * ready, and starts the client. The agent's client sends its goodbye from a JVM shutdown hook (C9); the Quarkus
 * extension, which dev mode stops and starts again on each reload, calls {@link #stop} and then {@link #leave} itself
 * (Q9), and adds no hook.
 */
public final class ManagedStart {

    private static HubSettings settings;
    private static HubLink link;
    private static boolean stoppedByCaller;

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
        configure(HubSettings.AGENT, "fix the agent arguments and restart it", url, pins, tokenFile, tokenEnv);
        stoppedByCaller = false;
    }

    /**
     * As {@link #configure(String, List, String, String)}, for the Quarkus extension: problems name its properties,
     * and it stops the client itself ({@link #stop}, {@link #leave}).
     */
    public static synchronized void configureForExtension(String url, List<String> pins, String tokenFile,
            String tokenEnv) {
        configure(HubSettings.QUARKUS, "fix quarkus.logaperture.hub.* and restart the application", url, pins,
                tokenFile, tokenEnv);
        stoppedByCaller = true;
    }

    private static void configure(HubSettings.Options named, String fix, String url, List<String> pins,
            String tokenFile, String tokenEnv) {
        HubSettings checked = HubSettings.check(named, url, pins, tokenFile, tokenEnv);
        ManagedMode.enter(checked.fleet(), checked.base() != null ? checked.address() : url);
        settings = null;
        if (!checked.usable()) {
            Diagnostics.error("LogAperture can't connect to the hub: " + checked.problem() + " This JVM is managed "
                    + "all the same, so logctl can't change it; " + fix + ".");
            return;
        }
        settings = checked;
    }

    /**
     * Stops the client, if it runs: its goodbye has at most 500 ms (C9). The extension's first step when it stops, before
     * the control surface is withdrawn, so no read or snapshot arrives while the engine shuts down (Q9). Never throws.
     */
    public static synchronized void stop() {
        HubLink running = link;
        link = null;
        CallOrigin.standing(null);
        if (running != null) {
            try {
                running.stop();
            } catch (RuntimeException e) {
                Diagnostics.warn("LogAperture could not stop its hub client cleanly", e);
            }
        }
    }

    /** Forgets the settings and leaves managed mode: the extension's last step, so a reload decides afresh. */
    public static synchronized void leave() {
        stop();
        settings = null;
        ManagedMode.leave();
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
            HubEngine node = new HubEngine(engine, settings.fleet(), delivery, containerId);
            CallOrigin.standing(node::standingDetail); // doc/specs/hub-wildfly.md W4
            link = HubLink.start(settings, node, Diagnostics::notice, System::getenv);
            if (!stoppedByCaller) {
                HubLink started = link;
                Runnable sayGoodbye = started::stop;
                Runtime.getRuntime().addShutdownHook(new Thread(sayGoodbye, "logaperture-hub-goodbye"));
            }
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
