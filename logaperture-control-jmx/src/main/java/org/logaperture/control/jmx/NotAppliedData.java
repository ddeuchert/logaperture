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
package org.logaperture.control.jmx;

import org.logaperture.core.NotApplied;

import java.beans.ConstructorProperties;
import java.util.List;

/**
 * One logging context a rule is in but can't act in -- the MXBean shape of {@link NotApplied},
 * doc/specs/rules-need-support.md R4. Added to {@link RuleData} within 1.x, so only ever added to.
 */
public final class NotAppliedData {

    private final String context;
    private final String framework;
    private final String reason;

    @ConstructorProperties({"context", "framework", "reason"})
    public NotAppliedData(String context, String framework, String reason) {
        this.context = context;
        this.framework = framework;
        this.reason = reason;
    }

    static NotAppliedData[] from(List<NotApplied> contexts) {
        return contexts.stream()
                .map(notApplied -> new NotAppliedData(notApplied.context(), notApplied.framework(),
                        notApplied.reason()))
                .toArray(NotAppliedData[]::new);
    }

    /** The context's stable key. */
    public String getContext() {
        return context;
    }

    /** The framework and its version ("Logback 1.5.12"). */
    public String getFramework() {
        return framework;
    }

    /** Why the rule does nothing there. */
    public String getReason() {
        return reason;
    }
}
