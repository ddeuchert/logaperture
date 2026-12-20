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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Runs the platform tools fan-out uses ({@code kubectl}, {@code az}, {@code ssh}) and collects what they print
 * (doc/specs/exec-fan-out.md). Tests replace it with stand-ins.
 */
interface ProcessRunner {

    /**
     * What a tool printed and how it ended.
     *
     * @param exitCode the tool's exit code, or {@code null} when it was stopped (time limit, Ctrl-C)
     * @param stdout   its standard output
     * @param stderr   its standard error
     * @param timedOut whether it ran out of time
     */
    record Result(Integer exitCode, String stdout, String stderr, boolean timedOut) {
    }

    /** Nothing new is started: the run is stopping (Ctrl-C). */
    final class Stopped extends RuntimeException {
        Stopped() {
            super("stopped", null, false, false);
        }
    }

    /** The tool isn't installed or isn't on the {@code PATH}. */
    final class NotFound extends RuntimeException {
        NotFound(String tool, Throwable cause) {
            super(tool, cause);
        }

        String tool() {
            return getMessage();
        }
    }

    /**
     * Runs {@code command} to completion or until {@code timeout}, then stops it.
     *
     * @param environment variables added to this process's environment
     * @throws NotFound when the command's program can't be started
     */
    Result run(List<String> command, Map<String, String> environment, Duration timeout);

    /**
     * As above, with {@code input} written to the command's standard input, then closed. The App Service remote
     * command goes this way: on standard input no client-side quoting applies (issue #447).
     */
    default Result run(List<String> command, Map<String, String> environment, Duration timeout, String input) {
        throw new UnsupportedOperationException("this runner doesn't send standard input");
    }

    /**
     * A tool left running in the background, such as the {@code az} tunnel to an App Service instance.
     */
    interface Background {

        /** Whether it is still running. */
        boolean isAlive();

        /** What it has printed so far, both streams together. */
        String output();

        /** Stops it and anything it started. */
        void stop();
    }

    /**
     * Starts {@code command} and leaves it running.
     *
     * @throws NotFound when the command's program can't be started
     * @throws Stopped  when {@link #stopAll} has been called
     */
    Background start(List<String> command);

    /** Stops every tool still running, for Ctrl-C. */
    void stopAll();

    ProcessRunner REAL = new Real();

    /** Runs each command as a child process. */
    final class Real implements ProcessRunner {

        private final Set<Process> running = ConcurrentHashMap.newKeySet();
        /** Guards {@link #stopping} and registering a new process, so none starts unseen by {@link #stopAll}. */
        private final Object lock = new Object();
        private boolean stopping;

        /** Starts the process and registers it, unless the run is stopping. */
        private Process launch(ProcessBuilder builder, String program) {
            synchronized (lock) {
                if (stopping) {
                    throw new Stopped();
                }
                try {
                    Process process = builder.start();
                    running.add(process);
                    return process;
                } catch (IOException e) {
                    throw new NotFound(program, e);
                }
            }
        }

        private boolean stopping() {
            synchronized (lock) {
                return stopping;
            }
        }

        @Override
        public Result run(List<String> command, Map<String, String> environment, Duration timeout) {
            return run(command, environment, timeout, null);
        }

        @Override
        public Result run(List<String> command, Map<String, String> environment, Duration timeout, String input) {
            ProcessBuilder builder = new ProcessBuilder(command).redirectInput(ProcessBuilder.Redirect.PIPE);
            builder.environment().putAll(environment);
            Process process;
            try {
                process = launch(builder, command.get(0));
            } catch (Stopped e) {
                return new Result(null, "", "", false);
            }
            try {
                Drain stdout = new Drain(process.getInputStream());
                Drain stderr = new Drain(process.getErrorStream());
                feed(process, input);
                boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
                if (!finished) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    process.waitFor(5, TimeUnit.SECONDS);
                }
                String out = stdout.text();
                String err = stderr.text();
                if (!finished) {
                    return new Result(null, out, err, true);
                }
                return new Result(stopping() ? null : process.exitValue(), out, err, false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
                return new Result(null, "", "", false);
            } finally {
                running.remove(process);
            }
        }

        @Override
        public Background start(List<String> command) {
            Process process = launch(new ProcessBuilder(command).redirectErrorStream(true), command.get(0));
            try {
                process.getOutputStream().close();
            } catch (IOException ignored) {
                // nothing to write anyway
            }
            Drain output = new Drain(process.getInputStream());
            return new Background() {
                @Override
                public boolean isAlive() {
                    return process.isAlive();
                }

                @Override
                public String output() {
                    return output.soFar();
                }

                @Override
                public void stop() {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                    running.remove(process);
                }
            };
        }

        @Override
        public void stopAll() {
            synchronized (lock) {
                stopping = true;
            }
            for (Process process : running) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
        }
    }

    /** Reads one of a child's streams to the end on its own thread, so a full pipe never blocks the child. */
    /**
     * Writes {@code input} to the process's standard input and closes it, on a thread of its own: a command that
     * doesn't read it yet (ssh still logging in) must not hold up the time limit, which starts at once. When the
     * process is stopped, its end of the pipe closes and the write ends with it.
     */
    private static void feed(Process process, String input) {
        java.io.OutputStream stdin = process.getOutputStream();
        if (input == null) {
            try {
                stdin.close();
            } catch (IOException e) {
                // already gone
            }
            return;
        }
        byte[] bytes = input.getBytes(StandardCharsets.UTF_8);
        Runnable writeAndClose = () -> {
            try (stdin) {
                stdin.write(bytes);
            } catch (IOException e) {
                // it ended or was stopped before reading it all; its exit code and output say why
            }
        };
        Thread writer = new Thread(writeAndClose, "logctl-fan-out-stdin");
        writer.setDaemon(true);
        writer.start();
    }

    final class Drain {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        private final Thread thread;

        Drain(InputStream stream) {
            Runnable readToEnd = () -> {
                try (stream) {
                    stream.transferTo(bytes);
                } catch (IOException closedWhenStopped) {
                    // the child was stopped: keep what arrived
                }
            };
            thread = new Thread(readToEnd, "logctl-fan-out-drain");
            thread.setDaemon(true);
            thread.start();
        }

        String soFar() {
            synchronized (bytes) {
                return bytes.toString(StandardCharsets.UTF_8);
            }
        }

        String text() throws InterruptedException {
            thread.join(5_000);
            synchronized (bytes) {
                return bytes.toString(StandardCharsets.UTF_8);
            }
        }
    }
}
