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

import org.logaperture.api.LogRule;

import java.util.List;

/**
 * A {@link LogRule} tagged with its owning context's stable key and its
 * current hit count -- {@link AggregateLevelControl#listRules()}'s row
 * shape. {@link LogRule} is an interface implemented by varying concrete
 * types (unlike {@code Storm}/{@code LoggerByteCount}, which are records
 * with their own {@code withContext} copy method), so context-stamping
 * happens at this wrapper level instead of on the domain object itself.
 * {@code context} is the owning service's key when produced directly by a
 * single-context {@link RuleService}. {@code AggregateLevelControl} rolls a
 * rule's per-context rows into one and always stamps {@code "system"}: a rule
 * applies to the whole JVM (doc/specs/rule-multi-context.md M7).
 *
 * @param hitCount how many candidate events this rule has matched so far --
 *                 doc/specs/drop-rule.md "Safety set", filtering-epic.md
 *                 Decision #9 ("hit counts are per event"). {@code 0} for a
 *                 rule that has never matched.
 * @param origin   {@code "vendor-defaults"} for a rule from the vendor defaults
 *                 file, {@code null} for one an operator added --
 *                 doc/specs/vendor-defaults.md "Rules"
 * @param toNative a vendor rule switched off until restart with {@code reset rule … --to-native}
 *                 (doc/specs/alter-rule.md "Reset", A8); always {@code false} for an operator rule
 * @param altered  a vendor rule with an {@code alter rule} override on top of the vendor's
 *                 definition (doc/specs/alter-rule.md "Vendor rules", A7); always {@code false}
 *                 for an operator rule, whose alterations change it in place
 * @param notAppliedIn the contexts this rule is in but can't act in, because their framework doesn't apply its
 *                     action (doc/specs/rules-need-support.md R3); empty when it acts everywhere, and on a row
 *                     a single-context {@link RuleService} produces
 */
public record RuleView(LogRule rule, String context, long hitCount, String origin, boolean toNative,
        boolean altered, String recipe, List<NotApplied> notAppliedIn) {

    public RuleView {
        notAppliedIn = notAppliedIn == null ? List.of() : List.copyOf(notAppliedIn);
    }

    /** Acting in every context it is in. */
    public RuleView(LogRule rule, String context, long hitCount, String origin, boolean toNative, boolean altered,
            String recipe) {
        this(rule, context, hitCount, origin, toNative, altered, recipe, List.of());
    }

    /** Not made by a recipe. */
    public RuleView(LogRule rule, String context, long hitCount, String origin, boolean toNative, boolean altered) {
        this(rule, context, hitCount, origin, toNative, altered, null);
    }

    /** {@code hitCount} defaults to {@code 0} -- most call sites outside {@link RuleService} itself just tag a context. */
    public RuleView(LogRule rule, String context) {
        this(rule, context, 0L);
    }

    /** An operator rule: no origin, never switched off or altered-over-a-baseline. */
    public RuleView(LogRule rule, String context, long hitCount) {
        this(rule, context, hitCount, null, false, false);
    }

    /** This same row, stamped with its owning context's stable key. */
    public RuleView withContext(String context) {
        return new RuleView(rule, context, hitCount, origin, toNative, altered, recipe, notAppliedIn);
    }

    /** This same row, naming the contexts it can't act in. */
    public RuleView withNotAppliedIn(List<NotApplied> contexts) {
        return new RuleView(rule, context, hitCount, origin, toNative, altered, recipe, contexts);
    }
}
