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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Another {@code logctl} on the host is left out of discovery (issue #492). */
class DiscoverySkipsLogctlTest {

    @Test
    void aLogctlIsKnownByItsJar() {
        assertTrue(Discovery.isLogctl("/opt/logaperture/bin/../lib/logaperture-cli.jar list rules --json"));
        assertTrue(Discovery.isLogctl("C:\\Program Files\\LogAperture\\lib\\logaperture-cli.jar status"));
        assertTrue(Discovery.isLogctl("logaperture-cli.jar"));
    }

    @Test
    void anythingElseIsLookedInto() {
        assertFalse(Discovery.isLogctl("/app/shop.jar /opt/logaperture/lib/logaperture-cli.jar"));
        assertFalse(Discovery.isLogctl("/opt/logaperture/lib/logaperture-hub.jar --config hub.conf"));
        assertFalse(Discovery.isLogctl("com.acme.Shop"));
        assertFalse(Discovery.isLogctl(""));
        assertFalse(Discovery.isLogctl(null));
    }
}
