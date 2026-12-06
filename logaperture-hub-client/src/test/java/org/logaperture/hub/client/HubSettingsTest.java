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
package org.logaperture.hub.client;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code --hub} and its companions (doc/specs/hub.md "Starting a managed node", #12, #14). */
class HubSettingsTest {

    static final String PIN = "sha256/" + Base64.getEncoder().encodeToString(new byte[32]);

    private static String problem(String url, List<String> pins, String file, String env) {
        return HubSettings.check(url, pins, file, env).problem();
    }

    @Test
    void goodSettings() {
        HubSettings settings = HubSettings.check("https://10.1.0.4:8443/?fleet=KeywordService", List.of(PIN, PIN),
                "/run/secrets/join", null);
        assertNull(settings.problem());
        assertTrue(settings.usable());
        assertEquals("https://10.1.0.4:8443", settings.base().toString());
        assertEquals("KeywordService", settings.fleet());
        assertEquals("10.1.0.4:8443", settings.address());
        assertEquals(Path.of("/run/secrets/join"), settings.tokenFile());
        assertEquals(2, settings.pins().size());
        assertEquals("hub.example", HubSettings.check("https://hub.example?fleet=a", List.of(PIN), null, "TOKEN")
                .base().getHost());
    }

    @Test
    void badSettingsSayWhatIsWrong() {
        assertTrue(problem(null, List.of(PIN), "t", null).contains("needs the hub's address"));
        assertTrue(problem("http://h/?fleet=a", List.of(PIN), "t", null).contains("must be https"));
        assertTrue(problem("https://user:pw@h/?fleet=a", List.of(PIN), "t", null).contains("must be https"));
        assertTrue(problem("https://h/api?fleet=a", List.of(PIN), "t", null).contains("must be https"));
        assertTrue(problem("https://h/", List.of(PIN), "t", null).contains("names no fleet"));
        assertTrue(problem("https://h/?fleet=a&x=1", List.of(PIN), "t", null).contains("names no fleet"));
        assertTrue(problem("https://h/?fleet=../a", List.of(PIN), "t", null).contains("may use only"));
        assertTrue(problem("https://h/?fleet=a", List.of(), "t", null).contains("--hub-pin is missing"));
        assertTrue(problem("https://h/?fleet=a", List.of("sha256/abc"), "t", null).contains("--hub-pin must be"));
        assertTrue(problem("https://h/?fleet=a", List.of("md5/" + PIN.substring(7)), "t", null)
                .contains("--hub-pin must be"));
        assertTrue(problem("https://h/?fleet=a", List.of(PIN), null, null).contains("is missing"));
        assertTrue(problem("https://h/?fleet=a", List.of(PIN), "t", "T").contains("not both"));
        assertTrue(problem("https://h/?fleet=a", List.of(PIN), null, "NOT-A-NAME").contains("must name"));
        assertTrue(problem("https:// bad", List.of(PIN), "t", null).contains("isn't an address"));
        assertFalse(HubSettings.check("https:// bad", List.of(PIN), "t", null).usable());
    }

    @Test
    void aPinIsTheDigestOfTheKey() throws Exception {
        java.security.KeyPairGenerator generator = java.security.KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        byte[] spki = generator.generateKeyPair().getPublic().getEncoded();
        String pin = PinnedKeys.pinOf(spki);
        assertEquals(pin, HubSettings.digest(HubSettings.PIN_PREFIX + pin));
    }

    @Test
    void aProblemNamesTheSettingAsTheRouteHasIt() {
        assertEquals("--hub needs the hub's address, https://<host>[:<port>]/?fleet=<name>.",
                problem(null, List.of(PIN), "t", null));
        assertEquals("quarkus.logaperture.hub.url needs the hub's address, https://<host>[:<port>]/?fleet=<name>.",
                HubSettings.check(HubSettings.QUARKUS, "", List.of(PIN), "t", null).problem());
        assertTrue(HubSettings.check(HubSettings.QUARKUS, "https://h/?fleet=a", List.of(), "t", null).problem()
                .startsWith("quarkus.logaperture.hub.pins is missing"));
        assertEquals("quarkus.logaperture.hub.token-file or quarkus.logaperture.hub.token-env is missing: the node "
                + "needs the hub's join token.", HubSettings.check(HubSettings.QUARKUS, "https://h/?fleet=a",
                        List.of(PIN), null, null).problem());
    }
}
