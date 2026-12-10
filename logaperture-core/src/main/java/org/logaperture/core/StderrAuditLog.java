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

import org.logaperture.bridge.Diagnostics;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

/**
 * Production default {@link AuditLog}: one structured line per record, to
 * {@code System.err} (the stream {@code Diagnostics} writes to: the process's own stderr after an attach,
 * doc/specs/logctl-attach.md #11) unless {@code -Dlogaperture.audit.file=} names a file.
 * Hash-chaining and syslog/Event Log mirroring (doc/logaperture-spec.md
 * §9.7) are deferred — this is deliberately the minimal slice.
 *
 * <p>The stream is read from {@code Diagnostics.sink()} when this log is built, so it is fixed from then
 * on; {@code AgentBootstrap} switches {@code Diagnostics} to the process's stderr before building it on an
 * attach. A failure opening the audit file is reported through {@code Diagnostics}, and the audit lines
 * then go to the same stream.
 */
public final class StderrAuditLog implements AuditLog {

    private static final String FILE_PROPERTY = "logaperture.audit.file";

    private final PrintStream out;
    /** doc/specs/instance-identity.md I4: printed last as {@code instance=}; {@code null} for none. */
    private final String instance;

    public StderrAuditLog() {
        this(resolveTarget(), InstanceName.current().map(InstanceName::name).orElse(null));
    }

    /** Exposed for tests; production code should rely on the no-arg constructor. */
    StderrAuditLog(PrintStream out) {
        this(out, null);
    }

    /** Exposed for tests: {@code instance} is the name the line ends with, or {@code null}. */
    StderrAuditLog(PrintStream out, String instance) {
        this.out = out;
        this.instance = instance;
    }

    @Override
    public void record(AuditRecord record) {
        out.println("[logaperture-audit] " + record.timestamp()
                + " action=" + record.action()
                + " principal=" + record.principal()
                + " source=" + record.source()
                + " " + record.target().label() + "=" + record.loggerName()
                + " previous=" + record.previousValue()
                + " new=" + record.newValue()
                + " reason=" + (record.reason() == null ? "" : record.reason())
                + origin(record)
                + (instance == null ? "" : " instance=" + instance));
    }

    /**
     * A hub change's origin is already {@code fleet=… revision=… operator=…} (doc/specs/hub.md C17) and is printed as
     * those fields, as is a re-apply's of a fleet setting (doc/specs/hub-wildfly.md W4); any other origin is one value.
     */
    private static String origin(AuditRecord record) {
        if (record.origin() == null) {
            return "";
        }
        return CallOrigin.HUB_SOURCE.equals(record.source()) || CallOrigin.isFleetDetail(record.origin())
                ? " " + record.origin() : " origin=" + record.origin();
    }

    private static PrintStream resolveTarget() {
        String path = System.getProperty(FILE_PROPERTY);
        if (path == null) {
            return Diagnostics.sink(); // System.err, or the process's stderr after an attach (#11)
        }
        try {
            return new PrintStream(new FileOutputStream(path, true), true, StandardCharsets.UTF_8);
        } catch (IOException e) {
            Diagnostics.warn("failed to open audit file '" + path
                    + "', falling back to stderr: " + e);
            return Diagnostics.sink();
        }
    }
}
