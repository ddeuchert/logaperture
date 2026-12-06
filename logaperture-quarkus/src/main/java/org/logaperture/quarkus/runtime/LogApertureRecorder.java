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
package org.logaperture.quarkus.runtime;

import io.quarkus.runtime.LaunchMode;
import io.quarkus.runtime.RuntimeValue;
import io.quarkus.runtime.ShutdownContext;
import io.quarkus.runtime.annotations.Recorder;

import java.util.List;
import java.util.Optional;

/**
 * Starts LogAperture from the runtime-init step that runs once Quarkus has set up logging
 * (doc/specs/quarkus-extension.md). Everything here runs before any engine class is loaded, so an
 * agent that owns the JVM (#3) never has its classes mixed with this jar's.
 */
@Recorder
public class LogApertureRecorder {

    /** The same names {@code EngineStartup.DELIVERY_PROPERTY} and the agent's kill switch use. */
    static final String DELIVERY_PROPERTY = "logaperture.delivery";
    static final String DISABLED_PROPERTY = "logaperture.disabled";
    static final String VERSION_PROPERTY = "logaperture.version";
    static final String AGENT_CLASS_RESOURCE = "org/logaperture/agent/LogApertureAgent.class";
    /** {@code HubRoutesCheck.IGNORED_PROPERTY} and {@code ManagedMode.FLEET_PROPERTY}/{@code HUB_PROPERTY}. */
    static final String IGNORED_HUB_PROPERTY = "logaperture.extension.ignoredHub";
    static final String MANAGED_FLEET_PROPERTY = "logaperture.managed.fleet";
    static final String MANAGED_HUB_PROPERTY = "logaperture.managed.hub";

    private final RuntimeValue<LogApertureConfig> config;

    public LogApertureRecorder(RuntimeValue<LogApertureConfig> config) {
        this.config = config;
    }

    /**
     * @param bundledVendorDefaults the text of the application's bundled vendor defaults file, in the
     *                              chunks {@link BundledVendorDefaults#chunks} made; empty for none
     * @param mode                  the launch mode the application was built for: in dev and test mode the hub client
     *                              is off unless opted in (doc/specs/hub.md Q9)
     */
    public void start(ShutdownContext shutdown, List<String> bundledVendorDefaults, LaunchMode mode) {
        LogApertureConfig settings = config.getValue();
        if (!settings.enabled() || Boolean.getBoolean(DISABLED_PROPERTY)) {
            return; // the kill switch, honoured without loading the engine
        }
        boolean hubNamed = ExtensionHub.named(settings.hub());
        String owner = owner();
        if (owner != null) {
            // #3: the agent claimed the JVM in premain. One line, on stderr like every LogAperture line.
            System.err.println("[logaperture] The LogAperture " + owner + " is running in this JVM; "
                    + "the Quarkus extension starts nothing.");
            ignoredHub(hubNamed ? settings.hub().url().orElse("") : null, owner);
            return;
        }
        Optional<String> bundled = bundledVendorDefaults.isEmpty() ? Optional.empty()
                : Optional.of(BundledVendorDefaults.join(bundledVendorDefaults));
        ExtensionEngine.start(settings, shutdown, bundled,
                ExtensionHub.route(hubNamed, mode, settings.hub().devAndTest()));
    }

    /**
     * Who else owns the JVM, for a claim lost after {@link #owner} said no one did: an attach that got in between. Its
     * delivery claim names it.
     */
    static String ownerAfterLostClaim() {
        String claim = System.getProperty(DELIVERY_PROPERTY);
        return claim != null ? claim : "agent";
    }

    /**
     * doc/specs/hub.md #12: with the agent running the JVM, the extension's hub settings are ignored, and the JVM is
     * managed only if the agent has its own {@code --hub}. Said once here, and by {@code doctor} as {@code hub.routes}.
     *
     * @param url the extension's address as given, empty when blank, or {@code null} when it names no hub
     */
    static void ignoredHub(String url, String owner) {
        if (url == null) {
            System.clearProperty(IGNORED_HUB_PROPERTY);
            return;
        }
        System.setProperty(IGNORED_HUB_PROPERTY, url);
        String fleet = System.getProperty(MANAGED_FLEET_PROPERTY);
        System.err.println("[logaperture] WARN quarkus.logaperture.hub.* is ignored: the LogAperture " + owner
                + " runs this JVM, and " + (fleet != null
                        ? "it is managed by hub " + System.getProperty(MANAGED_HUB_PROPERTY) + ", fleet " + fleet
                        : "has no --hub, so this JVM isn't managed and logctl can change it")
                + ". Choose one route.");
    }

    /**
     * The route that owns this JVM, or {@code null}. An agent from before the extension (1.0.0-beta.1
     * to beta.3) sets no claim, so it is recognised by its class on the system class path, where
     * {@code -javaagent} puts the agent jar, or by the discovery marker it sets once installed. Class
     * presence is probed as a resource, never loaded.
     */
    static String owner() {
        String claim = System.getProperty(DELIVERY_PROPERTY);
        if (claim != null) {
            return claim;
        }
        if (System.getProperty(VERSION_PROPERTY) != null || agentOnSystemClassPath()) {
            return "agent";
        }
        return null;
    }

    private static boolean agentOnSystemClassPath() {
        try {
            return ClassLoader.getSystemClassLoader().getResource(AGENT_CLASS_RESOURCE) != null;
        } catch (RuntimeException unreadable) {
            return false;
        }
    }
}
