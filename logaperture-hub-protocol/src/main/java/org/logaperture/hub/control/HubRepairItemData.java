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

/**
 * One line of a backup's comparison or a repair's preview (doc/specs/hub.md "Administration", slice 6).
 *
 * @param fleet  the fleet it is about, or empty for the fleet list as a whole
 * @param action stable, for scripts: {@code add-setting}, {@code remove-setting}, {@code unchanged},
 *               {@code new-fleet}, {@code replace-unavailable}, {@code only-on-hub}, {@code unavailable-in-backup},
 *               {@code list}, {@code missing}, {@code start-empty}, {@code delete}, {@code kept-copy}
 * @param detail what it means, in words: the setting, the reason, or the file
 */
public final class HubRepairItemData {

    private final String fleet;
    private final String action;
    private final String detail;

    @ConstructorProperties({"fleet", "action", "detail"})
    public HubRepairItemData(String fleet, String action, String detail) {
        this.fleet = fleet;
        this.action = action;
        this.detail = detail;
    }

    public String getFleet() {
        return fleet;
    }

    public String getAction() {
        return action;
    }

    public String getDetail() {
        return detail;
    }
}
