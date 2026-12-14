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
package org.logaperture.cli;

import org.logaperture.control.jmx.RuleData;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A rule as the operator sees it: one thing, whichever id each instance of a target gave it
 * (doc/specs/guided-commands-every-mode.md P5). On one JVM and in a fleet it has one id.
 *
 * @param rule  the rule, as the first instance that has it lists it
 * @param ids   its id on each instance that has it
 * @param asked how many instances were asked and answered
 */
record RuleChoice(RuleData rule, Map<String, String> ids, int asked) {

    /** More instances than this are counted rather than named. */
    private static final int NAMED = 3;

    /** The rules of every instance, each once, in the order the instances list them. */
    static List<RuleChoice> merge(Map<String, List<RuleData>> byInstance) {
        Map<String, RuleChoice> choices = new LinkedHashMap<>();
        byInstance.forEach((instance, rules) -> {
            Map<String, Integer> seen = new HashMap<>(); // an instance may have the same rule twice: two choices
            for (RuleData rule : rules) {
                String key = key(rule);
                key += "#" + seen.merge(key, 1, Integer::sum);
                choices.computeIfAbsent(key, unseen -> new RuleChoice(rule, new LinkedHashMap<>(), byInstance.size()))
                        .ids().put(instance, rule.getId());
            }
        });
        return new ArrayList<>(choices.values());
    }

    /** What makes two rules the same: all they do, and the kind of lifetime. How much of it is left may differ. */
    private static String key(RuleData rule) {
        return rule.getAction() + " " + RuleExpression.quote(rule.getLoggerName()) + " " + RuleExpression.of(rule) + " "
                + rule.getTier() + " " + rule.getOrigin() + " " + rule.isAltered() + " " + rule.isToNative();
    }

    /** Its instances by the id they know it by: one entry for each command it takes. */
    Map<String, List<String>> instancesById() {
        Map<String, List<String>> byId = new LinkedHashMap<>();
        ids.forEach((instance, id) -> byId.computeIfAbsent(id, unseen -> new ArrayList<>()).add(instance));
        return byId;
    }

    /** {@code r1}, or {@code r1, r3} when the instances call it differently. */
    String idText() {
        return String.join(", ", instancesById().keySet());
    }

    /** {@code on 1 of 2} when not every instance has it, else {@code null}. */
    String partly() {
        return ids.size() < asked ? "on " + ids.size() + " of " + asked : null;
    }

    /**
     * {@code r1 on pod-a, pod-b; r3 on pod-c} when the instances call it differently or only some have it, else {@code
     * null}.
     */
    String whichIs() {
        Map<String, List<String>> byId = instancesById();
        if (byId.size() == 1 && ids.size() == asked) {
            return null;
        }
        List<String> parts = new ArrayList<>();
        byId.forEach((id, on) -> parts.add(id + " on "
                + (on.size() > NAMED ? on.size() + " instances" : String.join(", ", on))));
        return String.join("; ", parts);
    }

    /** The rule only where it has {@code id}. */
    RuleChoice only(String id) {
        Map<String, String> there = new LinkedHashMap<>(ids);
        there.values().removeIf(other -> !other.equals(id));
        return new RuleChoice(rule, there, asked);
    }
}
