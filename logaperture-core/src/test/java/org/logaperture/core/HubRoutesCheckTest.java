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
package org.logaperture.core;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.logaperture.api.DoctorFinding;
import org.logaperture.api.Severity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/hub.md "doctor on a managed node": hub.routes, the agent and the extension both in one JVM (#12). */
class HubRoutesCheckTest {

    @AfterEach
    void clean() {
        System.clearProperty(HubRoutesCheck.IGNORED_PROPERTY);
        ManagedMode.reset();
    }

    @Test
    void nothingWithoutTheExtensionsHubSettings() {
        assertEquals(List.of(), HubRoutesCheck.findings());
    }

    @Test
    void aWarningWhenTheAgentLeavesTheJvmUnmanaged() {
        System.setProperty(HubRoutesCheck.IGNORED_PROPERTY, "https://hub.example/?fleet=Orders");
        DoctorFinding finding = HubRoutesCheck.findings().get(0);
        assertEquals("hub.routes", finding.check());
        assertEquals(Severity.WARNING, finding.severity());
        assertTrue(finding.summary().contains("names the hub https://hub.example/?fleet=Orders, but this JVM isn't "
                + "managed"), finding.summary());
    }

    @Test
    void onlyANoteWhenTheAgentsOwnHubManagesIt() {
        System.setProperty(HubRoutesCheck.IGNORED_PROPERTY, "");
        ManagedMode.enter("Orders", "hub.example:443");
        DoctorFinding finding = HubRoutesCheck.findings().get(0);
        assertEquals(Severity.INFO, finding.severity());
        assertTrue(finding.detail().contains("the extension names a hub; this JVM is managed by hub hub.example:443, "
                + "fleet Orders."), finding.detail());
    }
}
