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
import org.logaperture.bridge.DiagnosticLevel;
import org.logaperture.bridge.Diagnostics;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The audit line's target label -- doc/logaperture-spec.md §9.7 (issue #137). */
class StderrAuditLogTest {

    private static final Instant NOW = Instant.parse("2026-10-02T12:00:00Z");

    private static String lineFor(AuditRecord record) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new StderrAuditLog(new PrintStream(bytes, true, StandardCharsets.UTF_8)).record(record);
        return bytes.toString(StandardCharsets.UTF_8).strip();
    }

    private static AuditRecord record(String target) {
        return new AuditRecord(NOW, "david", "jmx", target, "INFO", "DEBUG", "INC-1", AuditRecord.Action.MUTATION);
    }

    /** doc/specs/instance-identity.md I4: last on the line, only when there is a name. */
    @Test
    void anInstanceName_endsTheLine() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        new StderrAuditLog(new PrintStream(bytes, true, StandardCharsets.UTF_8), "orders-7d9f6c5b8-x2lqp")
                .record(record("com.acme.Worker"));

        assertTrue(bytes.toString(StandardCharsets.UTF_8).strip().endsWith(" reason=INC-1 instance=orders-7d9f6c5b8-x2lqp"),
                bytes.toString(StandardCharsets.UTF_8));
    }

    @Test
    void noInstanceName_leavesTheLineUnchanged() {
        assertTrue(lineFor(record("com.acme.Worker")).endsWith(" reason=INC-1"), lineFor(record("com.acme.Worker")));
        assertFalse(lineFor(record("com.acme.Worker")).contains("instance="));
    }

    @Test
    void defaultConstructor_writesToTheStreamDiagnosticsWritesTo() {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try {
            Diagnostics.configure(new PrintStream(bytes, true, StandardCharsets.UTF_8), DiagnosticLevel.WARN);

            new StderrAuditLog().record(record("com.acme.Worker"));

            assertTrue(bytes.toString(StandardCharsets.UTF_8).startsWith("[logaperture-audit] "));
        } finally {
            Diagnostics.resetToDefault();
        }
    }

    @Test
    void loggerRecord_isLabelledLogger() {
        assertEquals("[logaperture-audit] 2026-10-02T12:00:00Z action=MUTATION principal=david source=jmx"
                + " logger=com.acme.Worker previous=INFO new=DEBUG reason=INC-1", lineFor(record("com.acme.Worker")));
    }

    @Test
    void handlerRecord_isLabelledHandler() {
        String line = lineFor(record("FILE").withTarget(AuditRecord.Target.HANDLER));

        assertTrue(line.contains(" handler=FILE previous=INFO"), line);
        assertFalse(line.contains("logger="), line);
    }

    @Test
    void fileRecord_isLabelledFile() {
        String line = lineFor(record("/opt/app/vendor.yaml").withTarget(AuditRecord.Target.FILE));

        assertTrue(line.contains(" file=/opt/app/vendor.yaml previous="), line);
        assertFalse(line.contains("logger="), line);
    }

    @Test
    void originStillFollowsTheReason() {
        AuditRecord fromRecipe = new AuditRecord(NOW, "david", "recipe", "CONSOLE", "INFO", "DEBUG", null,
                AuditRecord.Action.MUTATION, "recipe io.undertow:sessions from vendor-defaults")
                .withTarget(AuditRecord.Target.HANDLER);

        assertTrue(lineFor(fromRecipe).endsWith(
                " handler=CONSOLE previous=INFO new=DEBUG reason= origin=recipe io.undertow:sessions from vendor-defaults"));
    }

    /**
     * doc/specs/hub-wildfly.md W4: the sweep or a late context re-applying a fleet setting names the fleet setting, as
     * the change itself did; other records, and settings the hub didn't make, stay as they were.
     */
    @Test
    void aReappliedFleetSettingCarriesItsFleetFields() {
        String fleet = "fleet=orders revision=3 request=req-1 operator=alice";
        CallOrigin.Standing standing = (logger, newValue) -> "com.acme".equals(logger) && "DEBUG".equals(newValue)
                ? fleet : "com.acme".equals(logger) && newValue.startsWith("r-6e7d ") ? fleet : null;
        CallOrigin.standing(standing);
        try {
            AuditRecord sweep = new AuditRecord(NOW, "jboss", "verification-sweep", "com.acme", "WARN", "DEBUG",
                    "INC-1", AuditRecord.Action.MUTATION);
            assertTrue(lineFor(sweep).endsWith(" logger=com.acme previous=WARN new=DEBUG reason=INC-1 " + fleet),
                    lineFor(sweep));
            AuditRecord rule = new AuditRecord(NOW, "jboss", "resume", "com.acme", null, "r-6e7d (drop)", null,
                    AuditRecord.Action.MUTATION);
            assertTrue(lineFor(rule).endsWith(" " + fleet), lineFor(rule));

            AuditRecord other = new AuditRecord(NOW, "jboss", "verification-sweep", "com.other", "WARN", "INFO",
                    null, AuditRecord.Action.MUTATION);
            assertTrue(lineFor(other).endsWith(" reason="), "no fleet setting there: " + lineFor(other));
            AuditRecord expiry = new AuditRecord(NOW, "jboss", "expiry", "com.acme", "DEBUG", "INFO", null,
                    AuditRecord.Action.REVERSION);
            assertTrue(lineFor(expiry).endsWith(" reason="), "only re-applies: " + lineFor(expiry));
        } finally {
            CallOrigin.standing(null);
        }
    }
}
