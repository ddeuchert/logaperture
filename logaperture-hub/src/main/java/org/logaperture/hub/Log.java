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

import java.io.PrintStream;
import java.time.Instant;

/**
 * The hub's own log: one line per event on standard output, where {@code systemd} and Kubernetes collect it. The hub
 * has no logging framework; nothing here goes through {@code java.util.logging}.
 */
final class Log {

    private static volatile PrintStream out = System.out;

    private Log() {
    }

    static void info(String message) {
        out.println(Instant.now() + " logaperture-hub: " + message);
    }

    /** For tests, which keep the hub's lines out of the build's output. */
    static void to(PrintStream stream) {
        out = stream;
    }
}
