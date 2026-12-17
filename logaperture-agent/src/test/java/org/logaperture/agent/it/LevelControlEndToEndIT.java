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
package org.logaperture.agent.it;

import com.sun.tools.attach.AttachNotSupportedException;
import com.sun.tools.attach.VirtualMachine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.api.Level;
import org.logaperture.control.jmx.DoctorFindingData;
import org.logaperture.control.jmx.HandlerLevelOverrideData;
import org.logaperture.control.jmx.JmxRegistrar;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.SetLevelResultData;

import javax.management.JMX;
import javax.management.MBeanServerConnection;
import javax.management.remote.JMXConnector;
import javax.management.remote.JMXConnectorFactory;
import javax.management.remote.JMXServiceURL;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The literal spec exit criterion (doc/specs/level-control.md): {@code
 * listLoggers}/{@code setLogger}/{@code resetLogger}/{@code resetAllLoggers} work
 * end-to-end over JMX against a real {@code java -jar} process running
 * Logback, with {@code -javaagent:} attached, run cross-process rather than
 * simulated.
 */
class LevelControlEndToEndIT {

    private static final String FIXTURE_LOGGER = "org.logaperture.agent.it.fixture.Worker";

    private static final Pattern BANNER = Pattern.compile("\\[logaperture] LogAperture \\S+ active \\(");

    @TempDir
    private Path logapertureHome;

    private final List<Process> fixtureProcesses = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Process process : fixtureProcesses) {
            if (!process.isAlive()) {
                continue;
            }
            try (OutputStream stdin = process.getOutputStream()) {
                stdin.write('\n');
                stdin.flush();
            } catch (Exception ignored) {
                // best effort -- destroyForcibly below is the real backstop
            }
            try {
                process.waitFor(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            process.destroyForcibly();
        }
    }

    @Test
    void levelControlOperations_workEndToEndOverJmxAgainstARealProcess() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");

        Process fixtureProcess = launchFixtureProcess(agentJarPath);
        MBeanServerConnection connection = attachAndConnect(fixtureProcess.pid());
        LevelControlMXBean proxy = pollForMxBeanProxy(connection);

        // Baseline: ROOT is INFO per logback-test.xml; the fixture worker
        // logger has no explicit level of its own, so it inherits INFO.
        // doc/specs/plain-jvm-jul.md #1: Logback is on the class path, so only Logback is bound --
        // no JUL context, though the agent's own MBean registration initialised JUL ("global" is
        // the JDK's own JUL logger).
        assertTrue(proxy.listLoggers("global").isEmpty(), "no JUL loggers in a Logback app");

        List<LoggerInfoData> before = proxy.listLoggers(FIXTURE_LOGGER);
        assertEquals(1, before.size());
        assertEquals("INFO", before.get(0).getEffectiveLevel());
        assertFalse(before.get(0).isOverrideActive());

        // A leading-* glob reaches the real NameFilter across the JMX
        // boundary and every core hop — finds the logger from its suffix
        // alone (doc/specs/level-control.md, listLoggers filter).
        List<LoggerInfoData> byGlob = proxy.listLoggers("*.fixture.Worker");
        assertTrue(byGlob.stream().anyMatch(li -> FIXTURE_LOGGER.equals(li.getName())),
                "leading-* glob should have matched " + FIXTURE_LOGGER);

        SetLevelResultData result = proxy.setLogger(FIXTURE_LOGGER, "DEBUG", "e2e-test", "SESSION", 0, false);
        assertEquals("DEBUG", result.getOverrides().get(0).getLevel());
        assertEquals(FIXTURE_LOGGER, result.getOverrides().get(0).getLoggerName());
        assertTrue(result.getBlockingHandlers().isEmpty(), "Logback has no handler floors to report");

        List<LoggerInfoData> afterSet = proxy.listLoggers(FIXTURE_LOGGER);
        assertEquals("DEBUG", afterSet.get(0).getEffectiveLevel());
        assertTrue(afterSet.get(0).isOverrideActive());

        proxy.resetLogger(FIXTURE_LOGGER, false);
        List<LoggerInfoData> afterReset = proxy.listLoggers(FIXTURE_LOGGER);
        assertEquals("INFO", afterReset.get(0).getEffectiveLevel());
        assertFalse(afterReset.get(0).isOverrideActive());

        proxy.resetAllLoggers(false); // smoke: must not throw even with nothing active

        // doc/specs/handler-floor-control.md "Logback / none": this fixture
        // runs Logback, whose appenders have no level of their own -- the
        // real cross-process JMX null return, not just the in-process fake.
        HandlerLevelOverrideData handlerResult = proxy.setHandlerLevel("CONSOLE", "TRACE", null, "SESSION", 0);
        assertEquals(null, handlerResult);
        proxy.resetHandler("CONSOLE", false); // smoke: must not throw even though nothing was ever set

        // The install also publishes the marker logaperture-cli's discovery
        // filters candidate JVMs on (doc/specs/cli-transport.md "Discovery").
        VirtualMachine vm = VirtualMachine.attach(Long.toString(fixtureProcess.pid()));
        try {
            assertNotNull(vm.getSystemProperties().getProperty("logaperture.version"),
                    "a successful install must set the logaperture.version system property");
        } finally {
            vm.detach();
        }
    }

    /**
     * doc/specs/doctor-agent-order.md "Testing": the real {@code RuntimeMXBean} input arguments of a
     * real process, read by {@code diagnose()} across the real JMX boundary. The fixture's only
     * {@code -javaagent} is ours, so the order check reports one clean row, with no context.
     */
    @Test
    void doctor_agentOrder_reportsOursFirst_forARealProcess() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");

        Process fixtureProcess = launchFixtureProcess(agentJarPath);
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));

        List<DoctorFindingData> order = proxy.diagnose().stream()
                .filter(f -> "agent.order".equals(f.getCheck()))
                .toList();
        assertEquals(1, order.size(), "one process-wide row: " + order);
        assertEquals("OK", order.get(0).getSeverity(), order.get(0).getSummary());
        assertEquals(null, order.get(0).getContext());
        assertTrue(proxy.diagnose().stream().noneMatch(f -> "agent.duplicate".equals(f.getCheck())));
    }

    /**
     * doc/specs/pattern-level-targeting.md's own exit criterion, driven for
     * real: a pattern target's confirmation gate and its apply both cross
     * the real JMX boundary correctly. {@code confirmed=false}'s {@code
     * ConfirmationRequiredException} arriving here <em>unwrapped</em>
     * (rather than as a {@code RuntimeMBeanException}) is exactly the
     * {@code JMX.newMXBeanProxy} unwrapping behavior Decision #2a leans on
     * — worth proving against a real cross-process connection, not just
     * the in-process fakes {@code MainRunTest}/{@code CommandsTest} use.
     */
    @Test
    void patternTarget_confirmationGateAndApply_workEndToEndOverJmx() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");

        Process fixtureProcess = launchFixtureProcess(agentJarPath);
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));
        String pattern = "*.fixture.Worker"; // matches FIXTURE_LOGGER, same glob levelControlOperations_... already proves

        org.logaperture.core.ConfirmationRequiredException confirmationRequired = assertThrows(
                org.logaperture.core.ConfirmationRequiredException.class,
                () -> proxy.setLogger(pattern, "DEBUG", "e2e-pattern-test", "SESSION", 0, false));
        assertTrue(confirmationRequired.matches().contains(FIXTURE_LOGGER),
                "unconfirmed call's exception should list the current match: " + confirmationRequired.matches());
        // Confirmed a mutation didn't sneak through anyway.
        assertFalse(proxy.listLoggers(FIXTURE_LOGGER).get(0).isOverrideActive());

        SetLevelResultData result = proxy.setLogger(pattern, "DEBUG", "e2e-pattern-test", "SESSION", 0, true);
        assertTrue(result.getOverrides().stream().anyMatch(o -> FIXTURE_LOGGER.equals(o.getLoggerName())),
                "'" + pattern + "' should have matched " + FIXTURE_LOGGER);
        assertEquals("DEBUG", proxy.listLoggers(FIXTURE_LOGGER).get(0).getEffectiveLevel());

        // Pattern reset: reverts the current match, over the same real JMX
        // connection -- no rule identity to retire any more (doc/specs/
        // pattern-selection-semantics.md).
        proxy.resetLogger(pattern, false);
        assertEquals("INFO", proxy.listLoggers(FIXTURE_LOGGER).get(0).getEffectiveLevel());
        assertFalse(proxy.listLoggers(FIXTURE_LOGGER).get(0).isOverrideActive());
    }

    /**
     * The exit criterion this spec replaced the old standing-rule one with
     * (doc/specs/pattern-selection-semantics.md "Exit criterion", "Motivation"):
     * setting the literal ancestor logger — no trailing star, {@code
     * setLogger} rejects that shape outright — brings every current
     * <em>and</em> subsequently-created descendant to the same effective
     * level purely through the framework's own inheritance, with no
     * override or audit record on any of them but the ancestor itself. The
     * direct negative of the old "picked up within one sweep interval"
     * proof: there is no sweep pass left to catch the later logger at all,
     * and this proves none is needed.
     */
    @Test
    void ancestorLoggerSet_coversEveryDescendantPresentAndFuture_throughFrameworkInheritanceAlone() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");

        Process fixtureProcess = launchFixtureProcess(agentJarPath);
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));
        String ancestor = "org.logaperture.agent.it.fixture"; // bare name -- no star at all

        proxy.setLogger(ancestor, "DEBUG", "e2e-inheritance-test", "SESSION", 0, false);
        assertEquals("DEBUG", proxy.listLoggers(FIXTURE_LOGGER).get(0).getEffectiveLevel());
        assertFalse(proxy.listLoggers(FIXTURE_LOGGER).get(0).isOverrideActive(),
                "the already-known descendant inherits DEBUG from the framework -- LogAperture never touched it");

        sendLine(fixtureProcess, "NEW-LOGGER");
        String laterLogger = "org.logaperture.agent.it.fixture.Later";

        Level effective = pollUntilKnownAtLevel(proxy, laterLogger, Level.DEBUG);
        assertEquals(Level.DEBUG, effective);
        assertFalse(proxy.listLoggers(laterLogger).get(0).isOverrideActive(),
                "no override or audit record on the later-created descendant -- only 'ancestor' itself was ever set");
    }

    /** Writes one line to the fixture's stdin without closing it (unlike {@link #stopFixtureProcess}). */
    private static void sendLine(Process process, String line) throws IOException {
        OutputStream stdin = process.getOutputStream();
        stdin.write((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
        stdin.flush();
    }

    /** Polls up to ~10s for {@code loggerName} to become known to the adapter at exactly {@code expected}. */
    private static Level pollUntilKnownAtLevel(LevelControlMXBean proxy, String loggerName, Level expected)
            throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) {
            List<LoggerInfoData> rows = proxy.listLoggers(loggerName);
            if (!rows.isEmpty() && expected.name().equals(rows.get(0).getEffectiveLevel())) {
                return Level.valueOf(rows.get(0).getEffectiveLevel());
            }
            Thread.sleep(100);
        }
        fail("'" + loggerName + "' never reached " + expected + " within the timeout");
        throw new AssertionError("unreachable");
    }

    /**
     * The literal exit criterion doc/specs/persistence.md adds on top of
     * Feature 1's: a {@code --sticky} override survives a full process
     * restart from the same working directory. The two fixture processes
     * launch from the same {@code java.class.path}-derived working
     * directory by construction (neither sets {@link ProcessBuilder#directory}),
     * so they share the same instance identity by default (doc/specs/
     * persistence.md "Location and identity") -- the second only starts
     * once the first has fully exited, releasing its instance lock.
     */
    @Test
    void stickyOverride_survivesARealProcessRestart() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");

        Process first = launchFixtureProcess(agentJarPath);
        LevelControlMXBean firstProxy = pollForMxBeanProxy(attachAndConnect(first.pid()));
        firstProxy.setLogger(FIXTURE_LOGGER, "DEBUG", "sticky-e2e-test", "STICKY", 0, false);
        stopFixtureProcess(first);

        Process second = launchFixtureProcess(agentJarPath);
        LevelControlMXBean secondProxy = pollForMxBeanProxy(attachAndConnect(second.pid()));

        List<LoggerInfoData> resumed = secondProxy.listLoggers(FIXTURE_LOGGER);
        assertEquals(1, resumed.size());
        assertEquals("DEBUG", resumed.get(0).getEffectiveLevel());
        assertTrue(resumed.get(0).isOverrideActive());
        assertEquals("STICKY", resumed.get(0).getTier());
    }

    /**
     * doc/specs/vendor-defaults.md "Testing" -- the {@code none} container end to end: a JVM
     * started with {@code --vendor-defaults=} has the file's level and rule in effect from startup,
     * and {@code set} + {@code reset} over real JMX lands back on the vendor level, not the
     * framework's own INFO.
     */
    @Test
    void vendorDefaults_applyAtStartup_andResetLandsOnThem() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");
        Path vendorFile = logapertureHome.resolve("vendor-defaults.yaml");
        Files.writeString(vendorFile, """
                schemaVersion: 1
                loggers:
                  - name: %s
                    level: WARN
                rules:
                  - id: fixture-noise
                    action: drop
                    logger: %s
                    messageContains: "tick"
                """.formatted(FIXTURE_LOGGER, FIXTURE_LOGGER));

        Process fixtureProcess = launchFixtureProcess(agentJarPath, "--vendor-defaults=" + vendorFile);
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));

        LoggerInfoData atStart = proxy.listLoggers(FIXTURE_LOGGER).get(0);
        assertEquals("WARN", atStart.getEffectiveLevel());
        assertEquals("WARN", atStart.getVendorDefaultLevel());
        assertFalse(atStart.isOverrideActive());
        // doc/specs/rules-need-support.md R5, R7 (issue #440): Logback has no rules yet, so the file's rule is left
        // out (the rest of the file applies) and doctor says so.
        assertTrue(proxy.listRules().isEmpty(), "the vendor rule is left out on Logback");
        assertTrue(proxy.diagnose().stream().anyMatch(finding -> finding.getCheck().equals("rules.not-applied")
                && finding.getSubject().equals("vendor:fixture-noise")));
        assertTrue(proxy.environmentReport().getVendorDefaultsStatus().startsWith("loaded"),
                proxy.environmentReport().getVendorDefaultsStatus());

        proxy.setLogger(FIXTURE_LOGGER, "DEBUG", "e2e-vendor", "SESSION", 0, false);
        assertEquals("DEBUG", proxy.listLoggers(FIXTURE_LOGGER).get(0).getEffectiveLevel());
        proxy.resetLogger(FIXTURE_LOGGER, false);
        assertEquals("WARN", proxy.listLoggers(FIXTURE_LOGGER).get(0).getEffectiveLevel());

        // doc/specs/reset-to-native.md "Testing": native -> vendor round trip over real JMX.
        proxy.resetLogger(FIXTURE_LOGGER, false, true);
        LoggerInfoData toNative = proxy.listLoggers(FIXTURE_LOGGER).get(0);
        assertEquals("INFO", toNative.getEffectiveLevel(), "the framework's own level");
        assertTrue(toNative.isResetToNative());
        assertTrue(proxy.environmentReport().getVendorDefaultsStatus().endsWith(", 1 reset to native"),
                proxy.environmentReport().getVendorDefaultsStatus());
        proxy.resetLogger(FIXTURE_LOGGER, false);
        assertEquals("WARN", proxy.listLoggers(FIXTURE_LOGGER).get(0).getEffectiveLevel());
        assertFalse(proxy.listLoggers(FIXTURE_LOGGER).get(0).isResetToNative());
    }

    /**
     * doc/specs/vendor-defaults-export.md "Testing" -- the {@code none} container round trip: start
     * with a vendor file, add a sticky override, export, then start a second JVM with the exported file
     * and an empty state directory, and find the same levels in effect -- now all from the file. This
     * fixture logs through Logback, which has no rules yet: a sticky drop rule is refused (issue #440, the
     * reproduction over real JMX), and the vendor file's rule is carried through the export untouched.
     */
    @Test
    void exportedVendorDefaults_reproduceTheTunedStateInAFreshJvm(@TempDir Path secondHome) throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");
        String otherLogger = "org.logaperture.agent.it.fixture.Other";
        Path vendorFile = logapertureHome.resolve("vendor-defaults.yaml");
        Files.writeString(vendorFile, """
                schemaVersion: 1
                loggers:
                  - name: %s
                    level: WARN
                rules:
                  - id: fixture-noise
                    action: drop
                    logger: %s
                    messageContains: "tick"
                """.formatted(FIXTURE_LOGGER, FIXTURE_LOGGER));

        Process first = launchFixtureProcess(agentJarPath, "--vendor-defaults=" + vendorFile);
        LevelControlMXBean firstProxy = pollForMxBeanProxy(attachAndConnect(first.pid()));
        firstProxy.setLogger(otherLogger, "DEBUG", "keep this", "STICKY", 0, false);
        firstProxy.setLogger(FIXTURE_LOGGER, "TRACE", null, "SESSION", 0, false); // X2: not exported
        RuntimeException refused = assertThrows(RuntimeException.class, () -> firstProxy.addRuleDrop(otherLogger,
                "heartbeat", false, null, null, false, "INFO", false, 300_000, null, "STICKY", 0));
        Throwable cause = refused instanceof javax.management.RuntimeMBeanException wrapped
                && wrapped.getTargetException() != null ? wrapped.getTargetException() : refused;
        assertTrue(cause instanceof IllegalArgumentException, String.valueOf(cause));
        assertTrue(cause.getMessage().startsWith("Logback ") && cause.getMessage().contains(
                "can't apply a drop rule: rules aren't available on Logback yet."), cause.getMessage());
        assertTrue(firstProxy.listRules().isEmpty(), "nothing stored or listed");
        String exported = firstProxy.exportVendorDefaults();
        assertTrue(exported.contains("id: fixture-noise"), "the vendor's rule survives the export:\n" + exported);
        stopFixtureProcess(first);

        Path exportedFile = logapertureHome.resolve("exported.yaml");
        Files.writeString(exportedFile, exported);
        Process second = launchFixtureProcess(agentJarPath, "--vendor-defaults=" + exportedFile, secondHome);
        LevelControlMXBean secondProxy = pollForMxBeanProxy(attachAndConnect(second.pid()));

        assertTrue(secondProxy.environmentReport().getVendorDefaultsStatus().startsWith("loaded"),
                secondProxy.environmentReport().getVendorDefaultsStatus() + "\n" + exported);
        assertEquals("WARN", secondProxy.listLoggers(FIXTURE_LOGGER).get(0).getVendorDefaultLevel());
        LoggerInfoData other = pollUntilKnown(secondProxy, otherLogger);
        assertEquals("DEBUG", other.getVendorDefaultLevel(), exported);
        assertFalse(other.isOverrideActive(), "it's the file's setting now, not an override");
        assertTrue(secondProxy.listRules().isEmpty(), "left out again, on Logback");
    }

    /**
     * doc/specs/export-round-trip.md "Testing" (issue #107) -- the real round trip: restart the
     * <em>same</em> instance (same state file) with the exported file. Each setting is active
     * once, from the file; the state file no longer holds them; and a later edit to the file
     * takes effect on the next restart.
     */
    @Test
    void restartingTheSameInstanceWithTheExportedFile_takesOverTheStickySettings() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");
        String otherLogger = "org.logaperture.agent.it.fixture.Other";

        Process first = launchFixtureProcess(agentJarPath);
        LevelControlMXBean firstProxy = pollForMxBeanProxy(attachAndConnect(first.pid()));
        firstProxy.setLogger(otherLogger, "DEBUG", null, "STICKY", 0, false);
        String exported = firstProxy.exportVendorDefaults();
        stopFixtureProcess(first);
        assertTrue(exported.contains("stateId: "), exported);

        Path exportedFile = logapertureHome.resolve("exported.yaml");
        Files.writeString(exportedFile, exported);
        Process second = launchFixtureProcess(agentJarPath, "--vendor-defaults=" + exportedFile);
        LevelControlMXBean secondProxy = pollForMxBeanProxy(attachAndConnect(second.pid()));

        LoggerInfoData other = pollUntilKnown(secondProxy, otherLogger);
        assertEquals("DEBUG", other.getVendorDefaultLevel(), exported);
        assertFalse(other.isOverrideActive(), "taken over by the file, not resumed from the state file");
        String stateFile = Files.readString(Path.of(secondProxy.environmentReport().getStateFilePath()));
        assertFalse(stateFile.contains(otherLogger), stateFile);
        stopFixtureProcess(second);

        Files.writeString(exportedFile, exported.replace("level: DEBUG", "level: TRACE"));
        Process third = launchFixtureProcess(agentJarPath, "--vendor-defaults=" + exportedFile);
        LevelControlMXBean thirdProxy = pollForMxBeanProxy(attachAndConnect(third.pid()));

        LoggerInfoData edited = pollUntilKnown(thirdProxy, otherLogger);
        assertEquals("TRACE", edited.getVendorDefaultLevel());
        assertEquals("TRACE", edited.getEffectiveLevel(), "the edit to the file takes effect");
    }

    private static LoggerInfoData pollUntilKnown(LevelControlMXBean proxy, String loggerName) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            List<LoggerInfoData> rows = proxy.listLoggers(loggerName);
            if (!rows.isEmpty()) {
                return rows.get(0);
            }
            Thread.sleep(100);
        }
        throw new AssertionError(loggerName + " never became known");
    }

    /** A rejected file never stops the application: the JVM comes up, nothing from the file applies. */
    @Test
    void rejectedVendorDefaults_leaveTheJvmRunningWithNoVendorSettings() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");
        Path vendorFile = logapertureHome.resolve("broken.yaml");
        Files.writeString(vendorFile, "schemaVersion: 1\nloggers:\n  - name: " + FIXTURE_LOGGER
                + "\n    level: LOUD\n");

        Process fixtureProcess = launchFixtureProcess(agentJarPath, "--vendor-defaults=" + vendorFile);
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));

        LoggerInfoData row = proxy.listLoggers(FIXTURE_LOGGER).get(0);
        assertEquals("INFO", row.getEffectiveLevel());
        assertEquals(null, row.getVendorDefaultLevel());
        assertEquals("rejected (1 error)", proxy.environmentReport().getVendorDefaultsStatus());
        assertTrue(proxy.diagnose().stream().anyMatch(f -> f.getCheck().equals("vendor-defaults.file")
                && f.getSeverity().equals("WARNING")));
    }

    /**
     * Issue #120: the JVM calls {@code premain} once per {@code -javaagent:} entry. The second call must
     * write one line and return -- no failed state-file lock, no failed MBean registration, one banner.
     */
    @Test
    void agentJarListedTwice_startsOnce_andSaysSo() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");
        Path output = logapertureHome.resolve("fixture-output.txt");

        Process fixtureProcess = launchFixtureProcess(
                List.of("-javaagent:" + agentJarPath, "-javaagent:" + agentJarPath), logapertureHome,
                ProcessBuilder.Redirect.to(output.toFile()));
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));
        assertEquals("INFO", pollUntilKnown(proxy, FIXTURE_LOGGER).getEffectiveLevel());

        String log = readOnceBannerWritten(output);
        assertTrue(log.contains("[logaperture] WARN LogAperture is already started in this JVM; ignoring the "
                + "duplicate -javaagent entry."), log);
        assertSingleCleanStart(log);
        assertTrue(proxy.diagnose().stream().anyMatch(f -> "agent.duplicate".equals(f.getCheck())
                && "WARNING".equals(f.getSeverity())), "doctor still flags the duplicate entry");
    }

    /** Issue #120: an attach after {@code premain} (the {@code agentmain} path) is ignored the same way. */
    @Test
    void attachAfterPremain_isIgnored_andSaysSo() throws Exception {
        String agentJarPath = System.getProperty("logaperture.agent.jar");
        assertNotNull(agentJarPath, "system property logaperture.agent.jar must point at the shaded jar");
        Path output = logapertureHome.resolve("fixture-output.txt");

        Process fixtureProcess = launchFixtureProcess(List.of("-javaagent:" + agentJarPath), logapertureHome,
                ProcessBuilder.Redirect.to(output.toFile()));
        LevelControlMXBean proxy = pollForMxBeanProxy(attachAndConnect(fixtureProcess.pid()));

        VirtualMachine vm = VirtualMachine.attach(Long.toString(fixtureProcess.pid()));
        try {
            vm.loadAgent(agentJarPath);
        } finally {
            vm.detach();
        }
        assertEquals("INFO", pollUntilKnown(proxy, FIXTURE_LOGGER).getEffectiveLevel()); // control surface still up

        String log = readOnceBannerWritten(output);
        assertTrue(log.contains("[logaperture] WARN LogAperture is already started in this JVM; ignoring the "
                + "attach request."), log);
        assertSingleCleanStart(log);
    }

    /** The banner follows the MBean registration the caller already polled for, so give it a moment. */
    private static String readOnceBannerWritten(Path output) throws Exception {
        for (int attempt = 0; attempt < 50; attempt++) {
            String log = Files.readString(output);
            if (BANNER.matcher(log).find()) {
                return log;
            }
            Thread.sleep(100);
        }
        return Files.readString(output);
    }

    private static void assertSingleCleanStart(String log) {
        assertEquals(1, BANNER.matcher(log).results().count(), "exactly one startup banner:\n" + log);
        assertFalse(log.contains("already locked"), log);
        assertFalse(log.contains("InstanceLockedException"), log);
        assertFalse(log.contains("failed to register the JMX control surface"), log);
        assertFalse(log.contains("bootstrap failed to start"), log);
    }

    private Process launchFixtureProcess(String agentJarPath) throws Exception {
        return launchFixtureProcess(agentJarPath, null);
    }

    private Process launchFixtureProcess(String agentJarPath, String agentArgs) throws Exception {
        return launchFixtureProcess(agentJarPath, agentArgs, logapertureHome);
    }

    private Process launchFixtureProcess(String agentJarPath, String agentArgs, Path home) throws Exception {
        String agentOption = "-javaagent:" + agentJarPath + (agentArgs == null ? "" : "=" + agentArgs);
        return launchFixtureProcess(List.of(agentOption), home, ProcessBuilder.Redirect.INHERIT);
    }

    private Process launchFixtureProcess(List<String> agentOptions, Path home, ProcessBuilder.Redirect output)
            throws Exception {
        String javaBin = System.getProperty("java.home") + "/bin/java";
        String classpath = System.getProperty("java.class.path");

        List<String> command = new ArrayList<>();
        command.add(javaBin);
        command.addAll(agentOptions);
        command.addAll(List.of(
                "-Dlogaperture.home=" + home,
                "-Dlogaperture.sweep.seconds=1", // so a standing-rule-discovers-a-new-logger test doesn't wait 30s
                "-cp", classpath,
                "org.logaperture.agent.it.FixtureApp"));
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.redirectErrorStream(true);
        // The platform variables would name an instance (issue #260); a build inside a pod must not change the output.
        builder.environment().keySet().removeAll(List.of("WEBSITE_INSTANCE_ID", "KUBERNETES_SERVICE_HOST"));
        builder.redirectOutput(output);
        Process process = builder.start();
        fixtureProcesses.add(process);
        return process;
    }

    /** Signals clean shutdown and waits for full exit -- needed mid-test so a relaunch's instance lock is free. */
    static void stopFixtureProcess(Process process) throws Exception {
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write('\n');
            stdin.flush();
        }
        if (!process.waitFor(5, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }
    }

    static MBeanServerConnection attachAndConnect(long pid) throws Exception {
        // A slow CI runner may start the child JVM before HotSpot's attach
        // listener is ready.
        // A bounded retry here avoids the flaky AttachNotSupportedException
        // that otherwise kills the whole test run (issue #240).
        Exception lastFailure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            try {
                VirtualMachine vm = VirtualMachine.attach(Long.toString(pid));
                try {
                    String connectorAddress = vm.startLocalManagementAgent();
                    JMXServiceURL url = new JMXServiceURL(connectorAddress);
                    JMXConnector connector = JMXConnectorFactory.connect(url);
                    return connector.getMBeanServerConnection();
                } finally {
                    vm.detach();
                }
            } catch (AttachNotSupportedException | IOException e) {
                lastFailure = e;
                if (attempt < 2) {
                    Thread.sleep(1000);
                }
            }
        }
        throw lastFailure;
    }

    static LevelControlMXBean pollForMxBeanProxy(MBeanServerConnection connection) throws Exception {
        for (int attempt = 0; attempt < 100; attempt++) { // up to 10s -- install is async
            if (connection.isRegistered(JmxRegistrar.OBJECT_NAME)) {
                return JMX.newMXBeanProxy(connection, JmxRegistrar.OBJECT_NAME, LevelControlMXBean.class);
            }
            Thread.sleep(100);
        }
        fail("MBean never registered within timeout -- agent install likely failed");
        throw new AssertionError("unreachable");
    }
}
