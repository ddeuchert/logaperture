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

/**
 * A failure with a user-facing message and a specific process exit code —
 * the rows of doc/specs/cli-transport.md "Output and exit codes". {@link
 * Main#run} catches this, prints {@link #getMessage()} to stderr, and
 * returns {@link #exitCode()}. Anything else that escapes is exit {@link
 * #UNEXPECTED}.
 */
final class CliError extends RuntimeException {

    static final int OK = 0;
    static final int UNEXPECTED = 1;
    static final int USAGE = 2;
    static final int NO_JVM = 3;
    static final int AMBIGUOUS = 4;
    static final int ATTACH_DENIED = 5;
    static final int REFUSED = 6;
    // 7 is reserved: "not supported by the connected agent's version" (doc/specs/cli-transport.md, §11.1).
    /** {@code --target}: some instances succeeded and some failed, or they failed with different codes (doc/specs/exec-fan-out.md E9). */
    static final int MIXED = 8;
    /** {@code --target}: the target's instances couldn't be listed, so nothing ran (doc/specs/exec-fan-out.md E9). */
    static final int NO_TARGET = 9;
    /** A hub, or the fleet asked for, can't be used now: in maintenance, or unavailable (doc/specs/hub.md C7). */
    static final int UNAVAILABLE = 9;
    /** A hub may have saved a change but couldn't confirm it (doc/specs/hub.md C7, spike Q7.9). */
    static final int NOT_CONFIRMED = 10;

    private final int exitCode;

    CliError(int exitCode, String message) {
        super(message);
        this.exitCode = exitCode;
    }

    int exitCode() {
        return exitCode;
    }
}
