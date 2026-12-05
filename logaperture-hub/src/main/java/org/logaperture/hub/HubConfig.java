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

import org.logaperture.hub.protocol.Names;

import java.io.IOException;
import java.io.Reader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;

/**
 * The hub's config file (doc/specs/hub.md "Administration"): a properties file named by {@code --config}. Unknown keys
 * are an error, so a misspelled one is caught at start rather than silently ignored.
 *
 * <pre>
 * name=prod-hub
 * listen=0.0.0.0:8443
 * tls.keystore=/etc/logaperture-hub/hub.p12
 * tls.keystore.password-file=/etc/logaperture-hub/hub.p12.password
 * storage=/var/lib/logaperture-hub/disk/state
 * </pre>
 *
 * @param name              the hub's name, which {@code logctl --hub} picks it by (C15)
 * @param storage           a folder on the mounted disk, not the mount point, so a missing disk leaves it missing
 * @param storageCheckEvery how often the hub checks it still owns and can write its storage (Q7.5, C10)
 * @param storageCheckLimit how long a check, or the time since the last good one, may take before the hub stops
 * @param recheckEvery      how often a hub in maintenance looks again (Q7.10)
 */
record HubConfig(String name, InetSocketAddress listen, Path keystore, Path keystorePasswordFile, Path storage,
        Duration storageCheckEvery, Duration storageCheckLimit, Duration recheckEvery) {

    static final String NAME = "name";
    static final String LISTEN = "listen";
    static final String KEYSTORE = "tls.keystore";
    static final String KEYSTORE_PASSWORD_FILE = "tls.keystore.password-file";
    static final String STORAGE = "storage";
    static final String STORAGE_CHECK_EVERY = "storage.check.every";
    static final String STORAGE_CHECK_LIMIT = "storage.check.limit";
    static final String RECHECK_EVERY = "maintenance.recheck.every";

    private static final Set<String> KEYS = Set.of(NAME, LISTEN, KEYSTORE, KEYSTORE_PASSWORD_FILE, STORAGE,
            STORAGE_CHECK_EVERY, STORAGE_CHECK_LIMIT, RECHECK_EVERY);

    /** A config file the hub can't start with; every problem found is in the message. */
    static final class Invalid extends Exception {
        Invalid(String message) {
            super(message);
        }
    }

    static HubConfig load(Path file) throws Invalid {
        Properties properties = new Properties();
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            properties.load(reader);
        } catch (IOException e) {
            throw new Invalid("Can't read the config file " + file + ": " + e.getMessage());
        }
        return from(properties, file.toAbsolutePath().getParent());
    }

    /** @param base what relative paths in the file are resolved against: the file's own folder */
    static HubConfig from(Properties properties, Path base) throws Invalid {
        List<String> problems = new ArrayList<>();
        Set<String> unknown = new TreeSet<>(properties.stringPropertyNames());
        unknown.removeAll(KEYS);
        for (String key : unknown) {
            problems.add("Unknown setting '" + key + "'. Known settings: " + new TreeSet<>(KEYS) + ".");
        }

        String name = properties.getProperty(NAME, "hub").trim();
        String nameProblem = Names.problem(name, "hub");
        if (nameProblem != null) {
            problems.add(nameProblem);
        }
        InetSocketAddress listen = address(properties.getProperty(LISTEN, "0.0.0.0:8443").trim(), problems);
        Path keystore = path(properties, KEYSTORE, base, problems);
        Path passwordFile = path(properties, KEYSTORE_PASSWORD_FILE, base, problems);
        Path storage = path(properties, STORAGE, base, problems);
        Duration every = duration(properties, STORAGE_CHECK_EVERY, "5s", problems);
        Duration limit = duration(properties, STORAGE_CHECK_LIMIT, "15s", problems);
        Duration recheck = duration(properties, RECHECK_EVERY, "5s", problems);
        if (every != null && limit != null && limit.compareTo(every.multipliedBy(2)) < 0) {
            problems.add(STORAGE_CHECK_LIMIT + " must be at least twice " + STORAGE_CHECK_EVERY
                    + ", or one slow check would stop the hub.");
        }
        if (!problems.isEmpty()) {
            throw new Invalid(String.join("\n", problems));
        }
        return new HubConfig(name, listen, keystore, passwordFile, storage, every, limit, recheck);
    }

    private static Path path(Properties properties, String key, Path base, List<String> problems) {
        String value = properties.getProperty(key);
        if (value == null || value.isBlank()) {
            problems.add("'" + key + "' is required.");
            return null;
        }
        Path path = Path.of(value.trim());
        return base == null ? path : base.resolve(path).normalize();
    }

    private static InetSocketAddress address(String value, List<String> problems) {
        int colon = value.lastIndexOf(':');
        if (colon <= 0) {
            problems.add("'" + LISTEN + "' must be host:port, such as 0.0.0.0:8443.");
            return null;
        }
        String host = value.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        try {
            int port = Integer.parseInt(value.substring(colon + 1));
            if (port < 1 || port > 65535) {
                throw new NumberFormatException();
            }
            return new InetSocketAddress(host, port);
        } catch (NumberFormatException e) {
            problems.add("'" + LISTEN + "' has no valid port: " + value);
            return null;
        }
    }

    /** A duration such as {@code 500ms}, {@code 5s} or {@code 2m}. */
    static Duration duration(Properties properties, String key, String fallback, List<String> problems) {
        String value = properties.getProperty(key, fallback).trim().toLowerCase(Locale.ROOT);
        try {
            Duration duration;
            if (value.endsWith("ms")) {
                duration = Duration.ofMillis(Long.parseLong(value.substring(0, value.length() - 2)));
            } else if (value.endsWith("s")) {
                duration = Duration.ofSeconds(Long.parseLong(value.substring(0, value.length() - 1)));
            } else if (value.endsWith("m")) {
                duration = Duration.ofMinutes(Long.parseLong(value.substring(0, value.length() - 1)));
            } else {
                throw new NumberFormatException();
            }
            if (duration.isNegative() || duration.isZero()) {
                throw new NumberFormatException();
            }
            return duration;
        } catch (NumberFormatException e) {
            problems.add("'" + key + "' must be a duration such as 500ms, 5s or 2m, not '" + value + "'.");
            return null;
        }
    }
}
