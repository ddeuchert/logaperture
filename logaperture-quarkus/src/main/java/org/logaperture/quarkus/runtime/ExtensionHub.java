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
package org.logaperture.quarkus.runtime;

import io.quarkus.runtime.LaunchMode;
import org.eclipse.microprofile.config.ConfigProvider;

import java.util.Locale;

/**
 * Whether the extension makes this application a managed node (doc/specs/hub.md "Starting a managed node", #12, Q9).
 * Loads no engine class, so the recorder can ask while the agent owns the JVM.
 */
final class ExtensionHub {

    private static final String PREFIX = "quarkus.logaperture.hub.";
    private static final String OPT_IN = PREFIX + "dev.and.test";

    /** What the extension does with its hub settings in this start. */
    enum Route {
        /** No {@code quarkus.logaperture.hub.*}: an ordinary node. */
        NONE,
        /** A managed node. */
        MANAGED,
        /** Hub settings, but dev or test mode without the opt-in: an ordinary node, said once (Q9). */
        OFF_IN_DEV_OR_TEST
    }

    private ExtensionHub() {
    }

    static Route route(boolean named, LaunchMode mode, boolean devAndTest) {
        if (!named) {
            return Route.NONE;
        }
        return mode != null && mode.isDevOrTest() && !devAndTest ? Route.OFF_IN_DEV_OR_TEST : Route.MANAGED;
    }

    /**
     * Whether any {@code quarkus.logaperture.hub.*} setting is given, apart from the opt-in, even blank or misspelled
     * (#12): Quarkus reads a blank value as none, and a misspelled one as no setting of ours, and either would quietly
     * leave the node open to {@code logctl}. The configuration's own names are asked as well as the mapping's values;
     * names that can't be listed count as a hub setting, so a node never falls open because its configuration
     * couldn't be read (#12). Its settings are then checked as given, and a problem stated once.
     */
    static boolean named(LogApertureConfig.Hub hub) {
        if (hub.url().isPresent() || hub.pins().isPresent() || hub.tokenFile().isPresent()
                || hub.tokenEnv().isPresent()) {
            return true;
        }
        try {
            return named(ConfigProvider.getConfig().getPropertyNames());
        } catch (RuntimeException unreadable) {
            return true;
        }
    }

    /**
     * Whether {@code names} holds a hub setting: a property ({@code quarkus.logaperture.hub.url}) or its environment
     * variable ({@code QUARKUS_LOGAPERTURE_HUB_URL}). A name for another profile ({@code %prod.…}, {@code _PROD_…})
     * isn't this start's: the active profile's come without the prefix.
     */
    static boolean named(Iterable<String> names) {
        for (String name : names) {
            String normal = name.toLowerCase(Locale.ROOT).replace('_', '.').replace('-', '.');
            if (normal.startsWith(PREFIX) && !normal.equals(OPT_IN)) {
                return true;
            }
        }
        return false;
    }
}
