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

import com.sun.tools.attach.AttachNotSupportedException;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/attach-on-shared-storage.md G5, issue #468: what a failed attach says about a network share. */
class SharedStorageMessagesTest {

    @Test
    void aRefusedAttachKeepsTheUsualAdviceAndAddsTheShare() {
        String message = AgentConnection.attachDenied(4242, new AttachNotSupportedException("x"), false,
                SharedStorageAttach.HINT).getMessage();
        assertTrue(message.contains("-XX:+DisableAttachMechanism"), message);
        assertTrue(message.contains("network share") && message.contains("-XX:+StartAttachListener"), message);
    }

    @Test
    void offAShareTheRefusalIsUnchanged() {
        String message = AgentConnection.attachDenied(4242, new AttachNotSupportedException("x"), false, "")
                .getMessage();
        assertFalse(message.contains("StartAttachListener"), message);
    }

    @Test
    void discoveryNamesTheShareWhenAJvmItCouldNotInspectRunsFromOne() {
        assertTrue(nothingFound(true).contains("-XX:+StartAttachListener"));
        assertFalse(nothingFound(false).contains("StartAttachListener"));
    }

    private static String nothingFound(boolean onShare) {
        HostProcesses.Runner noCommands = command -> {
            throw new AssertionError("no command should run off Windows");
        };
        HostProcesses linux = new HostProcesses(false, pid -> true, noCommands, Path.of("/"), 99L);
        Discovery.Jvms oneRefusing = new Discovery.Jvms() {
            @Override
            public List<Discovery.Listed> listed() {
                return List.of(new Discovery.Listed(40, "app"));
            }

            @Override
            public Discovery.Probe probe(long pid, String displayName) {
                return Discovery.Probe.FAILED;
            }

            @Override
            public boolean anyOnShare(List<Long> pids) {
                return onShare && pids.contains(40L);
            }
        };
        return assertThrows(CliError.class, () -> Discovery.resolveTargetPid(null, null, linux, oneRefusing))
                .getMessage();
    }
}
