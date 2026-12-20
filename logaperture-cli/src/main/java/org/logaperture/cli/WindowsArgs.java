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

import java.util.ArrayList;
import java.util.List;

/**
 * Arguments for a Windows program started through {@link ProcessBuilder}, so that it receives each one as given
 * (issue #447). Windows hands a program one command line, which the program splits by the C runtime's rules; Java
 * builds that line by putting an argument with a space in {@code "…"} without escaping a {@code "} inside it, so such
 * an argument arrives split or without its quotes.
 *
 * <p>In its default mode (the JDK's "legacy" mode: {@code jdk.lang.Process.allowAmbiguousCommands} not
 * {@code false}), Java passes an argument that is already in {@code "…"} unchanged. So each argument that needs it is
 * escaped and quoted here by the C runtime's rules, and Java leaves it alone. With that property {@code false}, Java
 * escapes inner quotes itself (and refuses a quoted argument with one inside), so the arguments are left as they are.
 * Checked against OpenJDK 17, 21 and 25's {@code ProcessImpl} for Windows. Not for a {@code .cmd} or {@code .bat}
 * program: {@code cmd.exe} splits by other rules.
 */
final class WindowsArgs {

    static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT)
            .startsWith("windows");

    private WindowsArgs() {
    }

    /** {@code command} as {@link ProcessBuilder} should get it on this system: unchanged except on Windows. */
    static List<String> forProcessBuilder(List<String> command) {
        return forProcessBuilder(command, WINDOWS);
    }

    static List<String> forProcessBuilder(List<String> command, boolean windows) {
        if (!windows || "false".equalsIgnoreCase(System.getProperty("jdk.lang.Process.allowAmbiguousCommands"))) {
            return command;
        }
        List<String> escaped = new ArrayList<>(command.size());
        escaped.add(command.get(0)); // the program: Java quotes a path with a space itself
        for (String arg : command.subList(1, command.size())) {
            escaped.add(quote(arg));
        }
        return escaped;
    }

    /**
     * {@code arg} as one argument of a command line the C runtime splits: unchanged when it has no space, tab, line
     * break or {@code "} (and isn't empty); otherwise in {@code "…"}, each {@code "} escaped with a backslash and the
     * backslashes before it doubled, and the backslashes at the end doubled so the closing quote stays one.
     */
    static String quote(String arg) {
        if (!arg.isEmpty() && arg.chars().noneMatch(c -> c == ' ' || c == '\t' || c == '\n' || c == 0x0B
                || c == '"')) {
            return arg;
        }
        StringBuilder quoted = new StringBuilder(arg.length() + 2).append('"');
        int backslashes = 0;
        for (int i = 0; i < arg.length(); i++) {
            char c = arg.charAt(i);
            if (c == '\\') {
                backslashes++;
                continue;
            }
            if (c == '"') {
                quoted.append("\\".repeat(backslashes * 2 + 1));
            } else {
                quoted.append("\\".repeat(backslashes));
            }
            backslashes = 0;
            quoted.append(c);
        }
        quoted.append("\\".repeat(backslashes * 2)).append('"');
        return quoted.toString();
    }
}
