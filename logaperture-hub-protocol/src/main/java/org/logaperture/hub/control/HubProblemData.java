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
 * One reason the hub is in maintenance (doc/specs/hub.md, Q7.6).
 *
 * @param code    stable, for scripts: {@code storage-missing}, {@code not-set-up}, {@code list-missing},
 *                {@code list-damaged}, {@code unlisted-file}, {@code requested}, {@code storage-failed}
 */
public final class HubProblemData {

    private final String code;
    private final String message;
    private final String repair;

    @ConstructorProperties({"code", "message", "repair"})
    public HubProblemData(String code, String message, String repair) {
        this.code = code;
        this.message = message;
        this.repair = repair;
    }

    public String getCode() {
        return code;
    }

    public String getMessage() {
        return message;
    }

    /** What the operator can do about it. */
    public String getRepair() {
        return repair;
    }
}
