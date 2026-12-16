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
package org.logaperture.hub;

import org.logaperture.hub.control.HubRefusedException;
import org.logaperture.hub.protocol.FleetChange;
import org.logaperture.hub.protocol.JsonException;
import org.logaperture.hub.protocol.Setting;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Works out a fleet's next settings from one {@code logctl} change (doc/specs/hub.md "{@code logctl} on the hub host").
 * Pure: the hub saves what this returns. A change that leaves the settings as they were saves nothing.
 *
 * <p>The rules follow {@code logctl}'s own on one JVM: a logger has at most one level; {@code reset logger} removes its
 * level and the rules on it; a reset leaves {@code sticky} settings alone unless {@code --include-sticky} is given;
 * {@code alter rule} changes only what it names and keeps the rule's id.
 */
final class FleetChanges {

    /**
     * @param next    the fleet's settings after the change
     * @param changed whether they differ from before
     * @param changes one line per setting added, changed or removed
     * @param notes   what was left alone and why
     * @param ruleId  the id of the rule {@code add rule} made, or {@code null}
     */
    record Result(List<Setting> next, boolean changed, List<String> changes, List<String> notes, String ruleId) {
    }

    private FleetChanges() {
    }

    /**
     * @param current the fleet's settings now, each with the time it has left
     * @param newId   a fresh random id, never one in {@code current}
     * @throws HubRefusedException {@code NOT_APPLICABLE} when the change doesn't apply
     */
    static Result apply(String fleet, List<Setting> current, FleetChange change, long nowMillis,
            Supplier<String> newId) {
        try {
            return switch (change.kind()) {
                case SET_LEVEL -> setLevel(current, change, nowMillis, newId);
                case RESET_LOGGER -> remove(fleet, current, change,
                        setting -> setting.logger() != null && change.loggerNames().contains(setting.logger()),
                        String.join(", ", change.loggerNames()) + (change.loggerNames().size() == 1 ? " has" : " have")
                                + " no fleet settings in " + fleet + ".");
                case RESET_LOGGERS -> remove(fleet, current, change, setting -> setting.kind() == Setting.Kind.LEVEL,
                        "Fleet " + fleet + " sets no logger levels.");
                case ADD_RULE -> addRule(current, change, nowMillis, newId);
                case ALTER_RULE -> alterRule(fleet, current, change, nowMillis);
                case RESET_RULE -> {
                    rule(fleet, current, change.ruleId());
                    yield remove(fleet, current, change, setting -> setting.id().equals(change.ruleId()), null);
                }
                case RESET_RULES -> remove(fleet, current, change, FleetChanges::isRule,
                        "Fleet " + fleet + " has no rules.");
                case SET_HANDLER -> setHandler(current, change, nowMillis, newId);
                case RESET_HANDLER -> remove(fleet, current, change, setting -> setting.kind() == Setting.Kind.HANDLER
                        && change.handler().equals(setting.handler()), "Fleet " + fleet + " sets nothing on handler "
                        + change.handler() + ".");
                case RESET_HANDLERS -> remove(fleet, current, change,
                        setting -> setting.kind() == Setting.Kind.HANDLER, "Fleet " + fleet + " sets no handlers.");
                case SET_DEFAULT_HANDLERS -> setDefaultHandlers(current, change, nowMillis, newId);
                case ENABLE_STORMS, DISABLE_STORMS -> setStorms(current, change, nowMillis, newId);
                // As on one JVM, the default handlers are reset without --include-sticky, though they are kept
                case RESET_DEFAULT_HANDLERS -> remove(fleet, current, change.withIncludeSticky(),
                        setting -> setting.kind() == Setting.Kind.DEFAULT_HANDLERS,
                        "Fleet " + fleet + " doesn't set the default handlers.");
            };
        } catch (JsonException e) {
            throw notApplicable(e.getMessage() + ".");
        }
    }

    /** {@code set logger}, on one logger or on each of a pattern's matches, all in one revision (M7). */
    private static Result setLevel(List<Setting> current, FleetChange change, long nowMillis, Supplier<String> newId) {
        List<Setting> next = current;
        List<String> changes = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (String logger : change.loggerNames()) {
            next = setOneLevel(next, logger, change, nowMillis, newId, changes, notes);
        }
        return new Result(next, !changes.isEmpty(), changes, notes, null);
    }

    private static List<Setting> setOneLevel(List<Setting> current, String logger, FleetChange change,
            long nowMillis, Supplier<String> newId, List<String> changes, List<String> notes) {
        for (Setting setting : current) {
            // Set again as it is: nothing to save. ('for' again restarts its time, which is a change.)
            if (setting.kind() == Setting.Kind.LEVEL && setting.logger().equals(logger)
                    && setting.level().equals(change.level()) && setting.tier() == Setting.Tier.STICKY
                    && change.tier() == Setting.Tier.STICKY && Objects.equals(setting.reason(), change.reason())
                    && setting.keepHandlers() == change.keepHandlers() && setting.force() == change.force()) {
                notes.add(logger + " already is " + change.level() + " (sticky).");
                return current;
            }
        }
        Setting level = new Setting(newId.get(), Setting.Kind.LEVEL, logger, change.level(), null, null, 0,
                false, change.tier(), change.forMillis(), change.reason(), change.operator(), nowMillis,
                change.request()).withKeepHandlers(change.keepHandlers()).withForce(change.force());
        List<Setting> next = new ArrayList<>();
        String replaced = null;
        for (Setting setting : current) {
            if (setting.kind() == Setting.Kind.LEVEL && setting.logger().equals(logger)) {
                next.add(level); // in its place, so the order of the others doesn't change
                replaced = setting.level() + " " + tier(setting);
            } else {
                next.add(setting);
            }
        }
        if (replaced == null) {
            next.add(level);
        }
        changes.add(logger + " → " + change.level() + " (" + tier(level) + ")"
                + (replaced == null ? "" : ", was " + replaced) + (change.keepHandlers() ? ", handlers kept" : "")
                + (change.force() ? ", and the loggers under it" : ""));
        return next;
    }

    /**
     * {@code enable storms} or {@code disable storms}: one setting, replaced in place (M11). Sticky as it is saves
     * nothing; {@code for} again restarts its time.
     */
    private static Result setStorms(List<Setting> current, FleetChange change, long nowMillis,
            Supplier<String> newId) {
        boolean enable = change.kind() == FleetChange.Kind.ENABLE_STORMS;
        for (Setting setting : current) {
            if (setting.kind() == Setting.Kind.STORMS && setting.enabled() == enable
                    && setting.tier() == Setting.Tier.STICKY && change.tier() == Setting.Tier.STICKY
                    && Objects.equals(setting.reason(), change.reason())) {
                return new Result(current, false, List.of(), List.of("Storm detection already is "
                        + position(enable) + " (sticky)."), null);
            }
        }
        Setting chosen = Setting.storms(newId.get(), enable, change.tier(), change.forMillis(), change.reason(),
                change.operator(), nowMillis, change.request());
        List<Setting> next = new ArrayList<>();
        String replaced = null;
        for (Setting setting : current) {
            if (setting.kind() == Setting.Kind.STORMS) {
                next.add(chosen);
                replaced = position(setting.enabled()) + " " + tier(setting);
            } else {
                next.add(setting);
            }
        }
        if (replaced == null) {
            next.add(chosen);
        }
        return new Result(next, true, List.of("storm detection → " + position(enable) + " (" + tier(chosen) + ")"
                + (replaced == null ? "" : ", was " + replaced)), List.of(), null);
    }

    private static String position(boolean enabled) {
        return enabled ? "enabled" : "disabled";
    }

    /**
     * {@code set default-handler}: one setting, kept until reset, as on one JVM (M10). Setting the same list again
     * saves nothing.
     */
    private static Result setDefaultHandlers(List<Setting> current, FleetChange change, long nowMillis,
            Supplier<String> newId) {
        Setting chosen = Setting.defaultHandlers(newId.get(), change.handlers(), change.operator(), nowMillis,
                change.request());
        List<Setting> next = new ArrayList<>();
        String replaced = null;
        for (Setting setting : current) {
            if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
                if (setting.handlers().equals(change.handlers())) {
                    return new Result(current, false, List.of(), List.of("The default handlers already are "
                            + String.join(", ", change.handlers()) + "."), null);
                }
                next.add(chosen);
                replaced = String.join(", ", setting.handlers());
            } else {
                next.add(setting);
            }
        }
        if (replaced == null) {
            next.add(chosen);
        }
        return new Result(next, true, List.of("default handlers → " + String.join(", ", change.handlers())
                + (replaced == null ? "" : ", was " + replaced)), List.of(), null);
    }

    /**
     * {@code set handler}: a fleet has at most one setting per handler name, so setting it again replaces it, in its
     * place (doc/specs/hub-more-commands.md "Details").
     */
    private static Result setHandler(List<Setting> current, FleetChange change, long nowMillis,
            Supplier<String> newId) {
        for (Setting setting : current) {
            if (setting.kind() == Setting.Kind.HANDLER && setting.handler().equals(change.handler())
                    && setting.level().equals(change.level()) && setting.tier() == Setting.Tier.STICKY
                    && change.tier() == Setting.Tier.STICKY && Objects.equals(setting.reason(), change.reason())) {
                return new Result(current, false, List.of(), List.of("Handler " + change.handler() + " already is "
                        + change.level() + " (sticky)."), null);
            }
        }
        Setting handler = Setting.handler(newId.get(), change.handler(), change.level(), change.tier(),
                change.forMillis(), change.reason(), change.operator(), nowMillis, change.request());
        List<Setting> next = new ArrayList<>();
        String replaced = null;
        for (Setting setting : current) {
            if (setting.kind() == Setting.Kind.HANDLER && setting.handler().equals(change.handler())) {
                next.add(handler);
                replaced = setting.level() + " " + tier(setting);
            } else {
                next.add(setting);
            }
        }
        if (replaced == null) {
            next.add(handler);
        }
        String line = "handler " + change.handler() + " → " + change.level() + " (" + tier(handler) + ")"
                + (replaced == null ? "" : ", was " + replaced);
        return new Result(next, true, List.of(line), List.of(), null);
    }

    static boolean isRule(Setting setting) {
        return setting.kind() == Setting.Kind.DROP || setting.kind() == Setting.Kind.TRIM;
    }

    private static Result remove(String fleet, List<Setting> current, FleetChange change,
            java.util.function.Predicate<Setting> affected, String nothingThere) {
        List<Setting> next = new ArrayList<>();
        List<String> changes = new ArrayList<>();
        List<String> notes = new ArrayList<>();
        for (Setting setting : current) {
            if (!affected.test(setting)) {
                next.add(setting);
            } else if (setting.tier() == Setting.Tier.STICKY && !change.includeSticky()) {
                next.add(setting);
                notes.add("Kept " + describe(setting) + ": it is sticky; add --include-sticky to remove it.");
            } else {
                changes.add("Removed " + describe(setting) + ".");
            }
        }
        if (changes.isEmpty() && notes.isEmpty() && nothingThere != null) {
            notes.add(nothingThere);
        }
        return new Result(next, !changes.isEmpty(), changes, notes, null);
    }

    private static Result addRule(List<Setting> current, FleetChange change, long nowMillis, Supplier<String> newId) {
        boolean drop = change.rule() == Setting.Kind.DROP;
        refuseOtherKindsOptions(change, drop);
        Setting.Match match = new Setting.Match(change.message(), change.ignoreCase(), change.throwable(),
                change.throwableMessage(), Boolean.TRUE.equals(change.anyCause()), change.below());
        Long sample = drop && !Boolean.FALSE.equals(change.sampleFull()) ? change.sampleEveryMillis() : null;
        Setting rule = new Setting(newId.get(), change.rule(), change.logger(), null, match, sample,
                drop || change.frames() == null ? 0 : change.frames(), !drop && Boolean.TRUE.equals(
                        change.collapseCauses()), change.tier(), change.forMillis(), change.reason(),
                change.operator(), nowMillis, change.request());
        List<Setting> next = new ArrayList<>(current);
        next.add(rule);
        return new Result(next, true, List.of("Added " + describe(rule) + "."), List.of(), rule.id());
    }

    private static Result alterRule(String fleet, List<Setting> current, FleetChange change, long nowMillis) {
        Setting old = rule(fleet, current, change.ruleId());
        boolean drop = old.kind() == Setting.Kind.DROP;
        refuseOtherKindsOptions(change, drop);
        Setting.Match was = old.match();
        String message = change.clearMessage() ? null : change.message() != null ? change.message() : was.message();
        boolean ignoreCase = change.clearMessage() ? false : change.message() != null ? change.ignoreCase()
                : was.ignoreCase();
        String throwable = change.clearThrowable() ? null : change.throwable() != null ? change.throwable()
                : was.throwable();
        String throwableMessage = change.clearThrowableMessage() ? null : change.throwableMessage() != null
                ? change.throwableMessage() : was.throwableMessage();
        boolean anyCause = change.anyCause() != null ? change.anyCause() : was.anyCause();
        String below = change.below() != null ? change.below() : was.below();
        Setting.Match match = new Setting.Match(message, ignoreCase, throwable, throwableMessage, anyCause, below);
        Long sample = old.sampleEveryMillis();
        if (Boolean.FALSE.equals(change.sampleFull())) {
            sample = null;
        } else if (change.sampleEveryMillis() != null) {
            sample = change.sampleEveryMillis();
        }
        int frames = change.frames() != null ? change.frames() : old.frames();
        boolean collapse = change.collapseCauses() != null ? change.collapseCauses() : old.collapseCauses();
        Setting.Tier tier = change.tier() != null ? change.tier() : old.tier();
        Long timeLeft = change.tier() != null ? change.forMillis() : old.timeLeftMillis();
        String reason = change.reason() != null ? change.reason() : old.reason();
        Setting altered = new Setting(old.id(), old.kind(), old.logger(), null, match, sample, frames, collapse, tier,
                timeLeft, reason, change.operator(), nowMillis, change.request());
        if (change.tier() == null && match.equals(was) && Objects.equals(sample, old.sampleEveryMillis())
                && frames == old.frames() && collapse == old.collapseCauses() && Objects.equals(reason, old.reason())) {
            return new Result(current, false, List.of(), List.of("Rule " + old.id() + " already is as asked."), null);
        }
        List<Setting> next = new ArrayList<>();
        for (Setting setting : current) {
            next.add(setting == old ? altered : setting);
        }
        return new Result(next, true, List.of("Changed " + describe(altered) + "."), List.of(), null);
    }

    /** The rule with {@code id}, or a refusal naming the fleet's rules. */
    private static Setting rule(String fleet, List<Setting> current, String id) {
        List<String> ids = new ArrayList<>();
        for (Setting setting : current) {
            if (isRule(setting)) {
                if (setting.id().equals(id)) {
                    return setting;
                }
                ids.add(setting.id());
            }
        }
        throw notApplicable("Fleet " + fleet + " has no rule " + id + "."
                + (ids.isEmpty() ? " It has no rules." : " Its rules: " + String.join(", ", ids) + "."));
    }

    private static void refuseOtherKindsOptions(FleetChange change, boolean drop) {
        if (drop && (change.frames() != null || change.collapseCauses() != null)) {
            throw notApplicable("--frames and --collapse-causes apply to trim rules, not drop rules.");
        }
        if (!drop && (change.sampleFull() != null || change.sampleEveryMillis() != null)) {
            throw notApplicable("--sample-full and --no-sample-full apply to drop rules, not trim rules.");
        }
    }

    /** One setting, as the change lines and the audit name it. */
    static String describe(Setting setting) {
        if (setting.kind() == Setting.Kind.LEVEL) {
            return "level " + setting.level() + " on " + setting.logger() + " (" + tier(setting)
                    + (setting.keepHandlers() ? ", handlers kept" : "") + (setting.force() ? ", forced" : "") + ")";
        }
        if (setting.kind() == Setting.Kind.DEFAULT_HANDLERS) {
            return "the default handlers " + String.join(", ", setting.handlers());
        }
        if (setting.kind() == Setting.Kind.STORMS) {
            return "storm detection " + position(setting.enabled()) + " (" + tier(setting) + ")";
        }
        if (setting.kind() == Setting.Kind.HANDLER) {
            return "level " + setting.level() + " on handler " + setting.handler() + " (" + tier(setting) + ")";
        }
        return "rule " + setting.id() + " (" + setting.kind().name().toLowerCase(java.util.Locale.ROOT) + " on "
                + setting.logger() + ", " + tier(setting) + ")";
    }

    static String tier(Setting setting) {
        return setting.tier() == Setting.Tier.STICKY ? "sticky" : "for " + duration(setting.timeLeftMillis());
    }

    /** {@code 4h}, {@code 1h 30m}, {@code 45s}: whole units, the two largest. */
    static String duration(long millis) {
        Duration d = Duration.ofMillis(millis);
        long days = d.toDays();
        long hours = d.toHoursPart();
        long minutes = d.toMinutesPart();
        long seconds = d.toSecondsPart();
        List<String> parts = new ArrayList<>();
        if (days > 0) {
            parts.add(days + "d");
        }
        if (hours > 0) {
            parts.add(hours + "h");
        }
        if (minutes > 0) {
            parts.add(minutes + "m");
        }
        if (seconds > 0 || parts.isEmpty()) {
            parts.add(seconds + "s");
        }
        return String.join(" ", parts.subList(0, Math.min(2, parts.size())));
    }

    private static HubRefusedException notApplicable(String message) {
        return new HubRefusedException(HubRefusedException.NOT_APPLICABLE, message);
    }
}
