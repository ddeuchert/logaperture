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
import java.util.List;

/** Every node of a fleet, connected or recently disconnected, against one revision (C7). */
public final class HubResultsData {

    private final String fleet;
    private final long revision;
    private final List<HubNodeResultData> nodes;

    @ConstructorProperties({"fleet", "revision", "nodes"})
    public HubResultsData(String fleet, long revision, List<HubNodeResultData> nodes) {
        this.fleet = fleet;
        this.revision = revision;
        this.nodes = List.copyOf(nodes);
    }

    public String getFleet() {
        return fleet;
    }

    public long getRevision() {
        return revision;
    }

    /** Connected nodes first, then disconnected ones, each by name. */
    public List<HubNodeResultData> getNodes() {
        return nodes;
    }
}
