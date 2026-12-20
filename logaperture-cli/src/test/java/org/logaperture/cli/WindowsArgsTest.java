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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * Issue #447: what a Windows program receives from {@link ProcessBuilder}, worked out on any system. Two models stand
 * in for Windows: {@link #jdkLegacyCommandLine}, the command line OpenJDK 17, 21 and 25 build in their default mode
 * ({@code ProcessImpl.createCommandLine} with {@code VERIFICATION_LEGACY}), and {@link #split}, the C runtime's
 * splitting, as Microsoft documents it ("Parsing C command-line arguments") and as Go's kubectl.exe does it.
 */
class WindowsArgsTest {

    /** Arguments a reason, a template or a path can hold. */
    private static final List<List<String>> CASES = List.of(
            List.of("set", "logger", "com.acme", "DEBUG", "--reason", "ticket \"4412\" hotfix"),
            List.of("--reason", "it's \"slow\" $HOME `id` ; rm -rf x"),
            List.of("-o", "go-template={{range .items}}{{.metadata.name}}{{\"\\t\"}}{{end}}"),
            List.of("jsonpath={.status.userInfo.username}"),
            List.of(""),
            List.of("a b", "c\\d", "e\\ f", "g\\", "h \\", "i\\\\", "j \\\\", "\"", "\\\"", "k \\\"l\\\\\" m"),
            List.of("tab\there", "\"quoted\"", "\"", "\"\"", "x\"", " lead", "trail "));

    @Test
    void everyArgumentArrivesAsGiven_throughTheJdksDefaultMode() {
        for (List<String> args : CASES) {
            List<String> command = new ArrayList<>(List.of("kubectl"));
            command.addAll(args);

            List<String> received = split(jdkLegacyCommandLine(WindowsArgs.forProcessBuilder(command, true)));

            assertEquals(command, received, "sent " + WindowsArgs.forProcessBuilder(command, true));
        }
    }

    /** The bug, as the models show it: without the quoting, such an argument arrives split or without its quotes. */
    @Test
    void withoutIt_theJdkMangles() {
        List<String> command = List.of("kubectl", "--reason", "ticket \"4412\" hotfix");

        assertNotEquals(command, split(jdkLegacyCommandLine(command)));
    }

    @Test
    void nothingChangesOffWindows_orWhenTheJdkEscapesItself() {
        List<String> command = List.of("kubectl", "a \"b\"");
        assertSame(command, WindowsArgs.forProcessBuilder(command, false));

        String previous = System.getProperty("jdk.lang.Process.allowAmbiguousCommands");
        System.setProperty("jdk.lang.Process.allowAmbiguousCommands", "false");
        try {
            assertSame(command, WindowsArgs.forProcessBuilder(command, true));
        } finally {
            if (previous == null) {
                System.clearProperty("jdk.lang.Process.allowAmbiguousCommands");
            } else {
                System.setProperty("jdk.lang.Process.allowAmbiguousCommands", previous);
            }
        }
    }

    @Test
    void aPlainArgumentIsLeftAlone() {
        assertEquals("DEBUG", WindowsArgs.quote("DEBUG"));
        assertEquals("C:\\logctl\\bin", WindowsArgs.quote("C:\\logctl\\bin"));
        assertEquals("\"\"", WindowsArgs.quote(""));
        assertEquals("\"a \\\"b\\\"\"", WindowsArgs.quote("a \"b\""));
        assertEquals("a\\", WindowsArgs.quote("a\\"), "no space or quote: a trailing backslash needs nothing");
        assertEquals("\"a b\\\\\"", WindowsArgs.quote("a b\\"), "quoted: the trailing backslash doubled");
    }

    // --- the models --------------------------------------------------------------------------------------------

    /** OpenJDK's ProcessImpl (Windows), legacy mode: what reaches CreateProcess for {@code cmd}. */
    static String jdkLegacyCommandLine(List<String> cmd) {
        StringBuilder line = new StringBuilder();
        String program = cmd.get(0);
        line.append(legacyNeedsEscaping(program) ? "\"" + program + "\"" : program);
        for (String s : cmd.subList(1, cmd.size())) {
            line.append(' ');
            if (legacyNeedsEscaping(s)) {
                line.append('"').append(s);
                line.append("\\".repeat(trailingBackslashes(s))); // doubled, so the quote below closes
                line.append('"');
            } else {
                line.append(s);
            }
        }
        return line.toString();
    }

    private static boolean legacyNeedsEscaping(String arg) {
        if (arg.isEmpty()) {
            return true;
        }
        boolean quoted = arg.length() >= 2 && arg.startsWith("\"") && arg.endsWith("\"");
        if (quoted) {
            return false;
        }
        for (int i = 0; i < arg.length(); i++) {
            char ch = arg.charAt(i);
            if (!Character.isLetterOrDigit(ch) && (Character.isSpaceChar(ch) || Character.isWhitespace(ch))) {
                return true; // legacy mode checks for spaces only (its ESCAPE_VERIFICATION entry is empty)
            }
        }
        return false;
    }

    private static int trailingBackslashes(String s) {
        int n = 0;
        for (int i = s.length() - 1; i >= 0 && s.charAt(i) == '\\'; i--) {
            n++;
        }
        return n;
    }

    /** The C runtime's split of a command line into argv (the program name by its own simpler rule). */
    static List<String> split(String line) {
        List<String> argv = new ArrayList<>();
        int i = 0;
        int n = line.length();
        // argv[0]: up to the first space, or between quotes, with no escapes
        StringBuilder program = new StringBuilder();
        if (i < n && line.charAt(i) == '"') {
            i++;
            while (i < n && line.charAt(i) != '"') {
                program.append(line.charAt(i++));
            }
            i++;
        } else {
            while (i < n && line.charAt(i) != ' ' && line.charAt(i) != '\t') {
                program.append(line.charAt(i++));
            }
        }
        argv.add(program.toString());
        while (true) {
            while (i < n && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
                i++;
            }
            if (i >= n) {
                return argv;
            }
            StringBuilder arg = new StringBuilder();
            boolean inQuotes = false;
            while (i < n) {
                char c = line.charAt(i);
                if (!inQuotes && (c == ' ' || c == '\t')) {
                    break;
                }
                if (c == '\\') {
                    int backslashes = 0;
                    while (i < n && line.charAt(i) == '\\') {
                        backslashes++;
                        i++;
                    }
                    if (i < n && line.charAt(i) == '"') {
                        arg.append("\\".repeat(backslashes / 2));
                        if (backslashes % 2 == 1) {
                            arg.append('"');
                            i++;
                        }
                    } else {
                        arg.append("\\".repeat(backslashes));
                    }
                    continue;
                }
                if (c == '"') {
                    if (inQuotes && i + 1 < n && line.charAt(i + 1) == '"') {
                        arg.append('"'); // "" inside quotes: a literal quote (the 2008+ runtime)
                        i += 2;
                        continue;
                    }
                    inQuotes = !inQuotes;
                    i++;
                    continue;
                }
                arg.append(c);
                i++;
            }
            argv.add(arg.toString());
        }
    }
}
