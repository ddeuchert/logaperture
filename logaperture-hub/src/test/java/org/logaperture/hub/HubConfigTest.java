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

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HubConfigTest {

    private static Properties minimal() {
        Properties properties = new Properties();
        properties.setProperty("tls.keystore", "hub.p12");
        properties.setProperty("tls.keystore.password-file", "/run/secrets/hub.pw");
        properties.setProperty("storage", "/var/lib/hub/disk/state");
        return properties;
    }

    @Test
    void defaultsAndRelativePaths() throws Exception {
        HubConfig config = HubConfig.from(minimal(), Path.of("/etc/logaperture-hub"));
        assertEquals("hub", config.name());
        assertEquals(8443, config.listen().getPort());
        assertEquals(Path.of("/etc/logaperture-hub/hub.p12"), config.keystore());
        assertEquals(Path.of("/run/secrets/hub.pw"), config.keystorePasswordFile());
        assertEquals(Duration.ofSeconds(5), config.storageCheckEvery());
        assertEquals(Duration.ofSeconds(15), config.storageCheckLimit());
        assertEquals(Duration.ofSeconds(5), config.recheckEvery());
    }

    @Test
    void everyProblemIsReportedAtOnce() {
        Properties properties = new Properties();
        properties.setProperty("name", "../prod");
        properties.setProperty("listen", "0.0.0.0:99999");
        properties.setProperty("storge", "/typo");
        properties.setProperty("storage.check.every", "5 seconds");
        String message = assertThrows(HubConfig.Invalid.class, () -> HubConfig.from(properties, null)).getMessage();
        for (String expected : new String[] {"Unknown setting 'storge'", "hub name '../prod'", "no valid port",
                "'tls.keystore' is required", "'storage' is required", "'storage.check.every' must be a duration"}) {
            assertTrue(message.contains(expected), expected + " in:\n" + message);
        }
    }

    @Test
    void theLimitMustLeaveRoomForASlowCheck() {
        Properties properties = minimal();
        properties.setProperty("storage.check.every", "5s");
        properties.setProperty("storage.check.limit", "8s");
        assertTrue(assertThrows(HubConfig.Invalid.class, () -> HubConfig.from(properties, null)).getMessage()
                .contains("at least twice"));
        properties.setProperty("storage.check.limit", "300ms");
        properties.setProperty("storage.check.every", "200ms");
        assertThrows(HubConfig.Invalid.class, () -> HubConfig.from(properties, null));
    }
}
