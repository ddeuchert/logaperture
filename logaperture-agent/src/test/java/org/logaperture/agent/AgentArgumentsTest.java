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

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/vendor-defaults.md "Agent arguments". */
class AgentArgumentsTest {

    private static final Path CWD = Path.of("/srv/wildfly/bin").toAbsolutePath();

    @Test
    void absentOrBlank_meansNoOptions() {
        assertEquals(new AgentArguments(Optional.empty(), List.of()), AgentArguments.parse(null, CWD));
        assertEquals(new AgentArguments(Optional.empty(), List.of()), AgentArguments.parse("  ", CWD));
    }

    @Test
    void vendorDefaults_absolutePath() {
        AgentArguments args = AgentArguments.parse("--vendor-defaults=/opt/app/vendor-defaults.yaml", CWD);

        assertEquals(Optional.of(Path.of("/opt/app/vendor-defaults.yaml").toAbsolutePath()), args.vendorDefaults());
        assertEquals(List.of(), args.warnings());
    }

    @Test
    void vendorDefaults_relativePath_resolvesAgainstTheWorkingDirectory() {
        AgentArguments args = AgentArguments.parse("--vendor-defaults=./conf/../vendor-defaults.yaml", CWD);

        assertEquals(Optional.of(CWD.resolve("vendor-defaults.yaml")), args.vendorDefaults());
    }

    @Test
    void aPlainCommaInsideAPath_isNotASeparator() {
        AgentArguments args = AgentArguments.parse("--vendor-defaults=/opt/a,b/vendor-defaults.yaml", CWD);

        assertEquals(Optional.of(Path.of("/opt/a,b/vendor-defaults.yaml").toAbsolutePath()), args.vendorDefaults());
        assertEquals(List.of(), args.warnings());
    }

    @Test
    void commaFollowedByDashDash_separatesOptions_andUnknownOnesWarn() {
        AgentArguments args = AgentArguments.parse("--future-thing=1,--vendor-defaults=/opt/v.yaml", CWD);

        assertEquals(Optional.of(Path.of("/opt/v.yaml").toAbsolutePath()), args.vendorDefaults());
        assertEquals(List.of("ignoring unknown agent argument '--future-thing'"), args.warnings());
    }

    // --- --storm-detection (doc/specs/storm-detection-toggle.md "Starting state") ---------------------

    @Test
    void stormDetection_isOffWhenAbsent() {
        assertFalse(AgentArguments.parse(null, CWD).stormDetection());
        assertFalse(AgentArguments.parse("--vendor-defaults=/opt/v.yaml", CWD).stormDetection());
    }

    @Test
    void stormDetection_onOrOff_inAnyCase_alongsideVendorDefaultsInEitherOrder() {
        AgentArguments on = AgentArguments.parse("--storm-detection=ON,--vendor-defaults=/opt/v.yaml", CWD);
        AgentArguments off = AgentArguments.parse("--vendor-defaults=/opt/v.yaml,--storm-detection=off", CWD);

        assertTrue(on.stormDetection());
        assertEquals(Optional.of(Path.of("/opt/v.yaml").toAbsolutePath()), on.vendorDefaults());
        assertFalse(off.stormDetection());
        assertEquals(Optional.of(Path.of("/opt/v.yaml").toAbsolutePath()), off.vendorDefaults());
        assertEquals(List.of(), on.warnings());
        assertEquals(List.of(), off.warnings());
    }

    @Test
    void stormDetection_badOrMissingValue_warnsAndStaysOff() {
        AgentArguments bad = AgentArguments.parse("--storm-detection=yes", CWD);
        AgentArguments missing = AgentArguments.parse("--storm-detection=", CWD);

        assertFalse(bad.stormDetection());
        assertEquals(List.of("ignoring --storm-detection=yes -- expected on or off"), bad.warnings());
        assertFalse(missing.stormDetection());
        assertEquals(1, missing.warnings().size());
    }

    @Test
    void stormDetection_repeated_keepsTheFirst() {
        AgentArguments args = AgentArguments.parse("--storm-detection=on,--storm-detection=off", CWD);

        assertTrue(args.stormDetection());
        assertEquals(List.of("--storm-detection is given more than once -- using the first, on"), args.warnings());
    }

    @Test
    void waitForLogManager_isOffWhenAbsent() {
        assertFalse(AgentArguments.parse(null, CWD).waitForLogManager());
        assertFalse(AgentArguments.parse("--storm-detection=on", CWD).waitForLogManager());
    }

    @Test
    void waitForLogManager_onOrOff_inAnyCase_alongsideAnotherArgument() {
        AgentArguments on = AgentArguments.parse("--storm-detection=on,--wait-for-log-manager=ON", CWD);
        assertTrue(on.waitForLogManager());
        assertTrue(on.stormDetection());
        assertTrue(on.warnings().isEmpty(), on.warnings().toString());
        assertFalse(AgentArguments.parse("--wait-for-log-manager=Off", CWD).waitForLogManager());
    }

    @Test
    void waitForLogManager_badValueWarnsAndStaysOff_andRepeatedKeepsTheFirst() {
        AgentArguments bad = AgentArguments.parse("--wait-for-log-manager=yes", CWD);
        assertFalse(bad.waitForLogManager());
        assertTrue(bad.warnings().get(0).contains("--wait-for-log-manager=yes"), bad.warnings().toString());

        AgentArguments repeated =
                AgentArguments.parse("--wait-for-log-manager=on,--wait-for-log-manager=off", CWD);
        assertTrue(repeated.waitForLogManager());
        assertTrue(repeated.warnings().get(0).contains("more than once"), repeated.warnings().toString());
    }

    @Test
    void malformedEmptyAndRepeatedOptions_warnAndAreSkipped() {
        AgentArguments args = AgentArguments.parse(
                "config=/etc/x.yaml,--vendor-defaults=,--vendor-defaults=/a.yaml,--vendor-defaults=/b.yaml", CWD);

        assertEquals(Optional.of(Path.of("/a.yaml").toAbsolutePath()), args.vendorDefaults(), "the first wins");
        assertEquals(3, args.warnings().size(), args.warnings().toString());
        assertTrue(args.warnings().get(0).startsWith("ignoring agent argument 'config=/etc/x.yaml' -- expected"),
                args.warnings().get(0));
    }

    // --- doc/specs/hub.md "Starting a managed node" ---------------------------------------------

    @Test
    void hubOptions_pinsRepeatAndTheTokenFileResolves() {
        AgentArguments args = AgentArguments.parse("--hub=https://10.1.0.4/?fleet=KeywordService,--hub-pin=sha256/a,"
                + "--hub-pin=sha256/b,--hub-token-file=secrets/join,--storm-detection=on", CWD);

        assertEquals(new AgentArguments.Hub("https://10.1.0.4/?fleet=KeywordService", List.of("sha256/a", "sha256/b"),
                CWD.resolve("secrets/join").toString(), null), args.hub());
        assertTrue(args.stormDetection());
        assertEquals(List.of(), args.warnings());
    }

    @Test
    void noHubOptions_noHub() {
        assertEquals(null, AgentArguments.parse("--storm-detection=on", CWD).hub());
        assertFalse(AgentArguments.mentionsHub("--storm-detection=on"));
        assertFalse(AgentArguments.mentionsHub(null));
        assertFalse(AgentArguments.mentionsHub("--vendor-defaults=/opt/--hub=x"), "inside a value, not an option");
    }

    @Test
    void anyHubOption_isFoundBeforeParsing() {
        assertTrue(AgentArguments.mentionsHub("--hub=https://h/?fleet=a"));
        assertTrue(AgentArguments.mentionsHub("--storm-detection=on, --hub-token-env=TOKEN"));
        assertTrue(AgentArguments.mentionsHub("--hub-pin = sha256/x"));
        assertEquals(List.of("sha256/x"), AgentArguments.parse("--hub-pin = sha256/x", CWD).hub().pins(),
                "found and parsed alike");
        AgentArguments args = AgentArguments.parse("--hub-token-env=TOKEN", CWD);
        assertEquals(new AgentArguments.Hub(null, List.of(), null, "TOKEN"), args.hub(), "managed, with no address");
    }

    @Test
    void aTokenFileThatIsNoPath_isPassedOnForTheHubCheckToRefuse() {
        AgentArguments args = AgentArguments.parse("--hub=https://h/?fleet=a,--hub-token-file=bad\u0000name", CWD);
        assertEquals("bad\u0000name", args.hub().tokenFile(), "parsing never throws (#12)");
    }
}
