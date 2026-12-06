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

/**
 * What a backup's comparison shows, or what a repair would do or did: {@code logctl hub compare}, {@code restore},
 * {@code rebuild-list}, {@code start-empty} and {@code delete-fleet} (doc/specs/hub.md "Administration", slice 6).
 *
 * @param done            whether it was carried out; {@code false} for a preview and for {@code compare}
 * @param waitingForServe whether the hub now waits for {@code logctl hub serve}, as after any repair in maintenance
 * @param serving         whether the hub answers nodes now, so a fleet a repair saved reaches its connected nodes
 * @param items           what changes, fleet by fleet, in order
 * @param warnings        what the operator should know before going on
 */
public final class HubRepairData {

    private final boolean done;
    private final boolean waitingForServe;
    private final boolean serving;
    private final List<HubRepairItemData> items;
    private final List<String> warnings;

    @ConstructorProperties({"done", "waitingForServe", "serving", "items", "warnings"})
    public HubRepairData(boolean done, boolean waitingForServe, boolean serving, List<HubRepairItemData> items,
            List<String> warnings) {
        this.done = done;
        this.waitingForServe = waitingForServe;
        this.serving = serving;
        this.items = List.copyOf(items);
        this.warnings = List.copyOf(warnings);
    }

    public boolean isDone() {
        return done;
    }

    public boolean isWaitingForServe() {
        return waitingForServe;
    }

    public boolean isServing() {
        return serving;
    }

    public List<HubRepairItemData> getItems() {
        return items;
    }

    public List<String> getWarnings() {
        return warnings;
    }
}
