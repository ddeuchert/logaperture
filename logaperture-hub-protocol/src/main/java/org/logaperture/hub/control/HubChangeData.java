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

/** What a fleet change did (doc/specs/hub.md "{@code logctl} on the hub host"). */
public final class HubChangeData {

    private final String fleet;
    private final long revision;
    private final boolean saved;
    private final String request;
    private final List<String> changes;
    private final List<String> notes;
    private final String ruleId;

    /**
     * @param fleet    the fleet's name as the hub has it
     * @param revision the revision saved, or the current one when nothing changed
     * @param saved    whether a revision was saved; {@code false} when the change changed nothing
     * @param request  the request id
     * @param changes  one line per setting added, changed or removed
     * @param notes    what was left alone and why ({@code sticky} settings kept, say)
     * @param ruleId   the id of the rule an {@code add rule} made, or an empty string
     */
    @ConstructorProperties({"fleet", "revision", "saved", "request", "changes", "notes", "ruleId"})
    public HubChangeData(String fleet, long revision, boolean saved, String request, List<String> changes,
            List<String> notes, String ruleId) {
        this.fleet = fleet;
        this.revision = revision;
        this.saved = saved;
        this.request = request;
        this.changes = List.copyOf(changes);
        this.notes = List.copyOf(notes);
        this.ruleId = ruleId == null ? "" : ruleId;
    }

    public String getFleet() {
        return fleet;
    }

    public long getRevision() {
        return revision;
    }

    public boolean isSaved() {
        return saved;
    }

    public String getRequest() {
        return request;
    }

    public List<String> getChanges() {
        return changes;
    }

    public List<String> getNotes() {
        return notes;
    }

    public String getRuleId() {
        return ruleId;
    }
}
