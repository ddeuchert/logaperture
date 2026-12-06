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

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The {@code -javaagent:logaperture-agent.jar=<args>} string -- doc/specs/vendor-defaults.md
 * "Agent arguments". Zero or more kebab-case {@code --name=value} options separated by commas;
 * a comma separates options only when it is followed by {@code --} (Decision M8), so a path
 * containing a plain comma needs no quoting.
 *
 * <p>Never throws: an unknown, repeated, or malformed option becomes a warning and is skipped
 * (fail-open, logaperture-spec.md §9). A repeated option keeps its first value.
 *
 * @param vendorDefaults  the {@code --vendor-defaults} path, resolved to absolute against the
 *                        working directory
 * @param stormDetection  {@code --storm-detection=on|off}: whether storm detection starts enabled,
 *                        {@code false} when absent (doc/specs/storm-detection-toggle.md T1, T2)
 * @param waitForLogManager {@code --wait-for-log-manager=on|off}: whether the control surface is published only
 *                        once something else has initialised {@code java.util.logging}, {@code false} when absent
 *                        (doc/specs/wait-for-log-manager.md #1, #2)
 * @param hub             the {@code --hub*} options, or {@code null} when none is given (doc/specs/hub.md "Starting a
 *                        managed node")
 * @param warnings        one line per problem, for the caller to report
 */
record AgentArguments(Optional<Path> vendorDefaults, boolean stormDetection, boolean waitForLogManager, Hub hub,
        List<String> warnings) {

    /**
     * The hub settings as given; {@code ManagedStart} checks them.
     *
     * @param url       {@code --hub}, or {@code null} when only the other {@code --hub-*} options are given
     * @param pins      every {@code --hub-pin}, in order (the option may repeat, for a spare key, Q7.2)
     * @param tokenFile {@code --hub-token-file}, or {@code null}
     * @param tokenEnv  {@code --hub-token-env}, or {@code null}
     */
    record Hub(String url, List<String> pins, String tokenFile, String tokenEnv) {
        Hub {
            pins = List.copyOf(pins);
        }
    }

    static final String VENDOR_DEFAULTS = "--vendor-defaults";
    static final String STORM_DETECTION = "--storm-detection";
    static final String WAIT_FOR_LOG_MANAGER = "--wait-for-log-manager";
    static final String HUB = "--hub";
    static final String HUB_PIN = "--hub-pin";
    static final String HUB_TOKEN_FILE = "--hub-token-file";
    static final String HUB_TOKEN_ENV = "--hub-token-env";

    /** Any {@code --hub} option, as an option of its own: {@code --hub=}, {@code --hub-pin=}, … */
    private static final java.util.regex.Pattern HUB_OPTION = java.util.regex.Pattern.compile(
            "(?:^|,)\\s*--hub(?:-[a-z]+)*\\s*=");

    AgentArguments {
        warnings = List.copyOf(warnings);
    }

    /** No hub options. */
    AgentArguments(Optional<Path> vendorDefaults, boolean stormDetection, boolean waitForLogManager,
            List<String> warnings) {
        this(vendorDefaults, stormDetection, waitForLogManager, null, warnings);
    }

    /** No {@code --storm-detection}: storm detection starts disabled. */
    AgentArguments(Optional<Path> vendorDefaults, List<String> warnings) {
        this(vendorDefaults, false, false, warnings);
    }

    /**
     * Whether {@code args} gives any {@code --hub} option, looked for before anything else is parsed (doc/specs/hub.md
     * S6, #12): such a JVM is managed even if the arguments can't be read. Never throws.
     */
    static boolean mentionsHub(String args) {
        return args != null && HUB_OPTION.matcher(args).find();
    }

    static AgentArguments parse(String args, Path workingDirectory) {
        List<String> warnings = new ArrayList<>();
        Path vendorDefaults = null;
        Boolean stormDetection = null;
        Boolean waitForLogManager = null;
        String hubUrl = null;
        List<String> hubPins = new ArrayList<>();
        String hubTokenFile = null;
        String hubTokenEnv = null;
        boolean hubGiven = false;
        if (args == null || args.isBlank()) {
            return new AgentArguments(Optional.empty(), warnings);
        }
        for (String option : args.split(",(?=--)")) {
            String trimmed = option.strip();
            if (trimmed.isEmpty()) {
                continue;
            }
            int equals = trimmed.indexOf('=');
            if (!trimmed.startsWith("--") || equals < 0) {
                warnings.add("ignoring agent argument '" + trimmed + "' -- expected --name=value");
                continue;
            }
            String name = trimmed.substring(0, equals).strip();
            String value = trimmed.substring(equals + 1).strip();
            switch (name) {
                case VENDOR_DEFAULTS -> {
                    if (value.isEmpty()) {
                        warnings.add("ignoring " + VENDOR_DEFAULTS + " -- it needs a file path");
                    } else if (vendorDefaults != null) {
                        warnings.add(VENDOR_DEFAULTS + " is given more than once -- using the first, "
                                + vendorDefaults);
                    } else {
                        try {
                            vendorDefaults = workingDirectory.resolve(value).toAbsolutePath().normalize();
                        } catch (InvalidPathException e) {
                            warnings.add("ignoring " + VENDOR_DEFAULTS + " -- '" + value + "' is not a valid path");
                        }
                    }
                }
                case STORM_DETECTION -> {
                    Boolean parsed = onOff(value);
                    if (parsed == null) {
                        warnings.add("ignoring " + STORM_DETECTION + "=" + value + " -- expected on or off");
                    } else if (stormDetection != null) {
                        warnings.add(STORM_DETECTION + " is given more than once -- using the first, "
                                + (stormDetection ? "on" : "off"));
                    } else {
                        stormDetection = parsed;
                    }
                }
                case WAIT_FOR_LOG_MANAGER -> {
                    Boolean parsed = onOff(value);
                    if (parsed == null) {
                        warnings.add("ignoring " + WAIT_FOR_LOG_MANAGER + "=" + value + " -- expected on or off");
                    } else if (waitForLogManager != null) {
                        warnings.add(WAIT_FOR_LOG_MANAGER + " is given more than once -- using the first, "
                                + (waitForLogManager ? "on" : "off"));
                    } else {
                        waitForLogManager = parsed;
                    }
                }
                case HUB -> {
                    hubGiven = true;
                    if (hubUrl != null) {
                        warnings.add(HUB + " is given more than once -- using the first");
                    } else {
                        hubUrl = value;
                    }
                }
                case HUB_PIN -> {
                    hubGiven = true;
                    hubPins.add(value);
                }
                case HUB_TOKEN_FILE -> {
                    hubGiven = true;
                    if (hubTokenFile != null) {
                        warnings.add(HUB_TOKEN_FILE + " is given more than once -- using the first");
                    } else {
                        try {
                            hubTokenFile = value.isEmpty() ? null : workingDirectory.resolve(value).toAbsolutePath()
                                    .normalize().toString();
                        } catch (InvalidPathException e) {
                            hubTokenFile = value; // the hub settings check refuses it, and says so once (#12)
                        }
                    }
                }
                case HUB_TOKEN_ENV -> {
                    hubGiven = true;
                    if (hubTokenEnv != null) {
                        warnings.add(HUB_TOKEN_ENV + " is given more than once -- using the first");
                    } else {
                        hubTokenEnv = value;
                    }
                }
                default -> warnings.add("ignoring unknown agent argument '" + name + "'");
            }
        }
        Hub hub = hubGiven ? new Hub(hubUrl, hubPins, hubTokenFile, hubTokenEnv) : null;
        return new AgentArguments(Optional.ofNullable(vendorDefaults), Boolean.TRUE.equals(stormDetection),
                Boolean.TRUE.equals(waitForLogManager), hub, warnings);
    }

    /** {@code on} or {@code off}, any case; {@code null} for anything else. */
    private static Boolean onOff(String value) {
        if (value.equalsIgnoreCase("on")) {
            return Boolean.TRUE;
        }
        if (value.equalsIgnoreCase("off")) {
            return Boolean.FALSE;
        }
        return null;
    }
}
