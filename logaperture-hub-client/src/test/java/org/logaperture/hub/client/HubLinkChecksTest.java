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
import org.logaperture.hub.protocol.Messages.Result;
import org.logaperture.hub.protocol.Messages.SettingResult;
import org.logaperture.hub.protocol.Messages.Status;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code hub.settings} check a managed node's {@code doctor} adds (doc/specs/hub.md "doctor on a managed node"). */
class HubLinkChecksTest {

    private static Status status(SettingResult... results) {
        return new Status(1, 3, List.of(results), List.of());
    }

    @Test
    void everySettingAppliedIsOk() {
        NodeEngine.Check check = HubLink.settingsCheck("hub h", status(new SettingResult("l-1", Result.APPLIED, null,
                null), new SettingResult("r-1", Result.APPLIED, null, null)));
        assertEquals(HubLink.SETTINGS_CHECK, check.check());
        assertEquals("OK", check.severity());
        assertEquals("All 2 of the fleet's settings are applied.", check.summary());
        assertEquals("The fleet has no settings here.", HubLink.settingsCheck("hub h", status()).summary());
    }

    @Test
    void aFailedSettingIsAWarningAndOneThatCantApplyHereIsInfo() {
        NodeEngine.Check failed = HubLink.settingsCheck("hub h", status(new SettingResult("l-1", Result.APPLIED, null,
                null), new SettingResult("l-2", Result.FAILED, "invalid", "no such level")));
        assertEquals("WARNING", failed.severity());
        assertEquals("1 of 2 fleet settings isn't applied.", failed.summary());
        assertEquals("l-2: failed (invalid), no such level", failed.detail());

        NodeEngine.Check unsupported = HubLink.settingsCheck("hub h", status(new SettingResult("r-1",
                Result.UNSUPPORTED, "rules-unsupported", null)));
        assertEquals("INFO", unsupported.severity(), "rules on Logback (#440): nothing to fix on the node");
    }

    @Test
    void anAnswerIsCheckedAsTheHubWillReadIt() {
        assertEquals(null, HubLink.unsendable("{\"result\":\"fine\"}"));
        String wide = "{\"result\":\"" + "\u00e9".repeat(600_000) + "\"}"; // 600k chars, 1.2 MB as UTF-8
        assertTrue(HubLink.unsendable(wide).contains("bytes"), HubLink.unsendable(wide));
        String longString = "{\"result\":\"" + "x".repeat(70_000) + "\"}";
        assertTrue(HubLink.unsendable(longString).startsWith("The answer can't go to the hub"),
                HubLink.unsendable(longString));
    }
}
