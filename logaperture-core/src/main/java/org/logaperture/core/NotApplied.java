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

import java.util.Objects;

/**
 * One logging context a rule is in but can't act in: its framework doesn't apply that rule action --
 * doc/specs/rules-need-support.md R3, R4.
 *
 * @param context   the context's stable key
 * @param framework the framework and its version, as {@code logctl env} names it ("Logback 1.5.12")
 * @param reason    why, for an operator ("rules aren't available on Logback yet")
 */
public record NotApplied(String context, String framework, String reason) {

    public NotApplied {
        Objects.requireNonNull(context, "context");
        Objects.requireNonNull(framework, "framework");
        Objects.requireNonNull(reason, "reason");
    }
}
