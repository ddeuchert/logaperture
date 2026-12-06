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

/** A node connected to a fleet, as a read picks its nodes (doc/specs/hub.md slice 4, #3). */
public final class HubNodeData {

    private final String node;
    private final String id;
    private final String agentVersion;
    private final boolean reads;

    /**
     * @param node         the node's instance name
     * @param id           the node's id, random for each start (C9)
     * @param agentVersion the node's agent or extension version
     * @param reads        whether it answers reads; an older node doesn't
     */
    @ConstructorProperties({"node", "id", "agentVersion", "reads"})
    public HubNodeData(String node, String id, String agentVersion, boolean reads) {
        this.node = node;
        this.id = id;
        this.agentVersion = agentVersion;
        this.reads = reads;
    }

    public String getNode() {
        return node;
    }

    public String getId() {
        return id;
    }

    public String getAgentVersion() {
        return agentVersion;
    }

    public boolean isReads() {
        return reads;
    }
}
