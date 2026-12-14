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

import java.io.InputStream;
import java.io.PrintStream;

/**
 * A command that can ask for its missing parts in every mode: on one JVM, with {@code --fleet} and with {@code
 * --target} (doc/specs/guided-commands-every-mode.md). On one JVM it runs as any other {@link Command}.
 */
interface EveryMode extends Command {

    /** Whether, on a terminal, it asks something before it does anything. */
    boolean asks();

    /**
     * Asks, shows the complete commands and, once confirmed, runs them in {@code mode}.
     *
     * @return the process exit code
     */
    int run(Mode mode, PrintStream out, PrintStream err, InputStream in);
}
