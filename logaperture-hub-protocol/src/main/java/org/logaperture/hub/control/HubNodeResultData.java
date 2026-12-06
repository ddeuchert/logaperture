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

/** How one node of a fleet stands with a revision (doc/specs/hub.md "{@code logctl} on the hub host", C7). */
public final class HubNodeResultData {

    /** Reported the revision with every setting applied. */
    public static final String APPLIED = "applied";
    /** Reported the revision, but some settings failed, are waiting or aren't supported there. */
    public static final String PARTLY = "partly";
    /** Hasn't reported the revision: still on an older one, or disconnected. */
    public static final String OUT_OF_DATE = "out-of-date";

    private final String node;
    private final String id;
    private final String state;
    private final String detail;
    private final boolean connected;
    private final long revision;

    /**
     * @param node      the node's instance name
     * @param id        the node's id
     * @param state     {@link #APPLIED}, {@link #PARTLY} or {@link #OUT_OF_DATE}
     * @param detail    what didn't apply, or why it is out of date; an empty string when applied
     * @param connected whether it is connected now
     * @param revision  the revision it last reported, or -1 for none
     */
    @ConstructorProperties({"node", "id", "state", "detail", "connected", "revision"})
    public HubNodeResultData(String node, String id, String state, String detail, boolean connected, long revision) {
        this.node = node;
        this.id = id;
        this.state = state;
        this.detail = detail == null ? "" : detail;
        this.connected = connected;
        this.revision = revision;
    }

    public String getNode() {
        return node;
    }

    public String getId() {
        return id;
    }

    public String getState() {
        return state;
    }

    public String getDetail() {
        return detail;
    }

    public boolean isConnected() {
        return connected;
    }

    public long getRevision() {
        return revision;
    }
}
