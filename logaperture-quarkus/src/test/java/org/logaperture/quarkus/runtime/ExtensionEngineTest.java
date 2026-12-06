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

import io.quarkus.runtime.ShutdownContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.control.jmx.JmxRegistrar;
import org.logaperture.core.VendorDefaults;

import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * doc/specs/quarkus-extension.md #11: the engine starts through the shared start-up code with no
 * agent on the class path (this module never depends on it), and #4: it stops on shutdown and starts
 * again in the same JVM, as on each dev-mode restart.
 */
class ExtensionEngineTest {

    private static final List<String> PROPERTIES = List.of("logaperture.version", "logaperture.delivery",
            "logaperture.home", "logaperture.instanceId", "logaperture.diagnostics.level",
            "logaperture.extension.ignoredHub");
    private static final String PIN = "sha256/" + java.util.Base64.getEncoder().encodeToString(new byte[32]);

    private LogApertureConfig.Hub hubSettings = hub(null, null);

    @TempDir
    Path home;

    private final List<Runnable> shutdownTasks = new ArrayList<>();
    private final ShutdownContext shutdown = new ShutdownContext() {
        @Override
        public void addShutdownTask(Runnable task) {
            shutdownTasks.add(task);
        }

        @Override
        public void addLastShutdownTask(Runnable task) {
            shutdownTasks.add(task);
        }
    };

    @BeforeEach
    @AfterEach
    void clean() throws Exception {
        runShutdown();
        if (ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME)) {
            JmxRegistrar.unregister();
        }
        PROPERTIES.forEach(System::clearProperty);
    }

    private void runShutdown() {
        List<Runnable> tasks = new ArrayList<>(shutdownTasks);
        shutdownTasks.clear();
        tasks.forEach(Runnable::run);
    }

    @Test
    void agentIsNotOnTheClassPath() {
        assertThrows(ClassNotFoundException.class, () -> Class.forName("org.logaperture.agent.LogApertureAgent"));
    }

    @Test
    void startsInProcess_stopsOnShutdown_andStartsAgain() {
        ExtensionEngine.start(config(), shutdown);

        assertTrue(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));
        assertEquals("extension", System.getProperty("logaperture.delivery"));
        assertTrue(System.getProperty("logaperture.version") != null, "the discovery marker is published");
        assertEquals(home.toString(), System.getProperty("logaperture.home"), "#8: config became the property");

        runShutdown();

        assertFalse(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));
        assertNull(System.getProperty("logaperture.version"));
        assertNull(System.getProperty("logaperture.delivery"));

        ExtensionEngine.start(config(), shutdown);

        assertTrue(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME),
                "a second start in the same JVM -- a dev-mode restart -- publishes again");
    }

    @Test
    void anotherRouteOwningTheJvm_startsNothing() {
        System.setProperty("logaperture.delivery", "agent");

        ExtensionEngine.start(config(), shutdown);

        assertFalse(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));
        assertTrue(shutdownTasks.isEmpty());
        assertNull(System.getProperty("logaperture.extension.ignoredHub"), "no hub settings to note");
    }

    /** #12: an attach that wins the claim ignores the extension's hub settings, and hub.routes says so. */
    @Test
    void anAttachWinningTheClaim_notesTheIgnoredHub() {
        System.setProperty("logaperture.delivery", "agent");
        hubSettings = hub("https://hub.example/?fleet=Orders", home.resolve("token").toString());

        ExtensionEngine.start(config(), shutdown, Optional.empty(), ExtensionHub.Route.MANAGED);

        assertFalse(org.logaperture.core.ManagedMode.isManaged());
        assertEquals("https://hub.example/?fleet=Orders", System.getProperty("logaperture.extension.ignoredHub"));
    }

    @Test
    void aPropertyOnTheCommandLineWinsOverConfig() {
        System.setProperty("logaperture.instanceId", "from-command-line");

        List<String> set = ExtensionEngine.applyAsSystemProperties(config());

        assertEquals("from-command-line", System.getProperty("logaperture.instanceId"));
        assertEquals("ERROR", System.getProperty("logaperture.diagnostics.level"));
        assertFalse(set.contains("logaperture.instanceId"), "a command-line property is not the extension's to clear");
    }

    /** A setting changed between two starts (a dev-mode reload) takes effect: the first start's value is cleared. */
    @Test
    void aChangedSettingAppliesAtTheNextStart() {
        ExtensionEngine.start(config(), shutdown);
        assertEquals("ERROR", System.getProperty("logaperture.diagnostics.level"));

        runShutdown();
        assertNull(System.getProperty("logaperture.diagnostics.level"), "stop clears what start set");

        ExtensionEngine.start(config("WARN", false), shutdown);
        assertEquals("WARN", System.getProperty("logaperture.diagnostics.level"));
    }

    /** A start that fails after claiming the JVM releases the claim, so the next start is not refused. */
    @Test
    void aFailedStart_leavesNothingBehind() {
        ExtensionEngine.start(config("ERROR", true), shutdown);

        assertNull(System.getProperty("logaperture.delivery"), "the claim was released");
        assertNull(System.getProperty("logaperture.home"));
        assertFalse(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));

        ExtensionEngine.start(config(), shutdown);
        assertTrue(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));
    }

    /** bundled-vendor-defaults.md #4, #5: external replaces bundled; the switch turns bundled off. */
    @Test
    void theVendorDefaultsSource_externalReplacesBundled_andTheSwitchTurnsBundledOff() throws Exception {
        String bundled = "schemaVersion: 1\nloggers:\n  - name: com.acme.Bundled\n    level: DEBUG\n";
        Path external = home.resolve("external.yaml");
        Files.writeString(external, "schemaVersion: 1\nloggers:\n  - name: com.acme.External\n    level: WARN\n");

        VendorDefaults fromBundle = ExtensionEngine.vendorDefaults(config(), Optional.of(bundled));
        assertEquals("bundled:META-INF/logaperture/vendor-defaults.yaml", fromBundle.source().orElseThrow());
        assertTrue(fromBundle.loggers().containsKey("com.acme.Bundled"));

        VendorDefaults replaced = ExtensionEngine.vendorDefaults(
                config("ERROR", false, Optional.of(external), true), Optional.of(bundled));
        assertEquals(external.toString(), replaced.source().orElseThrow());
        assertFalse(replaced.loggers().containsKey("com.acme.Bundled"), "replaced entirely, not layered");

        VendorDefaults off = ExtensionEngine.vendorDefaults(
                config("ERROR", false, Optional.empty(), false), Optional.of(bundled));
        assertEquals(VendorDefaults.Status.NOT_CONFIGURED, off.status());
    }

    /** #3: an agent from before the extension sets no claim, but its marker shows it is there. */
    @Test
    void anOlderAgentIsRecognisedByItsMarker() {
        assertNull(LogApertureRecorder.owner());

        System.setProperty("logaperture.version", "1.0.0-beta.3");

        assertEquals("agent", LogApertureRecorder.owner());
    }

    /** doc/specs/hub.md S6, Q9: a managed start publishes no MBean and no state file; its stop leaves managed mode. */
    @Test
    void aManagedStart_registersNothing_andItsStopLeavesManagedMode() throws Exception {
        hubSettings = hub("https://127.0.0.1:1/?fleet=Orders", home.resolve("token").toString());

        ExtensionEngine.start(config(), shutdown, Optional.empty(), ExtensionHub.Route.MANAGED);

        assertFalse(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME),
                "a managed node registers no MBean");
        assertNull(System.getProperty("logaperture.version"));
        assertEquals("Orders", System.getProperty("logaperture.managed.fleet"));
        assertEquals("127.0.0.1:1", System.getProperty("logaperture.managed.hub"));
        assertTrue(org.logaperture.core.ManagedMode.isManaged());
        assertTrue(clientThreads() > 0, "the client runs");
        assertFalse(Files.exists(home.resolve("instances")), "no state file (#15)");

        runShutdown();

        assertFalse(org.logaperture.core.ManagedMode.isManaged(), "a reload decides afresh");
        assertNull(System.getProperty("logaperture.managed.fleet"));
        assertNull(System.getProperty("logaperture.delivery"));
        for (int i = 0; i < 40 && clientThreads() > 0; i++) {
            Thread.sleep(50);
        }
        assertEquals(0, clientThreads(), "the client stopped with the engine (Q9)");

        hubSettings = hub(null, null);
        ExtensionEngine.start(config(), shutdown);
        assertTrue(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME),
                "a reload without hub settings is an ordinary node again");
    }

    /** #12: settings that can't be used still make the node managed. */
    @Test
    void unusableHubSettings_stillManage() {
        hubSettings = hub(null, null);

        ExtensionEngine.start(config(), shutdown, Optional.empty(), ExtensionHub.Route.MANAGED);

        assertTrue(org.logaperture.core.ManagedMode.isManaged());
        assertEquals("?", System.getProperty("logaperture.managed.fleet"));
        assertFalse(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));
        assertEquals(0, clientThreads(), "nothing to connect to");
    }

    /** Q9: in dev and test mode, without the opt-in, an ordinary node. */
    @Test
    void offInDevOrTest_isAnOrdinaryNode() {
        hubSettings = hub("https://127.0.0.1:1/?fleet=Orders", home.resolve("token").toString());

        ExtensionEngine.start(config(), shutdown, Optional.empty(), ExtensionHub.Route.OFF_IN_DEV_OR_TEST);

        assertFalse(org.logaperture.core.ManagedMode.isManaged());
        assertTrue(ManagementFactory.getPlatformMBeanServer().isRegistered(JmxRegistrar.OBJECT_NAME));
        assertEquals(0, clientThreads());
    }

    @Test
    void theRoute_followsTheModeAndTheOptIn() {
        assertEquals(ExtensionHub.Route.NONE, ExtensionHub.route(false, io.quarkus.runtime.LaunchMode.NORMAL, true));
        assertEquals(ExtensionHub.Route.MANAGED, ExtensionHub.route(true, io.quarkus.runtime.LaunchMode.NORMAL, false));
        assertEquals(ExtensionHub.Route.OFF_IN_DEV_OR_TEST,
                ExtensionHub.route(true, io.quarkus.runtime.LaunchMode.DEVELOPMENT, false));
        assertEquals(ExtensionHub.Route.OFF_IN_DEV_OR_TEST,
                ExtensionHub.route(true, io.quarkus.runtime.LaunchMode.TEST, false));
        assertEquals(ExtensionHub.Route.MANAGED, ExtensionHub.route(true, io.quarkus.runtime.LaunchMode.TEST, true));
    }

    /** #12: any hub setting but the opt-in, as a property or a variable, even misspelled, names a hub. */
    @Test
    void anyHubSettingButTheOptIn_namesAHub() {
        assertTrue(ExtensionHub.named(List.of("quarkus.http.port", "quarkus.logaperture.hub.url")));
        assertTrue(ExtensionHub.named(List.of("quarkus.logaperture.hub.ulr")), "misspelled");
        assertTrue(ExtensionHub.named(List.of("QUARKUS_LOGAPERTURE_HUB_TOKEN_FILE")));
        assertFalse(ExtensionHub.named(List.of("quarkus.logaperture.hub.dev-and-test")));
        assertFalse(ExtensionHub.named(List.of("QUARKUS_LOGAPERTURE_HUB_DEV_AND_TEST")));
        assertFalse(ExtensionHub.named(List.of("%prod.quarkus.logaperture.hub.url", "_PROD_QUARKUS_LOGAPERTURE_HUB_URL")),
                "another profile's");
        assertFalse(ExtensionHub.named(List.of("quarkus.logaperture.home", "quarkus.logaperture.hubs")));
        assertTrue(ExtensionHub.named(hub("", null)), "a blank address is still there to Quarkus as a value");
    }

    /** #12, hub.routes: the agent runs the JVM; the extension's hub settings are only noted. */
    @Test
    void withTheAgentRunningTheJvm_theHubSettingsAreNoted() {
        LogApertureRecorder.ignoredHub("https://hub.example/?fleet=Orders", "agent");
        assertEquals("https://hub.example/?fleet=Orders", System.getProperty(
                org.logaperture.core.HubRoutesCheck.IGNORED_PROPERTY));
        LogApertureRecorder.ignoredHub(null, "agent");
        assertNull(System.getProperty(org.logaperture.core.HubRoutesCheck.IGNORED_PROPERTY));
        assertEquals(org.logaperture.core.ManagedMode.FLEET_PROPERTY, LogApertureRecorder.MANAGED_FLEET_PROPERTY);
        assertEquals(org.logaperture.core.ManagedMode.HUB_PROPERTY, LogApertureRecorder.MANAGED_HUB_PROPERTY);
    }

    private static long clientThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(thread -> thread.getName().startsWith("logaperture-hub-") && thread.isAlive()).count();
    }

    private static LogApertureConfig.Hub hub(String url, String tokenFile) {
        return new LogApertureConfig.Hub() {
            @Override public Optional<String> url() { return Optional.ofNullable(url); }
            @Override public Optional<List<String>> pins() {
                return url == null ? Optional.empty() : Optional.of(List.of(PIN));
            }
            @Override public Optional<String> tokenFile() { return Optional.ofNullable(tokenFile); }
            @Override public Optional<String> tokenEnv() { return Optional.empty(); }
            @Override public boolean devAndTest() { return false; }
        };
    }

    private LogApertureConfig config() {
        return config("ERROR", false);
    }

    /** @param failing {@code vendorDefaults()} throws, so start fails after the claim */
    private LogApertureConfig config(String diagnosticsLevel, boolean failing) {
        return config(diagnosticsLevel, failing, Optional.empty(), true);
    }

    private LogApertureConfig config(String diagnosticsLevel, boolean failing, Optional<Path> externalFile,
            boolean bundledOn) {
        Path stateHome = home;
        LogApertureConfig.Hub hubSettings = this.hubSettings;
        return new LogApertureConfig() {
            @Override public boolean enabled() { return true; }
            @Override public Optional<Path> vendorDefaults() {
                if (failing) {
                    throw new IllegalStateException("a start that fails after the claim");
                }
                return externalFile;
            }
            @Override public boolean bundledVendorDefaults() { return bundledOn; }
            @Override public boolean stormDetection() { return false; }
            @Override public Optional<String> home() { return Optional.of(stateHome.toString()); }
            @Override public Optional<String> instanceId() { return Optional.of("extension-engine-test"); }
            @Override public Optional<String> recipes() { return Optional.empty(); }
            @Override public Audit audit() { return Optional::empty; }
            @Override public Diagnostics diagnostics() { return () -> Optional.of(diagnosticsLevel); }
            @Override public Drop drop() { return Optional::empty; }
            @Override public Optional<Boolean> followHandlers() { return Optional.empty(); }
            @Override public Hub hub() { return hubSettings; }
        };
    }
}
