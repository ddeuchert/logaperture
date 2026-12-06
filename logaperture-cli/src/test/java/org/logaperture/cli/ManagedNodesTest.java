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

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/hub.md S6, #13: a managed node is refused with exit 6, naming its fleet and hub. */
class ManagedNodesTest {

    private static final String KEYWORDS = "fleet KeywordService on hub 10.1.0.4:443";
    private final Map<Long, Discovery.Probe> jvms = new LinkedHashMap<>();

    @Test
    void theMarkersNameTheFleetAndHub() {
        Properties properties = new Properties();
        assertEquals(null, ManagedNodes.managedBy(properties));
        properties.setProperty(ManagedNodes.FLEET_PROPERTY, "KeywordService");
        properties.setProperty(ManagedNodes.HUB_PROPERTY, "10.1.0.4:443");
        assertEquals(KEYWORDS, ManagedNodes.managedBy(properties));
        CliError refused = assertThrows(CliError.class, () -> ManagedNodes.refuseIfManaged(42, properties));
        assertEquals(CliError.REFUSED, refused.exitCode());
        assertTrue(refused.getMessage().startsWith("PID 42 is managed by LogAperture Hub (" + KEYWORDS + ")"),
                refused.getMessage());
    }

    @Test
    void theOnlyLogApertureJvmBeingManaged_isRefusedNotMissing() {
        jvms.put(10L, Discovery.Probe.managed(KEYWORDS));
        jvms.put(20L, Discovery.Probe.NOT_APPLICABLE);

        CliError error = assertThrows(CliError.class, this::resolve);

        assertEquals(CliError.REFUSED, error.exitCode());
        assertTrue(error.getMessage().contains("PID 10 is managed by LogAperture Hub (" + KEYWORDS + ")"),
                error.getMessage());
    }

    @Test
    void aManagedNodeIsNeverACandidate() {
        jvms.put(10L, Discovery.Probe.managed(KEYWORDS));
        jvms.put(20L, Discovery.Probe.of(new Discovery.Candidate(20, "app", "1.1.0", null, "/w")));

        assertEquals(20L, resolve());
    }

    @Test
    void severalManagedNodes_areEachNamed() {
        jvms.put(10L, Discovery.Probe.managed(KEYWORDS));
        jvms.put(11L, Discovery.Probe.managed("fleet Orders on hub 10.1.0.4:443"));

        CliError error = assertThrows(CliError.class, this::resolve);

        assertEquals(CliError.REFUSED, error.exitCode());
        assertTrue(error.getMessage().contains("PID 10: " + KEYWORDS) && error.getMessage().contains(
                "PID 11: fleet Orders on hub 10.1.0.4:443"), error.getMessage());
        assertFalse(error.getMessage().contains("-javaagent"), "the agent is there: " + error.getMessage());
    }

    @Test
    void managedNodesBesideAWaitingJvm_areNamedToo() {
        jvms.put(10L, Discovery.Probe.managed(KEYWORDS));
        jvms.put(12L, Discovery.Probe.WAITING);

        CliError error = assertThrows(CliError.class, this::resolve);

        assertEquals(CliError.NO_JVM, error.exitCode(), "the waiting JVM may be the one meant");
        assertTrue(error.getMessage().contains("PID 10 is managed by LogAperture Hub (" + KEYWORDS + ")")
                && error.getMessage().contains("PID 12 is waiting"), error.getMessage());
    }

    private long resolve() {
        HostProcesses.Runner noCommands = command -> {
            throw new AssertionError("no command should run off Windows");
        };
        HostProcesses linux = new HostProcesses(false, pid -> true, noCommands, Path.of("/"), 99L);
        Discovery.Jvms fake = new Discovery.Jvms() {
            @Override
            public List<Discovery.Listed> listed() {
                List<Discovery.Listed> listed = new ArrayList<>();
                jvms.keySet().forEach(pid -> listed.add(new Discovery.Listed(pid, "app")));
                return listed;
            }

            @Override
            public Discovery.Probe probe(long pid, String displayName) {
                return jvms.get(pid);
            }
        };
        return Discovery.resolveTargetPid(null, null, linux, fake);
    }
}
