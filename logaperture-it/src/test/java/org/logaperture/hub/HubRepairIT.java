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
package org.logaperture.hub;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.logaperture.hub.protocol.Messages;
import org.logaperture.hub.protocol.Setting;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * doc/specs/hub.md slice 6: backup, compare and restore through the real {@code logctl}, attached to a real hub in this
 * JVM, so the repair results cross JMX as they will in use.
 */
class HubRepairIT {

    @TempDir
    Path scratch;

    private TestHub testHub;

    @BeforeEach
    void start() throws Exception {
        testHub = TestHub.start(scratch);
    }

    @AfterEach
    void stop() {
        testHub.close();
    }

    @Test
    void aBackupComesBackThroughLogctl() throws Exception {
        Nodes.Responder ignored = reply -> { };
        testHub.hub.nodes().join("127.0.0.1", TestHub.TOKEN, new Messages.Join("Orders", "n-1", "r-1", "n-1", "1.1.0",
                "21", "agent", "none", List.of("jul"), List.of("levels")).toJson(), ignored);
        Setting debug = new Setting("s-1", Setting.Kind.LEVEL, "com.acme", "DEBUG", null, null, 0, false,
                Setting.Tier.STICKY, null, "incident 42", "alice", System.currentTimeMillis());
        testHub.hub.saveFleet("Orders", List.of(debug));

        Path backup = scratch.resolve("hub.backup");
        Ran made = logctl("hub", "backup", "--out", backup.toString());
        assertEquals(0, made.exitCode(), made.stdout() + made.stderr());
        assertTrue(made.stdout().startsWith("Backup of 1 fleet written to " + backup), made.stdout());

        testHub.hub.saveFleet("Orders", List.of());
        Ran compared = logctl("hub", "compare", backup.toString());
        assertEquals(0, compared.exitCode(), compared.stdout() + compared.stderr());
        assertEquals("Fleet Orders:\n  + level DEBUG on com.acme (sticky)\n", compared.stdout());

        Ran restored = logctl("hub", "restore", backup.toString(), "--yes", "--reason", "undo");
        assertEquals(0, restored.exitCode(), restored.stdout() + restored.stderr());
        assertTrue(restored.stdout().endsWith("Done.\n"), restored.stdout());
        Storage.Fleet orders = new Storage(testHub.storage).readFleet("Orders");
        assertEquals(3, orders.revision());
        assertEquals(1, orders.settings().size());

        Ran delete = logctl("--json", "hub", "delete-fleet", "Orders", "--yes");
        assertEquals(2, delete.exitCode(), "a node is connected:\n" + delete.stdout() + delete.stderr());
        assertTrue(delete.stderr().contains("1 connected node"), delete.stderr());
    }

    private record Ran(int exitCode, String stdout, String stderr) {
    }

    private Ran logctl(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java")
                .toString(), "-Dlogaperture.home=" + scratch.resolve("cli-home"), "-jar",
                System.getProperty("logaperture.cli.jar")));
        command.addAll(List.of(args));
        command.addAll(List.of("--pid", Long.toString(ProcessHandle.current().pid())));
        Path out = Files.createTempFile(scratch, "logctl", ".out");
        Path err = Files.createTempFile(scratch, "logctl", ".err");
        Process process = new ProcessBuilder(command).redirectOutput(out.toFile()).redirectError(err.toFile())
                .start();
        assertTrue(process.waitFor(90, TimeUnit.SECONDS), "logctl timed out");
        return new Ran(process.exitValue(), Files.readString(out), Files.readString(err));
    }
}
