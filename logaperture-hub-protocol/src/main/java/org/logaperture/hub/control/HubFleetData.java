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
package org.logaperture.hub.control;

import java.beans.ConstructorProperties;

/** One fleet with saved settings, as the hub has loaded it (doc/specs/hub.md, spike #8 and #16). */
public final class HubFleetData {

    private final String name;
    private final long revision;
    private final boolean available;
    private final String reason;
    private final int settings;
    private final int nodes;

    /**
     * @param revision  the last saved revision, or 0 when unavailable
     * @param available whether the hub knows this fleet's settings; when not, nodes keep theirs and changes are
     *                  refused (#8)
     * @param reason    why it is unavailable, or an empty string
     */
    @ConstructorProperties({"name", "revision", "available", "reason", "settings"})
    public HubFleetData(String name, long revision, boolean available, String reason, int settings) {
        this(name, revision, available, reason, settings, 0);
    }

    /** @param nodes how many nodes of the fleet are connected (added in slice 2: a hub before it has none) */
    @ConstructorProperties({"name", "revision", "available", "reason", "settings", "nodes"})
    public HubFleetData(String name, long revision, boolean available, String reason, int settings, int nodes) {
        this.nodes = nodes;
        this.name = name;
        this.revision = revision;
        this.available = available;
        this.reason = reason == null ? "" : reason;
        this.settings = settings;
    }

    public String getName() {
        return name;
    }

    public long getRevision() {
        return revision;
    }

    public boolean isAvailable() {
        return available;
    }

    public String getReason() {
        return reason;
    }

    /** How many settings the fleet holds. */
    public int getSettings() {
        return settings;
    }

    /** How many of the fleet's nodes are connected now. */
    public int getNodes() {
        return nodes;
    }
}
