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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.core.Capability;
import org.logaperture.core.CapabilityDeniedException;

import javax.management.RuntimeMBeanException;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Exit-code contract from doc/specs/cli-transport.md "Output and exit codes", driven through a fake {@link Connector}. */
class MainRunTest {

    private final ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    private final ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    private final PrintStream out = new PrintStream(outBytes, true, StandardCharsets.UTF_8);
    private final PrintStream err = new PrintStream(errBytes, true, StandardCharsets.UTF_8);

    private String out() {
        return outBytes.toString(StandardCharsets.UTF_8);
    }

    private String err() {
        return errBytes.toString(StandardCharsets.UTF_8);
    }

    private int run(String[] args, Connector connector) {
        return Main.run(args, out, err, connector);
    }

    private static Connector connectorFor(FakeLevelControlMXBean mbean) {
        return explicitPid -> new ControlPlane() {
            @Override
            public org.logaperture.control.jmx.LevelControlMXBean mbean() {
                return mbean;
            }

            @Override
            public void close() {
            }
        };
    }

    private static Connector connectorThrowing(CliError error) {
        return explicitPid -> {
            throw error;
        };
    }

    @Test
    void helpIsExitZeroOnStdout() {
        assertEquals(0, run(new String[] {"--help"}, unusableConnector()));
        assertTrue(out().contains("Usage:"));
        assertTrue(err().isEmpty());
    }

    @Test
    void helpForACommandIsThatTopicOnStdout() {
        assertEquals(0, run(new String[] {"help", "add", "rule"}, unusableConnector()));
        assertTrue(out().startsWith("logctl add rule — "));
        assertTrue(err().isEmpty());
    }

    @Test
    void helpAfterACommandNeverContactsAJvm() {
        assertEquals(0, run(new String[] {"set", "logger", "com.acme", "--help"}, unusableConnector()));
        assertTrue(out().startsWith("logctl set logger — "));
    }

    @Test
    void helpForAnUnknownCommandIsUsageExitTwo() {
        assertEquals(2, run(new String[] {"help", "frobnicate"}, unusableConnector()));
        assertTrue(err().startsWith("No command 'frobnicate'."));
        assertTrue(out().isEmpty());
    }

    @Test
    void usageErrorShowsOnlyThatCommandsForms() {
        assertEquals(2, run(new String[] {"set", "logger", "com.acme", "LOUD"}, unusableConnector()));
        assertTrue(err().contains("Unknown level 'LOUD'"));
        assertTrue(err().contains("logctl set logger <target>"));
        assertTrue(err().contains("Run 'logctl help set logger' for more."));
        assertFalse(err().contains("Usage:"));
    }

    @Test
    void versionIsExitZero() {
        assertEquals(0, run(new String[] {"--version"}, unusableConnector()));
        assertTrue(out().startsWith("logctl "));
    }

    @Test
    void noArgumentsIsUsageExitTwoWithHelpOnStderr() {
        assertEquals(2, run(new String[] {}, unusableConnector()));
        assertTrue(err().contains("No command given."));
        assertTrue(err().contains("Usage:"));
    }

    @Test
    void unparseableDurationIsUsageExitTwo() {
        assertEquals(2, run(new String[] {"set", "logger", "com.acme", "DEBUG", "for", "soon"}, unusableConnector()));
        assertTrue(err().contains("Unparseable duration"));
    }

    @Test
    void noCandidateJvmIsExitThree() {
        assertEquals(3, run(new String[] {"status"}, connectorThrowing(
                new CliError(CliError.NO_JVM, "No LogAperture-enabled JVM found."))));
        assertTrue(err().contains("No LogAperture-enabled JVM found."));
    }

    @Test
    void ambiguousIsExitFour() {
        assertEquals(4, run(new String[] {"status"}, connectorThrowing(
                new CliError(CliError.AMBIGUOUS, "Several candidates — pass --pid <n>."))));
    }

    @Test
    void attachDeniedIsExitFive() {
        assertEquals(5, run(new String[] {"status"}, connectorThrowing(
                new CliError(CliError.ATTACH_DENIED, "Can't attach to PID 42 — run as its owner or root."))));
    }

    @Test
    void capabilityDenialIsExitSixAndNamesTheCapability() {
        // The real transport (AgentConnection's JMX.newMXBeanProxy) unwraps a
        // RuntimeMBeanException and rethrows the original exception directly
        // -- CapabilityDeniedException arrives here unwrapped, not as this
        // wrapped shape. Covered for real by capabilityDenialUnwrappedIsExitSix
        // below; kept here as coverage of the defensive fallback in Main's
        // RuntimeMBeanException catch, in case some path does still wrap it.
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.throwOnNextCall = new RuntimeMBeanException(new CapabilityDeniedException(Capability.LEVEL_RAISE));

        assertEquals(6, run(new String[] {"set", "logger", "com.acme", "DEBUG"}, connectorFor(mbean)));
        assertTrue(err().contains("Refused: this JVM's policy does not grant LEVEL_RAISE."), err());
    }

    @Test
    void capabilityDenialUnwrappedIsExitSix() {
        // What the real proxy transport actually hands back (see the comment
        // above) -- a bare CapabilityDeniedException, never wrapped.
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.throwOnNextCall = new CapabilityDeniedException(Capability.LEVEL_RAISE);

        assertEquals(6, run(new String[] {"set", "logger", "com.acme", "DEBUG"}, connectorFor(mbean)));
        assertTrue(err().contains("Refused: this JVM's policy does not grant LEVEL_RAISE."), err());
    }

    @Test
    void invalidFilterFromTheServerIsExitTwoNotOne() {
        // What the real proxy transport actually hands back -- a bare
        // IllegalArgumentException, never wrapped (see the comment on
        // capabilityDenialIsExitSixAndNamesTheCapability above). A NameFilter
        // rejection is server-side validation of a bad argument, not an
        // unexpected failure -- doc/specs/cli-transport.md's "usage error
        // naming the problem" applies here too, even though it only surfaces
        // after the command itself parsed successfully.
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.throwOnNextCall = new IllegalArgumentException("invalid filter 'org.*apache': bad");

        assertEquals(2, run(new String[] {"list", "loggers", "org.*apache"}, connectorFor(mbean)));
        assertTrue(err().contains("logctl: invalid filter 'org.*apache': bad"), err());
    }

    @Test
    void invalidFilterWrappedIsStillExitTwo() {
        // Coverage of the defensive fallback in Main's RuntimeMBeanException
        // catch, in case some path does still hand this back wrapped.
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.throwOnNextCall =
                new RuntimeMBeanException(new IllegalArgumentException("invalid filter 'org.*apache': bad"));

        assertEquals(2, run(new String[] {"list", "loggers", "org.*apache"}, connectorFor(mbean)));
        assertTrue(err().contains("logctl: invalid filter 'org.*apache': bad"), err());
    }

    @Test
    void anyOtherServerExceptionIsExitOne() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.throwOnNextCall = new RuntimeMBeanException(new IllegalStateException("boom"));

        assertEquals(1, run(new String[] {"status"}, connectorFor(mbean)));
        assertTrue(err().contains("logctl: boom"));
    }

    @Test
    void unexpectedClientExceptionIsExitOne() {
        Connector broken = explicitPid -> {
            throw new IllegalStateException("attach layer blew up");
        };
        assertEquals(1, run(new String[] {"status"}, broken));
        assertTrue(err().contains("logctl: attach layer blew up"));
    }

    @Test
    void happyPathReturnsTheCommandsExitCode() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.loggers = List.of(new LoggerInfoData("a", "INFO", "INFO", false, null, null, null, null));
        assertEquals(0, run(new String[] {"list", "loggers", "--show-all"}, connectorFor(mbean)));
        assertTrue(out().contains("LOGGER"));
    }

    // --- handler <name> AUTO (doc/specs/handler-floor-control.md "AUTO handler level", issue #20) --------------

    @Test
    void handlerAuto_dispatchesToSetHandlerAuto_notSetHandlerLevel() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.setHandlerAutoResult = new org.logaperture.control.jmx.HandlerLevelOverrideData(
                "CONSOLE", "DEBUG", "AUTO", null, "2026-09-12T00:00:00Z", "jmx", "SESSION", null, List.of());

        assertEquals(0, run(new String[] {"set", "handler", "CONSOLE", "AUTO"}, connectorFor(mbean)));

        assertEquals(1, mbean.setHandlerAutoCalls.size());
        Object[] call = mbean.setHandlerAutoCalls.get(0); // {handlerRef, reason, tier, forSeconds}
        assertEquals("CONSOLE", call[0]);
        assertEquals("FOR", call[2], "a bare AUTO defaults to 'for 4h', same as every other tier grammar here");
        assertEquals(java.time.Duration.ofHours(4).toSeconds(), call[3]);
        assertEquals(0, mbean.setHandlerLevelCalls.size(), "must not be parsed as a literal level named AUTO");
        assertTrue(out().contains("AUTO"), out());
    }

    @Test
    void handlerAuto_isCaseInsensitiveAndAcceptsATierAndAReason() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.setHandlerAutoResult = new org.logaperture.control.jmx.HandlerLevelOverrideData(
                "CONSOLE", "TRACE", "AUTO", "INC-1", "2026-09-12T00:00:00Z", "jmx", "STICKY", null, List.of());

        assertEquals(0, run(new String[] {"set", "handler", "CONSOLE", "auto", "sticky", "--reason", "INC-1"},
                connectorFor(mbean)));

        Object[] call = mbean.setHandlerAutoCalls.get(0);
        assertEquals("CONSOLE", call[0]);
        assertEquals("INC-1", call[1]);
        assertEquals("STICKY", call[2]);
    }

    @Test
    void handlerAuto_adapterHasNothingToTrack_printsTheNoOpNote() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.setHandlerAutoResult = null; // no level of its own, or nothing active to track yet

        assertEquals(0, run(new String[] {"set", "handler", "CONSOLE", "AUTO"}, connectorFor(mbean)));

        assertTrue(out().contains("nothing to change"), out());
    }

    // --- setLogger on a pattern: the confirmation-prompt flow through Main itself (doc/specs/
    // pattern-selection-semantics.md "Confirmation and CLI behavior") -----------------------

    @Test
    void patternWithoutYes_nonInteractive_isUsageErrorNamingTheFix() {
        // The default 4-arg run() derives `interactive` from System.console(),
        // which is null in this (and every) test/CI environment -- so this
        // is reachable through the production entry point as-is, unlike the
        // interactive prompt-and-read test below.
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();

        assertEquals(2, run(new String[] {"set", "logger", "*.acme", "DEBUG"}, connectorFor(mbean)));

        String error = err();
        assertTrue(error.contains("--yes"), error);
        assertFalse(error.contains("standing rule"), error);
        assertEquals(0, mbean.setLevelCalls.size(), "must not have called the server at all");
    }

    @Test
    void trailingWildcard_nonInteractive_isUsageErrorAndDoesReachTheServer() {
        // Rejected server-side (doc/specs/pattern-selection-semantics.md,
        // Decision #5) -- unlike a leading-star target, the CLI never
        // previews this shape at all, so the call still reaches the fake
        // (and its own trailing-wildcard rejection) directly.
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();

        assertEquals(2, run(new String[] {"set", "logger", "org.acme.*", "DEBUG"}, connectorFor(mbean)));

        String error = err();
        assertTrue(error.contains("trailing wildcard"), error);
        assertEquals(1, mbean.setLevelCalls.size());
    }

    @Test
    void patternWithoutYes_interactive_picksAMatchAndAppliesToIt() {
        // Code-review finding: without the 6-arg run(..., in, interactive)
        // seam below, no test could reach this branch through Main at all --
        // `interactive` has no other injection point than System.console().
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.loggers = List.of(
                new LoggerInfoData("org.acme.Worker", "INFO", "INFO", false, null, null, null, null),
                new LoggerInfoData("org.acme.batch.Worker", "INFO", "INFO", false, null, null, null, null));
        mbean.setLevelResult = new org.logaperture.control.jmx.SetLevelResultData(
                List.of(new org.logaperture.control.jmx.LevelOverrideData(
                        "org.acme.Worker", "DEBUG", null, "2026-09-13T00:00:00Z", "jmx", "STICKY",
                        null)),
                List.of());
        java.io.InputStream typed = new java.io.ByteArrayInputStream("1\n".getBytes(StandardCharsets.UTF_8));

        int exitCode = Main.run(new String[] {"set", "logger", "*.Worker", "DEBUG", "sticky"}, out, err,
                connectorFor(mbean), typed, true);

        assertEquals(0, exitCode);
        assertTrue(out().contains("Which? (e.g. 1,3 or 1-2 or all, Enter to cancel, or type to narrow)"), out());
        assertTrue(out().contains("org.acme.Worker → DEBUG"), out());
        Object[] call = mbean.setLevelCalls.get(0); // {target, level, reason, tier, forSeconds, confirmed}
        assertEquals("org.acme.Worker", call[0], "the picked exact name, not the pattern");
        assertEquals(true, call[5]);
    }

    @Test
    void patternWithoutYes_interactive_cancelledPickAppliesNothing() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.loggers = List.of(
                new LoggerInfoData("org.acme.Worker", "INFO", "INFO", false, null, null, null, null),
                new LoggerInfoData("org.acme.batch.Worker", "INFO", "INFO", false, null, null, null, null));
        java.io.InputStream enter = new java.io.ByteArrayInputStream("\n".getBytes(StandardCharsets.UTF_8));

        int exitCode = Main.run(new String[] {"set", "logger", "*.Worker", "DEBUG"}, out, err,
                connectorFor(mbean), enter, true);

        assertEquals(0, exitCode);
        assertTrue(out().contains("Not applied."), out());
        assertEquals(0, mbean.setLevelCalls.size(), "cancelling the pick must never call the server");
    }

    // --- cli-transport.md "When logctl asks": --json and --yes run as if there were no terminal --------

    @ParameterizedTest
    @ValueSource(strings = {
            // complete commands that would ask on a terminal
            "set logger *.Worker DEBUG",
            "add rule drop *.Worker --message-contains boom",
            "apply recipe io.undertow:sessions",
            // incomplete commands, which would start guided mode on a terminal
            "set",
            "set logger",
            "add rule",
            "alter rule r1",
            "apply recipe",
            "reset",
            "list"})
    void withJson_onATerminal_nothingIsAsked_norReadFromInput(String command) {
        FakeLevelControlMXBean mbean = withTwoWorkers();
        UnreadableInput input = new UnreadableInput();

        int exitCode = Main.run((command + " --json").split(" "), out, err, connectorFor(mbean), input, true);

        assertEquals(CliError.USAGE, exitCode, err());
        assertEquals("", out(), "standard output carries JSON or nothing");
        assertFalse(input.wasRead, "must not wait for an answer");
        assertEquals(0, mbean.setLevelCalls.size(), "must not have changed anything");
    }

    @Test
    void patternWithJson_onATerminal_namesYesAsTheFix() {
        assertEquals(CliError.USAGE, Main.run(new String[] {"set", "logger", "*.Worker", "DEBUG", "--json"}, out,
                err, connectorFor(withTwoWorkers()), new UnreadableInput(), true));

        assertTrue(err().contains("--yes"), err());
    }

    @Test
    void patternWithJsonAndYes_onATerminal_printsOnlyTheJson() {
        FakeLevelControlMXBean mbean = withTwoWorkers();
        UnreadableInput input = new UnreadableInput();

        int exitCode = Main.run(new String[] {"set", "logger", "*.Worker", "DEBUG", "--json", "--yes"}, out, err,
                connectorFor(mbean), input, true);

        assertEquals(CliError.OK, exitCode, err());
        assertTrue(out().startsWith("{"), out());
        assertEquals(1, out().lines().count(), out());
        assertFalse(input.wasRead);
        assertEquals(1, mbean.setLevelCalls.size());
    }

    private static FakeLevelControlMXBean withTwoWorkers() {
        FakeLevelControlMXBean mbean = new FakeLevelControlMXBean();
        mbean.loggers = List.of(
                new LoggerInfoData("org.acme.Worker", "INFO", "INFO", false, null, null, null, null),
                new LoggerInfoData("org.acme.batch.Worker", "INFO", "INFO", false, null, null, null, null));
        return mbean;
    }

    /** Standard input that records being read, then reports end of input so a question can't block. */
    private static final class UnreadableInput extends java.io.InputStream {
        private boolean wasRead;

        @Override
        public int read() {
            wasRead = true;
            return -1;
        }
    }

    /** A connector that must not be reached (help/version/usage paths never open a connection). */
    private static Connector unusableConnector() {
        return explicitPid -> {
            throw new AssertionError("connector should not have been called");
        };
    }

    @Test
    void withNoAgentHereTheCommandMayGoToAHub() {
        // doc/specs/hub.md #17: on a hub's host, a change without --fleet goes to the hub, which asks for the fleet
        Connector noAgent = connectorThrowing(new Discovery.NothingHere("No running JVM with the agent."));
        java.util.List<String> handedOver = new java.util.ArrayList<>();
        Main.NoAgent toHub = (args, o, e, in, interactive) -> {
            handedOver.add(String.join(" ", args));
            return CliError.MIXED;
        };
        String[] args = {"set", "logger", "com.acme", "DEBUG"};
        assertEquals(CliError.MIXED, Main.run(args, out, err, noAgent, System.in, false, toHub));
        assertEquals(java.util.List.of("set logger com.acme DEBUG"), handedOver);
        assertEquals("", err(), "the hub path says what it does; no 'no JVM' as well");

        Main.NoAgent noHub = (a, o, e, in, interactive) -> null;
        assertEquals(CliError.NO_JVM, Main.run(args, out, err, noAgent, System.in, false, noHub));
        assertTrue(err().contains("No running JVM with the agent."));

        String[] withPid = {"--pid", "42", "set", "logger", "com.acme", "DEBUG"};
        assertEquals(CliError.NO_JVM, Main.run(withPid, out, err, noAgent, System.in, false, toHub),
                "--pid named a JVM: not a hub's business");
        assertEquals(1, handedOver.size());

        Connector waitingHere = connectorThrowing(new CliError(CliError.NO_JVM, "No LogAperture-enabled JVM is "
                + "ready.\nPID 7 is waiting for the application to set up java.util.logging."));
        assertEquals(CliError.NO_JVM, Main.run(args, out, err, waitingHere, System.in, false, toHub),
                "a LogAperture JVM is here, just not ready: its hint, not a fleet");
        assertTrue(err().contains("PID 7 is waiting"), err());
        assertEquals(1, handedOver.size());
    }
}
