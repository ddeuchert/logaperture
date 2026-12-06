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

import org.logaperture.core.CapabilityDeniedException;
import org.logaperture.core.ConfirmationRequiredException;

import javax.management.RuntimeMBeanException;
import java.io.InputStream;
import java.io.PrintStream;
import java.util.List;

/**
 * {@code logctl} — the attach-API + local-JMX client for the level-control
 * surface (doc/specs/cli-transport.md). {@link #main} is a thin shell over
 * {@link #run}, which is the testable seam: it returns the process exit
 * code and writes only to the streams it is handed.
 */
public final class Main {

    private Main() {
    }

    public static void main(String[] args) {
        // Stand-ins for the characters a Windows console can't show (issue #190).
        System.exit(run(args, Glyphs.forStdout(System.out), Glyphs.forStderr(System.err)));
    }

    /**
     * The testable / embeddable seam (doc/specs/cli-transport.md "Module
     * scope"): parse {@code args}, act, and return the process exit code,
     * writing only to the streams given. A later in-process renderer (the
     * TUI of §8.3) is a caller of this, exactly like {@link #main}.
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        return run(args, out, err, Connector.REAL);
    }

    static int run(String[] args, PrintStream out, PrintStream err, Connector connector) {
        if (HubCommand.isHub(args)) {
            // doc/specs/hub.md "Administration": the hub on this host, not an agent
            return HubCommand.run(args, out, err, System.in, isTerminal(System.console()), HubConnection.Connector.REAL);
        }
        if (FleetCommand.isFleet(args)) {
            // doc/specs/hub.md "logctl on the hub host": a fleet's settings, through the hub here
            return FleetCommand.run(args, out, err, System.in, isTerminal(System.console()),
                    HubConnection.Connector.REAL);
        }
        if (FanOutRequest.isFanOut(args)) {
            // doc/specs/exec-fan-out.md: the command runs on a target's instances, not on a JVM here
            return FanOut.run(args, out, err, System.in, isTerminal(System.console()));
        }
        return run(args, out, err, connector, System.in, isTerminal(System.console()),
                connector == Connector.REAL ? NoAgent.HUB : NoAgent.NONE);
    }

    /**
     * What to do when discovery finds no agent: on a hub's host the command is likely meant for a fleet (doc/specs/
     * hub.md #17), so it goes to the hub, which asks for the fleet on a terminal.
     */
    @FunctionalInterface
    interface NoAgent {
        /** The exit code, having run the command another way, or {@code null} to report that no JVM was found. */
        Integer instead(String[] args, PrintStream out, PrintStream err, InputStream in, boolean interactive);

        NoAgent NONE = (args, out, err, in, interactive) -> null;

        NoAgent HUB = (args, out, err, in, interactive) -> {
            List<HubDiscovery.Found> hubs = HubDiscovery.SYSTEM.find();
            if (hubs.isEmpty()) {
                return null;
            }
            err.println("No LogAperture agent runs here, but hub " + String.join(", ", hubs.stream()
                    .map(HubDiscovery.Found::name).toList()) + " does: the command goes to a fleet.");
            return FleetCommand.run(args, out, err, in, interactive, HubConnection.Connector.REAL);
        };
    }

    /**
     * Whether a real terminal is attached (doc/specs/pick-jvm.md J8). Before JDK 22 {@code
     * System.console()} is {@code null} unless stdin and stdout are both a terminal; JDK 22 to 24
     * return a console even when either is redirected, and JDK 22 added {@code
     * Console.isTerminal()} to tell the two apart. The build targets release 17, so that method is
     * looked up reflectively; where it doesn't exist, a non-null console is a terminal, as before.
     */
    static boolean isTerminal(Object console) {
        if (console == null) {
            return false;
        }
        try {
            // Looked up on java.io.Console itself: JDK 22's console is a non-public subclass, and a
            // Method taken from that class can't be invoked from here.
            Class<?> type = console instanceof java.io.Console ? java.io.Console.class : console.getClass();
            return (Boolean) type.getMethod("isTerminal").invoke(console);
        } catch (NoSuchMethodException beforeJdk22) {
            return true;
        } catch (ReflectiveOperationException | RuntimeException cannotTell) {
            return false;
        }
    }

    /**
     * The seam a test uses to exercise the confirmation-prompt flow (doc/
     * specs/pattern-level-targeting.md "Confirmation and CLI behavior")
     * through {@code Main} itself, not just directly against {@link
     * Commands#setLogger} -- {@code interactive} is otherwise derived from
     * {@link System#console()}, which is {@code null} in every test/CI
     * environment (a code-review finding: without this seam, {@code
     * MainRunTest} could reach only the "reject, pass --yes" non-interactive
     * branch of that flow, never the interactive prompt-and-read branch
     * production actually exercises on an operator's terminal).
     */
    static int run(String[] args, PrintStream out, PrintStream err, Connector connector, InputStream in,
            boolean interactive) {
        return run(args, out, err, connector, in, interactive, NoAgent.NONE);
    }

    static int run(String[] args, PrintStream out, PrintStream err, Connector connector, InputStream in,
            boolean interactive, NoAgent noAgent) {
        Invocation invocation;
        try {
            invocation = Parser.parse(args, interactive);
        } catch (CliError e) {
            err.println(e.getMessage());
            if (e.exitCode() == CliError.USAGE) {
                err.println();
                err.print(HelpText.afterUsageError(Parser.commandWords(args)));
            }
            return e.exitCode();
        }

        if (invocation.help()) {
            HelpText.Answer answer = HelpText.help(invocation.helpWords());
            if (!answer.known()) {
                err.print(answer.text());
                return CliError.USAGE;
            }
            out.print(answer.text());
            return CliError.OK;
        }
        if (invocation.version()) {
            out.println("logctl " + version());
            return CliError.OK;
        }

        // cli-transport.md "When logctl asks": with --json or --yes, everything after parsing runs as it does
        // without a terminal. Decided here, so no command has to remember it. That includes the question of
        // which JVM (pick-jvm.md J1).
        boolean mayAsk = interactive && !invocation.neverAsk();
        Prompter jvmQuestion = mayAsk ? new Prompter(in, err) : null;
        try {
            if (invocation.command() instanceof Standalone standalone) {
                return standalone.run(invocation.pid(), out, err, jvmQuestion, connector);
            }
            try (ControlPlane controlPlane = connector.connect(invocation.pid(), jvmQuestion)) {
                return invocation.command().run(controlPlane.mbean(), out, err, in, mayAsk);
            }
        } catch (CliError e) {
            if (e instanceof Discovery.NothingHere && invocation.pid() == null
                    && !(invocation.command() instanceof Standalone)) {
                Integer viaHub = noAgent.instead(args, out, err, in, interactive);
                if (viaHub != null) {
                    return viaHub;
                }
            }
            err.println(e.getMessage());
            return e.exitCode();
        } catch (Exception e) {
            Failure failure = failureOf(e);
            if (invocation.debug() && failure.exitCode() == CliError.UNEXPECTED) {
                e.printStackTrace(err);
            }
            err.println(failure.message());
            return failure.exitCode();
        }
    }

    /** What {@code logctl} prints for a failed operation, and the exit code it returns. */
    record Failure(int exitCode, String message) {
    }

    /**
     * Maps a failed operation to its message and exit code -- shared by {@link #run} and by a command
     * that keeps going after one of several operations fails (doc/specs/guided-add-rule.md G10).
     *
     * <p>The real transport is a {@code JMX.newMXBeanProxy} (AgentConnection), and
     * MBeanServerInvocationHandler unwraps a RuntimeMBeanException back to the original unchecked
     * exception before rethrowing it, so an operation's own exception normally arrives here directly;
     * the still-wrapped form is unwrapped too, as a defensive fallback in case some invocation path (a
     * future non-proxy MBean access, a different JDK's unwrapping behavior) hands it back wrapped.
     */
    static Failure failureOf(Throwable failure) {
        Throwable t = failure instanceof RuntimeMBeanException wrapped && wrapped.getTargetException() != null
                ? wrapped.getTargetException()
                : failure;
        if (t instanceof CliError e) {
            return new Failure(e.exitCode(), e.getMessage());
        }
        if (t instanceof CapabilityDeniedException denied) {
            return new Failure(CliError.REFUSED, "Refused: this JVM's policy does not grant " + denied.capability()
                    + ".");
        }
        if (t instanceof ConfirmationRequiredException) {
            // logctl's own setLogger flow always resolves confirmed=true (a typed "y" or --yes) before
            // it ever calls the server for real (doc/specs/pattern-level-targeting.md "Confirmation and
            // CLI behavior") -- reaching here means a race between the preview and the apply call, or
            // a bug, not a usage mistake. Reported plainly rather than as a raw stack trace.
            return new Failure(CliError.UNEXPECTED, "logctl: " + messageOf(t));
        }
        if (t instanceof IllegalArgumentException) {
            // Bad-argument validation done server-side (e.g. NameFilter's grammar) is still a usage
            // error (doc/specs/cli-transport.md "is a usage error naming the problem"), not an
            // unexpected failure, even though it only surfaces after a successful parse -- the
            // command itself was well-formed, so there's no usage block to print alongside it.
            return new Failure(CliError.USAGE, "logctl: " + messageOf(t));
        }
        return new Failure(CliError.UNEXPECTED, "logctl: " + messageOf(t));
    }

    private static String messageOf(Throwable t) {
        return t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName();
    }

    /** Package-visible: {@code Commands.env} stitches this into the environment report alongside the agent's own version. */
    static String version() {
        String v = Main.class.getPackage().getImplementationVersion();
        return v != null ? v : "dev";
    }
}
