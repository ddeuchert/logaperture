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
package org.logaperture.agent;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;

class AgentBootstrapTest {

    @AfterEach
    void clearProperty() {
        System.clearProperty("logaperture.disabled");
    }

    @Test
    void disabledKillSwitch_returnsWithoutTouchingInstrumentation() {
        System.setProperty("logaperture.disabled", "true");

        // Passing null Instrumentation would NPE the moment any code past
        // the kill-switch check tried to use it -- this proves the early
        // return happens before anything else runs.
        assertDoesNotThrow(() -> AgentBootstrap.start(null));
    }

    /** Issue #120: the line a second start writes names how the JVM entered the agent again. */
    @Test
    void duplicateStartMessage_namesTheIgnoredEntry() {
        assertEquals("LogAperture is already started in this JVM; ignoring the duplicate -javaagent entry.",
                AgentBootstrap.duplicateStartMessage(AgentBootstrap.Entry.PREMAIN));
        assertEquals("LogAperture is already started in this JVM; ignoring the attach request.",
                AgentBootstrap.duplicateStartMessage(AgentBootstrap.Entry.AGENTMAIN));
    }

    /** quarkus-extension.md #3: an attach into a JVM the extension owns starts nothing, and says so. */
    @Test
    void claimedMessage_namesTheRouteThatOwnsTheJvm() {
        assertEquals("LogAperture is already running in this JVM as the Quarkus extension; the agent starts nothing.",
                AgentBootstrap.claimedMessage("extension"));
    }

    /** doc/specs/hub.md C12: WildFly isn't managed in this release; it says so and runs as usual. */
    @Test
    void aWildFlyServerIgnoresTheHubSettings() {
        AgentBootstrap.manage("wildfly", new AgentArguments.Hub("https://10.1.0.4/?fleet=Orders", java.util.List.of(
                "sha256/x"), "/run/secrets/join", null));

        org.junit.jupiter.api.Assertions.assertFalse(org.logaperture.core.ManagedMode.isManaged());
        assertEquals(null, System.getProperty(org.logaperture.core.ManagedMode.FLEET_PROPERTY));
    }
}
