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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The level last set on a logger and on a handler, offered by the guided {@code Level?} question
 * (doc/specs/remember-last-level.md, issue #407). Kept beside the recent loggers in {@code last-levels}, a line per
 * kind: {@code logger=DEBUG}, {@code handler=AUTO} (M2). Like the history it never fails a command.
 */
final class LastLevels {

    /** M1: what the level was set on; each has its own last level. */
    enum Kind {
        LOGGER, HANDLER;

        String key() {
            return name().toLowerCase(Locale.ROOT);
        }
    }

    private LastLevels() {
    }

    static Path file() {
        return RecentLoggers.file().resolveSibling("last-levels");
    }

    /** The last level set on {@code kind}, or {@code null} for none (or one this {@code logctl} doesn't take). */
    static String read(Kind kind) {
        String level = readAll().get(kind.key());
        return level == null ? null : valid(kind, level);
    }

    /** Records {@code level} as the last set on {@code kind}. Never throws. */
    static void record(Kind kind, String level) {
        String valid = level == null ? null : valid(kind, level);
        if (valid == null) {
            return;
        }
        try {
            Path path = file(); // inside: a -Dlogaperture.home that isn't a path fails nothing either
            Map<String, String> levels = readAll();
            levels.put(kind.key(), valid);
            List<String> lines = new ArrayList<>();
            levels.forEach((key, value) -> lines.add(key + "=" + value));
            Files.createDirectories(path.getParent());
            // As the history: written beside it and moved over it, so a crash never leaves it half-written.
            Path temp = Files.createTempFile(path.getParent(), "last-levels", ".tmp");
            try {
                Files.write(temp, lines);
                Files.move(temp, path, StandardCopyOption.REPLACE_EXISTING);
            } finally {
                Files.deleteIfExists(temp);
            }
        } catch (IOException | RuntimeException e) {
            // best effort
        }
    }

    private static Map<String, String> readAll() {
        Map<String, String> levels = new LinkedHashMap<>();
        try {
            Path path = file();
            if (Files.isRegularFile(path)) {
                for (String line : Files.readAllLines(path)) {
                    int equals = line.indexOf('=');
                    if (equals > 0) {
                        levels.put(line.substring(0, equals).strip(), line.substring(equals + 1).strip());
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // unreadable: as if empty
        }
        return levels;
    }

    /** The level as {@code logctl} spells it, or {@code null} if it isn't one {@code kind} takes. */
    private static String valid(Kind kind, String level) {
        if (level.equalsIgnoreCase("AUTO")) {
            return kind == Kind.HANDLER ? "AUTO" : null; // M1: AUTO is a handler's only
        }
        try {
            return Parser.parseLevel(level);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
