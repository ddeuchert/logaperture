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

import org.logaperture.api.HandlerRef;
import org.logaperture.control.jmx.EnvironmentReportData;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;
import org.logaperture.control.jmx.RuleData;

import java.io.InputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * {@code logctl reset} with nothing named, on a terminal (doc/specs/guided-commands.md #11–#15): lists
 * everything currently changed -- or, for {@code reset logger|handler|rule}, that kind only -- and asks
 * which to put back; asks once about sticky items and, with a vendor defaults file, whether to go back
 * to the vendor defaults or the native configuration; then prints one command per item and confirms.
 */
final class GuidedResetCommand implements EveryMode {

    static final String LOGGER = "logger";
    static final String HANDLER = "handler";
    static final String RULE = "rule";
    private static final String DEFAULT_HANDLER = "default-handler";

    private static final String INDENT = "  ";

    private final String kind;
    private final boolean includeSticky;
    private final boolean toNative;

    /**
     * @param kind          {@link #LOGGER}, {@link #HANDLER}, {@link #RULE}, or {@code null} for everything
     * @param includeSticky {@code --include-sticky} was given: sticky items are reset without asking
     * @param toNative      {@code --to-native} was given: items with a vendor baseline go to native without asking
     */
    GuidedResetCommand(String kind, boolean includeSticky, boolean toNative) {
        this.kind = kind;
        this.includeSticky = includeSticky;
        this.toNative = toNative;
    }

    /**
     * One thing that can be reset.
     *
     * @param cells       what the list shows after its number
     * @param below       a line of its own under that, or {@code null}
     * @param vendorBased it has a vendor baseline, so {@code --to-native} means something for it (#14)
     * @param vendorAsIs  an unaltered vendor rule: resetting it to the vendor defaults changes nothing (#15)
     * @param on          the name each command gives it, and the instances that command is for ({@code null}: all)
     */
    private record Item(String kind, String name, List<String> cells, String below, boolean sticky,
            boolean vendorBased, boolean vendorAsIs, Map<String, List<String>> on) {

        Item(String kind, String name, List<String> cells, boolean sticky, boolean vendorBased) {
            this(kind, name, cells, null, sticky, vendorBased, false, null);
        }
    }

    @Override
    public boolean asks() {
        return true;
    }

    @Override
    public int run(LevelControlMXBean mbean, PrintStream out, InputStream in, boolean interactive) {
        return run(mbean, out, out, in, interactive);
    }

    @Override
    public int run(LevelControlMXBean mbean, PrintStream out, PrintStream err, InputStream in, boolean interactive) {
        return run(Mode.oneJvm(mbean), out, err, in);
    }

    @Override
    public int run(Mode mode, PrintStream out, PrintStream err, InputStream in) {
        Prompter prompter = new Prompter(in, out);
        try {
            return reset(mode, prompter, err, in);
        } catch (Prompter.Cancelled cancelled) {
            out.println("Not applied.");
            return CliError.OK;
        }
    }

    private int reset(Mode mode, Prompter prompter, PrintStream err, InputStream in) {
        PrintStream out = prompter.out();
        Map<String, List<Item>> groups = inventory(mode);
        List<Item> items = new ArrayList<>();
        groups.values().forEach(items::addAll);
        if (items.isEmpty()) {
            out.println(nothingChanged());
            return CliError.OK;
        }

        out.println("Currently changed:");
        int width = Integer.toString(items.size()).length();
        int number = 0;
        for (Map.Entry<String, List<Item>> group : groups.entrySet()) {
            if (group.getValue().isEmpty()) {
                continue;
            }
            out.println(INDENT + group.getKey());
            List<String> rows = alignedRows(group.getValue());
            for (int i = 0; i < rows.size(); i++) {
                out.println(INDENT + INDENT + String.format("%" + width + "d", ++number) + "  " + rows.get(i));
                if (group.getValue().get(i).below() != null) {
                    out.println(INDENT + INDENT + " ".repeat(width + 4) + group.getValue().get(i).below());
                }
            }
        }
        List<Integer> chosen = Picker.askSelection(prompter, items.size());
        if (chosen == null) {
            throw new Prompter.Cancelled();
        }
        List<Item> picked = new ArrayList<>();
        for (int index : chosen) {
            picked.add(items.get(index - 1));
        }

        boolean resetSticky = includeSticky || askAboutSticky(prompter, picked);
        if (!resetSticky) {
            int before = picked.size();
            picked.removeIf(Item::sticky);
            int left = before - picked.size();
            if (left > 0) {
                out.println("Leaving " + left + (left == 1 ? " sticky item as it is." : " sticky items as they are."));
            }
            if (picked.isEmpty()) {
                throw new Prompter.Cancelled();
            }
        }

        boolean goNative = toNative || askVendorOrNative(mode, prompter, picked);
        if (!goNative) {
            List<Item> asIs = picked.stream().filter(Item::vendorAsIs).toList();
            for (Item item : asIs) {
                out.println("rule " + item.name() + " is already the vendor's definition.");
            }
            picked.removeAll(asIs);
            if (picked.isEmpty()) {
                out.println("Nothing to reset.");
                return CliError.OK;
            }
        }

        // Rules first: resetting a logger also removes the rules attached to it, so a picked rule's own
        // line would otherwise report nothing to reset.
        picked.sort(java.util.Comparator.comparing(item -> !item.kind().equals(RULE)));

        List<Mode.Line> lines = new ArrayList<>();
        List<Command> commands = new ArrayList<>();
        List<String> names = new ArrayList<>();
        for (Item item : picked) {
            boolean sticky = resetSticky && item.sticky();
            boolean nativeHere = goNative && item.vendorBased();
            if (item.on() == null) {
                lines.add(Mode.Line.of(args(item.kind(), item.name(), sticky, nativeHere)));
            } else {
                item.on().forEach((name, instances) ->
                        lines.add(new Mode.Line(args(item.kind(), name, sticky, nativeHere), instances)));
            }
            commands.add(command(item, sticky, nativeHere));
            names.add(item.name());
        }
        mode.confirm(prompter, lines, () -> { });
        return mode.isOneJvm() ? Commands.runEach(mode.agent(), out, err, in, true, names, commands)
                : mode.run(lines, out, err);
    }

    private String nothingChanged() {
        if (kind == null) {
            return "Nothing is changed; nothing to reset.";
        }
        return switch (kind) {
            case LOGGER -> "No logger is overridden; nothing to reset.";
            case HANDLER -> "No handler is overridden; nothing to reset.";
            default -> "No rules are attached; nothing to reset.";
        };
    }

    /** #13: one question for every sticky item picked; {@code false} when none is sticky. */
    private static boolean askAboutSticky(Prompter prompter, List<Item> picked) {
        long sticky = picked.stream().filter(Item::sticky).count();
        if (sticky == 0) {
            return false;
        }
        String question = picked.size() == 1 ? "This is sticky -- it is kept across restarts. Reset it anyway?"
                : sticky == 1 ? "1 of these is sticky -- it is kept across restarts. Reset it too?"
                : sticky + " of these are sticky -- they are kept across restarts. Reset them too?";
        return prompter.askYesNo("", question, false);
    }

    /** #14: asked only with a vendor defaults file and a picked item that has a vendor baseline. */
    private static boolean askVendorOrNative(Mode mode, Prompter prompter, List<Item> picked) {
        if (picked.stream().noneMatch(Item::vendorBased)) {
            return false;
        }
        if (mode.isOneJvm()) { // a target's instances aren't asked once more: the picked item's baseline says enough
            EnvironmentReportData report = mode.agent().environmentReport();
            if (report == null || report.getVendorDefaultsPath() == null) {
                return false;
            }
        }
        while (true) {
            String answer = prompter.ask("", "Go back to the vendor defaults, or to the application's own "
                    + "configuration until restart? [vendor/native] (Enter: vendor)").toLowerCase(java.util.Locale.ROOT);
            switch (answer) {
                case "", "vendor", "v" -> {
                    return false;
                }
                case "native", "n" -> {
                    return true;
                }
                default -> prompter.out().println("Answer vendor or native.");
            }
        }
    }

    // --- what is changed (#11, #12, #15) --------------------------------------------------------

    /** What one instance has changed. */
    private record Changed(List<LoggerInfoData> loggers, List<HandlerInfoData> handlers, List<RuleData> rules) {
    }

    private Map<String, List<Item>> inventory(Mode mode) {
        boolean all = kind == null;
        boolean loggers = all || kind.equals(LOGGER);
        boolean handlers = all || kind.equals(HANDLER);
        boolean rules = all || kind.equals(RULE);
        List<String> lists = new ArrayList<>();
        if (loggers) {
            lists.add("loggers");
        }
        if (handlers) {
            lists.add("handlers");
        }
        if (rules) {
            lists.add("rules");
        }
        mode.readAhead(lists.toArray(String[]::new));
        Function<LevelControlMXBean, Changed> changed = mbean -> new Changed(
                loggers ? mbean.listLoggers(null) : List.of(),
                handlers ? handlerCatalog(mbean) : List.of(),
                rules ? mbean.listRules() : List.of());
        Map<String, Changed> byInstance = mode.changes(changed);

        Map<String, List<Item>> groups = new LinkedHashMap<>();
        if (loggers) {
            List<Item> items = combined(byInstance, row -> loggers(row.loggers()));
            items.sort(java.util.Comparator.comparing(Item::name));
            groups.put("Loggers", items);
        }
        if (handlers) {
            groups.put("Handlers", combined(byInstance, row -> handlers(row.handlers())));
        }
        if (rules) {
            Map<String, List<RuleData>> each = new LinkedHashMap<>();
            byInstance.forEach((instance, row) -> each.put(instance, row.rules()));
            groups.put("Rules", rules(mode, RuleChoice.merge(each)));
        }
        if (all) {
            groups.put("Default handlers", combined(byInstance, row -> defaultHandlers(row.handlers())));
        }
        return groups;
    }

    /**
     * Each instance's items, those with the same name as one. Where instances differ, a cell says how many have what;
     * one that only some have changed says so, and its command names them.
     */
    private static List<Item> combined(Map<String, Changed> byInstance, Function<Changed, List<Item>> items) {
        Map<String, Map<String, Item>> byName = new LinkedHashMap<>();
        byInstance.forEach((instance, changed) -> items.apply(changed).forEach(item ->
                byName.computeIfAbsent(item.name(), name -> new LinkedHashMap<>()).put(instance, item)));
        List<Item> combined = new ArrayList<>();
        byName.forEach((name, rows) -> {
            List<Item> each = List.copyOf(rows.values());
            Item first = each.get(0);
            boolean partly = rows.size() < byInstance.size();
            List<String> cells = new ArrayList<>();
            for (int c = 0; c < first.cells().size(); c++) {
                int column = c;
                cells.add(Instances.summary(each.stream().map(item -> item.cells().get(column)).toList(),
                        GuidedResetCommand::withoutTime));
            }
            if (partly) {
                cells.set(cells.size() - 1, cells.get(cells.size() - 1) + ", on " + rows.size() + " of "
                        + byInstance.size());
            }
            combined.add(new Item(first.kind(), name, cells, null, each.stream().anyMatch(Item::sticky),
                    each.stream().anyMatch(Item::vendorBased), false,
                    partly ? Map.of(name, List.copyOf(rows.keySet())) : null));
        });
        return combined;
    }

    /** {@code reverts in 12m} on one instance and {@code reverts in 11m} on another is no difference. */
    private static String withoutTime(String cell) {
        return cell.replaceAll("reverts (now|in( \\d+[dhms])+)", "reverts");
    }

    private static List<Item> loggers(List<LoggerInfoData> catalog) {
        Map<String, LoggerInfoData> byName = new java.util.TreeMap<>();
        for (LoggerInfoData row : catalog) {
            if (row.isOverrideActive() || row.isResetToNative()) {
                byName.putIfAbsent(row.getName(), row);
            }
        }
        List<Item> items = new ArrayList<>();
        for (LoggerInfoData row : byName.values()) {
            List<String> cells = row.isOverrideActive()
                    ? List.of(row.getName(), orDash(row.getEffectiveLevel()),
                            withRecipe(lifetime(row.getTier(), row.getExpiresAt()), row.getOverrideRecipe()))
                    : List.of(row.getName(), orDash(row.getEffectiveLevel()), "native default, until restart");
            items.add(new Item(LOGGER, row.getName(), cells, "STICKY".equals(row.getTier()),
                    row.getVendorDefaultLevel() != null));
        }
        return items;
    }

    private static List<HandlerInfoData> handlerCatalog(LevelControlMXBean mbean) {
        Map<String, HandlerInfoData> byRef = new LinkedHashMap<>();
        for (HandlerInfoData row : mbean.listHandlers()) {
            byRef.putIfAbsent(row.getRef(), row);
        }
        return new ArrayList<>(byRef.values());
    }

    private static List<Item> handlers(List<HandlerInfoData> catalog) {
        List<Item> items = new ArrayList<>();
        for (HandlerInfoData row : catalog) {
            if (!row.isOverrideActive() && !row.isResetToNative()) {
                continue;
            }
            String level = "AUTO".equals(row.getOverrideMode()) ? "AUTO" : orDash(row.getOverrideLevel());
            List<String> cells = row.isOverrideActive()
                    ? List.of(row.getRef(), level,
                            withRecipe(lifetime(row.getOverrideTier(), row.getOverrideExpiresAt()),
                                    row.getOverrideRecipe()))
                    : List.of(row.getRef(), orDash(row.getLevel()), "native level, until restart");
            items.add(new Item(HANDLER, row.getRef(), cells, "STICKY".equals(row.getOverrideTier()),
                    row.getVendorDefault() != null));
        }
        return items;
    }

    /** doc/specs/recipes.md #10: a change a recipe made names the recipe beside it. */
    private static String withRecipe(String lifetime, String recipe) {
        return recipe == null ? lifetime : lifetime + ", recipe " + recipe;
    }

    /** How long a rule lasts and where it is from: {@code sticky}, {@code vendor, altered, reverts in 2h}. */
    static String ruleLifetime(RuleData row) {
        String lifetime = row.getOrigin() == null ? lifetime(row.getTier(), row.getExpiresAt())
                : row.isToNative() ? "vendor, off until restart"
                : row.isAltered() ? "vendor, altered, " + lifetime(row.getTier(), row.getExpiresAt())
                : "vendor";
        return withRecipe(lifetime, row.getRecipe());
    }

    /**
     * #15: every rule, a vendor rule too even when unaltered -- resetting one to native switches it off. A target's
     * rows say what each rule matches: its instances number their own, so an id alone may not tell which it is.
     */
    private static List<Item> rules(Mode mode, List<RuleChoice> choices) {
        boolean target = !mode.isOneJvm() && !mode.isFleet();
        List<Item> items = new ArrayList<>();
        for (RuleChoice choice : choices) {
            RuleData row = choice.rule();
            boolean vendor = row.getOrigin() != null;
            String lifetime = ruleLifetime(row);
            if (choice.partly() != null) {
                lifetime += ", " + choice.partly();
            }
            String what = row.getAction() + " " + row.getLoggerName();
            if (target) {
                what = (what + " " + RuleExpression.of(row)).stripTrailing();
            }
            boolean sticky = "STICKY".equals(row.getTier()) && (!vendor || row.isAltered());
            Map<String, List<String>> on = new LinkedHashMap<>();
            choice.instancesById().forEach((id, instances) -> on.put(id, mode.exactly(instances)));
            items.add(new Item(RULE, choice.idText(), List.of(choice.idText(), what, lifetime), choice.whichIs(),
                    sticky, vendor, vendor && !row.isAltered() && !row.isToNative(), on));
        }
        return items;
    }

    /**
     * An explicitly assigned {@code DEFAULT_HANDLERS} membership: its summary is the plain names, where the
     * automatic pick and the vendor defaults' list read {@code (auto: …)} / {@code (vendor: …)}.
     */
    private static List<Item> defaultHandlers(List<HandlerInfoData> catalog) {
        for (HandlerInfoData row : catalog) {
            if (row.getRef().equals(HandlerRef.DEFAULT_HANDLERS.value()) && row.getMembersSummary() != null
                    && !row.getMembersSummary().startsWith("(")) {
                return List.of(new Item(DEFAULT_HANDLER, HandlerRef.DEFAULT_HANDLERS.value(),
                        List.of(row.getMembersSummary(), "kept across restarts"), false, false));
            }
        }
        return List.of();
    }

    private static String lifetime(String tier, String expiresAt) {
        if (tier == null) {
            return "";
        }
        return switch (tier) {
            case "SESSION" -> "session";
            case "STICKY" -> "sticky";
            case "FOR" -> expiresAt == null ? "for" : "reverts " + Format.relative(expiresAt);
            default -> tier.toLowerCase(java.util.Locale.ROOT);
        };
    }

    private static String orDash(String value) {
        return value == null ? Format.NONE : value;
    }

    private static List<String> alignedRows(List<Item> items) {
        int columns = items.get(0).cells().size();
        int[] widths = new int[columns];
        for (Item item : items) {
            for (int c = 0; c < columns; c++) {
                widths[c] = Math.max(widths[c], item.cells().get(c).length());
            }
        }
        List<String> rows = new ArrayList<>();
        for (Item item : items) {
            StringBuilder row = new StringBuilder();
            for (int c = 0; c < columns; c++) {
                String cell = item.cells().get(c);
                row.append(c == columns - 1 ? cell : String.format("%-" + widths[c] + "s  ", cell));
            }
            rows.add(row.toString().stripTrailing());
        }
        return rows;
    }

    // --- the commands (#1, #11) -----------------------------------------------------------------

    /** One command per item, never a bulk form: {@code reset loggers} would also reach whatever changes later. */
    private static List<String> args(String kind, String name, boolean includeSticky, boolean toNative) {
        List<String> args = new ArrayList<>(List.of("reset", kind));
        if (!kind.equals(DEFAULT_HANDLER)) {
            args.add(name);
        }
        if (includeSticky) {
            args.add("--include-sticky");
        }
        if (toNative) {
            args.add("--to-native");
        }
        return args;
    }

    private static Command command(Item item, boolean includeSticky, boolean toNative) {
        return switch (item.kind()) {
            case LOGGER -> Commands.resetLogger(item.name(), includeSticky, toNative, false);
            case HANDLER -> Commands.resetHandler(item.name(), includeSticky, toNative, false);
            case RULE -> Commands.resetRule(item.name(), includeSticky, toNative, false);
            default -> Commands.resetDefaultHandler(toNative, false);
        };
    }

}
