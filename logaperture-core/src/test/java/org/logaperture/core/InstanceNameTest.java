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

import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Where the instance name comes from -- doc/specs/instance-identity.md I1, I2, I6. */
class InstanceNameTest {

    private static Optional<InstanceName> resolve(Map<String, String> environment, Map<String, String> properties) {
        return InstanceName.resolve(environment::get, properties::get);
    }

    @Test
    void appServiceWithoutAHostName_givesItsInstanceId() {
        assertEquals(Optional.of(new InstanceName("5c9d1ea07f", InstanceName.AZURE_APP_SERVICE, "5c9d1ea07f")),
                resolve(Map.of("WEBSITE_INSTANCE_ID", "5c9d1ea07f"), Map.of()));
        assertEquals("5c9d1ea07f", resolve(Map.of("WEBSITE_INSTANCE_ID", "5c9d1ea07f", "COMPUTERNAME", " "), Map.of())
                .orElseThrow().name(), "a blank host name is none");
    }

    /** I8: the host name, as Log Analytics has it; HOSTNAME there is only the container's id. */
    @Test
    void appService_givesItsHostNameAndKeepsTheId() {
        assertEquals(Optional.of(new InstanceName("lw0sdlwk00044I", InstanceName.AZURE_APP_SERVICE, "5c9d1ea07f")),
                resolve(Map.of("WEBSITE_INSTANCE_ID", "5c9d1ea07f", "COMPUTERNAME", "lw0sdlwk00044I",
                        "HOSTNAME", "37f67d784cbe"), Map.of()));
    }

    @Test
    void kubernetes_givesThePodName() {
        assertEquals(Optional.of(new InstanceName("orders-7d9f6c5b8-x2lqp", InstanceName.KUBERNETES)),
                resolve(Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "HOSTNAME", "orders-7d9f6c5b8-x2lqp"), Map.of()));
    }

    /** A Windows container sets COMPUTERNAME, not HOSTNAME. */
    @Test
    void kubernetesOnWindows_givesThePodNameFromComputerName() {
        assertEquals(Optional.of(new InstanceName("orders-win-5f7c9", InstanceName.KUBERNETES)),
                resolve(Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "COMPUTERNAME", "orders-win-5f7c9"), Map.of()));
    }

    @Test
    void hostnameWinsOverComputerName() {
        assertEquals("pod-1", resolve(Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "HOSTNAME", "pod-1",
                "COMPUTERNAME", "other"), Map.of()).orElseThrow().name());
    }

    @Test
    void computerNameOutsideKubernetes_isNotAName() {
        assertEquals(Optional.empty(), resolve(Map.of("COMPUTERNAME", "DESKTOP-1"), Map.of()));
    }

    @Test
    void hostnameOutsideKubernetes_isNotAName() {
        assertEquals(Optional.empty(), resolve(Map.of("HOSTNAME", "build-box"), Map.of()));
    }

    @Test
    void kubernetesWithoutHostname_fallsThroughToTheProperty() {
        assertEquals(Optional.of(new InstanceName("node-a", InstanceName.CONFIGURED)),
                resolve(Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1"), Map.of("logaperture.instanceId", "node-a")));
    }

    /** I1: the property is often the same on every instance, so a platform name wins over it. */
    @Test
    void aPlatformName_winsOverTheProperty() {
        assertEquals(InstanceName.AZURE_APP_SERVICE,
                resolve(Map.of("WEBSITE_INSTANCE_ID", "5c9d"), Map.of("logaperture.instanceId", "orders")).orElseThrow().source());
        assertEquals(InstanceName.KUBERNETES,
                resolve(Map.of("KUBERNETES_SERVICE_HOST", "10.0.0.1", "HOSTNAME", "pod-1"),
                        Map.of("logaperture.instanceId", "orders")).orElseThrow().source());
    }

    @Test
    void appService_winsOverKubernetes() {
        assertEquals(InstanceName.AZURE_APP_SERVICE, resolve(Map.of("WEBSITE_INSTANCE_ID", "5c9d",
                "KUBERNETES_SERVICE_HOST", "10.0.0.1", "HOSTNAME", "pod-1"), Map.of()).orElseThrow().source());
    }

    @Test
    void theProperty_namesTheInstanceWhenNoPlatformDoes() {
        assertEquals(Optional.of(new InstanceName("wildfly-a", InstanceName.CONFIGURED)),
                resolve(Map.of(), Map.of("logaperture.instanceId", "wildfly-a")));
    }

    @Test
    void nothing_givesNoName() {
        assertEquals(Optional.empty(), resolve(Map.of(), Map.of()));
        assertEquals(Optional.empty(), resolve(Map.of("WEBSITE_INSTANCE_ID", "  "), Map.of("logaperture.instanceId", "")));
    }

    /** I6: one token for the audit line. */
    @Test
    void spacesAndControlCharacters_becomeUnderscores() {
        assertEquals("my_node_a_b", InstanceName.display(" my node\ta\u0007b "));
    }

    /** Characters that look like a space, or are invisible, would make the token misleading. */
    @Test
    void noBreakSpacesAndFormatCharacters_becomeUnderscores() {
        assertEquals("a_b_c_d_e_f", InstanceName.display("a\u00A0b\u2007c\u202Fd\u200Be\u202Ef"));
    }

    @Test
    void aLongName_isCutTo253Characters() {
        assertEquals(253, InstanceName.display("x".repeat(400)).length());
    }
}
