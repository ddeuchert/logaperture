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

/**
 * Whether this JVM is a managed node: one started with {@code --hub} (doc/specs/hub.md S6, #12, #15). Set once, by the
 * delivery route, before any container opens its state store. The agent never clears it; the Quarkus extension does when
 * it stops ({@link #leave}), so that a dev-mode reload reads its settings afresh.
 *
 * <p>A managed node takes its settings only from its hub: it opens no state file (and leaves an existing one alone),
 * registers no platform MBean and sets no {@code logaperture.version}. Instead it sets {@link #FLEET_PROPERTY} and
 * {@link #HUB_PROPERTY}, so that {@code logctl} finds it and refuses it by name (exit 6), naming where its logging is
 * changed instead.
 */
public final class ManagedMode {

    /** The fleet a managed node belongs to: its own discovery marker, read by {@code logctl}. */
    public static final String FLEET_PROPERTY = "logaperture.managed.fleet";

    /** The address of the hub a managed node takes its settings from, {@code host[:port]}. */
    public static final String HUB_PROPERTY = "logaperture.managed.hub";

    private static volatile boolean managed;

    private ManagedMode() {
    }

    /**
     * Makes this JVM a managed node, and sets its markers. {@code fleet} and {@code hub} are as given, or {@code "?"}
     * when the settings couldn't be read: a node with unusable hub settings is still managed (#12).
     */
    public static void enter(String fleet, String hub) {
        managed = true;
        System.setProperty(FLEET_PROPERTY, fleet == null || fleet.isBlank() ? "?" : fleet);
        System.setProperty(HUB_PROPERTY, hub == null || hub.isBlank() ? "?" : hub);
    }

    /** Whether this JVM is a managed node. */
    public static boolean isManaged() {
        return managed;
    }

    /**
     * Back to unmanaged, with the markers cleared: the Quarkus extension's stop, once its client has stopped, so the next
     * start in this JVM (a dev-mode reload) decides afresh from its settings.
     */
    public static void leave() {
        managed = false;
        System.clearProperty(FLEET_PROPERTY);
        System.clearProperty(HUB_PROPERTY);
    }

    /** For tests: back to unmanaged, with the markers cleared. */
    static void reset() {
        leave();
    }
}
