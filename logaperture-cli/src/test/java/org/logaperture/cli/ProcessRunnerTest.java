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
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link ProcessRunner.Real}, with {@code sh} standing in for the platform tools. */
@DisabledOnOs(OS.WINDOWS)
class ProcessRunnerTest {

    private final ProcessRunner runner = new ProcessRunner.Real();

    /**
     * Review of #447: standard input that the command doesn't read (ssh still logging in), larger than a pipe holds,
     * must not hold up the time limit.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void inputTheCommandNeverReads_doesNotHoldUpTheTimeLimit() {
        String twoMegabytes = "x".repeat(2 * 1024 * 1024);
        long started = System.nanoTime();

        ProcessRunner.Result result = new ProcessRunner.Real().run(List.of("sleep", "30"), Map.of(),
                Duration.ofMillis(500), twoMegabytes);

        assertTrue(result.timedOut());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).compareTo(Duration.ofSeconds(10)) < 0,
                "ended near its limit, not when sleep did");
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void inputIsWrittenToTheCommand() {
        ProcessRunner.Result result = new ProcessRunner.Real().run(List.of("sh", "-s"), Map.of(),
                Duration.ofSeconds(30), "echo read it\n");

        assertEquals(0, result.exitCode());
        assertEquals("read it\n", result.stdout());
    }

    @Test
    void collectsBothStreamsAndTheExitCode() {
        ProcessRunner.Result result = runner.run(List.of("sh", "-c", "echo out; echo \"$EXTRA\" >&2; exit 3"),
                Map.of("EXTRA", "err"), Duration.ofSeconds(30));

        assertEquals(3, result.exitCode());
        assertEquals("out\n", result.stdout());
        assertEquals("err\n", result.stderr());
        assertFalse(result.timedOut());
    }

    @Test
    void stopsAToolThatRunsOutOfTime() {
        long start = System.nanoTime();
        ProcessRunner.Result result = runner.run(List.of("sh", "-c", "echo started; sleep 30"), Map.of(),
                Duration.ofMillis(300));

        assertTrue(result.timedOut());
        assertNull(result.exitCode());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(10)) < 0);
    }

    @Test
    void nothingStartsAfterStopAll() {
        ProcessRunner.Real stopping = new ProcessRunner.Real();
        stopping.stopAll();

        assertNull(stopping.run(List.of("sh", "-c", "echo hi"), Map.of(), Duration.ofSeconds(5)).exitCode());
        assertThrows(ProcessRunner.Stopped.class, () -> stopping.start(List.of("sh", "-c", "sleep 30")));
    }

    @Test
    void aMissingToolIsNotFound() {
        ProcessRunner.NotFound e = assertThrows(ProcessRunner.NotFound.class,
                () -> runner.run(List.of("logaperture-no-such-tool"), Map.of(), Duration.ofSeconds(5)));
        assertEquals("logaperture-no-such-tool", e.tool());
    }
}
