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

import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Function;

/**
 * Picking from a numbered list: loggers matching a pattern (doc/specs/guided-add-rule.md G4, G5),
 * and handlers (doc/specs/guided-commands.md #3). The answer is always the same shape: {@code 1,3-5},
 * {@code all}, or Enter to cancel.
 */
final class Picker {

    /** E4: matching loggers are listed this many to a page. */
    static final int MAX_LISTED = 50;

    private static final String INDENT = "  ";

    /** Typed at {@code Which logger?} to browse recent loggers; not a logger name or pattern. */
    private static final String RECENT_KEY = "?";

    private Picker() {
    }

    /**
     * The exact logger names chosen, or {@code null} if the operator cancelled. {@code target} is the
     * command line's (kept as given) or {@code null}, in which case it is asked for -- and an answer
     * typed here gets the {@code *.<answer>} shorthand (G4).
     *
     * @param absentQuestion asked, as {@code "No logger named X exists yet; <absentQuestion>"}, before an
     *                       exact name with no logger at or under it is accepted
     * @param detail         what to show after each matching name, e.g. its current level; {@code null}
     *                       for the name alone
     */
    static List<String> loggers(LevelControlMXBean mbean, Prompter prompter, String target, String absentQuestion,
            Function<LoggerInfoData, String> detail) {
        return loggers(Mode.oneJvm(mbean), prompter, target, target, absentQuestion, detail);
    }

    /**
     * As above, in any mode. With no instance to read from, a fleet takes an exact name: the hub keeps the change for
     * the nodes that connect later (guided-commands-every-mode.md P3).
     *
     * @param given the command line's name before any shorthand, or {@code null}
     */
    static List<String> loggers(Mode mode, Prompter prompter, String target, String given, String absentQuestion,
            Function<LoggerInfoData, String> detail) {
        Function<LoggerInfoData, String> described = detail == null ? null : row -> mode.describe(row, detail);
        try {
            return pickLoggers(mode.agent(), prompter, target, absentQuestion, described);
        } catch (Instances.NoneAnswered none) {
            if (!mode.isFleet()) {
                throw none;
            }
            prompter.out().println(none.getMessage());
            prompter.out().println("There are no loggers to choose from, but the hub keeps the change for the nodes "
                    + "that connect later.");
            return exactName(prompter, given);
        }
    }

    private static List<String> exactName(Prompter prompter, String given) {
        String name = given;
        while (name == null || Commands.isPattern(name) || name.equals(RECENT_KEY)) {
            if (name != null) {
                prompter.out().println("Type the logger's exact name.");
            }
            name = prompter.ask("", "Which logger? Its exact name (Enter to cancel)");
            if (name.isEmpty()) {
                return null;
            }
        }
        return List.of(name);
    }

    private static List<String> pickLoggers(LevelControlMXBean mbean, Prompter prompter, String target,
            String absentQuestion, Function<LoggerInfoData, String> detail) {
        PrintStream out = prompter.out();
        String current = target;
        // Whether current was typed at the prompt: an invalid one is explained and asked again, while
        // an invalid command-line target stays the usage error it is today.
        boolean typed = false;
        while (true) {
            if (current == null) {
                String answer = prompter.ask("", "Which logger? A name or pattern, e.g. Deployer or "
                        + "*.deployment.* (Enter to cancel, ? for recent)");
                if (answer.isEmpty()) {
                    return null;
                }
                if (answer.equals(RECENT_KEY)) {
                    // A browse aid, not an answer: show what to type, then ask again.
                    List<String> recent = RecentLoggers.read();
                    if (recent.isEmpty()) {
                        out.println("No history yet.");
                        showTopLevelPrefixes(mbean, out);
                    } else {
                        List<String> picked = pickRecent(mbean, prompter, recent, detail);
                        if (picked != null) {
                            return picked;
                        }
                    }
                    continue;
                }
                current = shortNameShorthand(answer);
                typed = true;
            }
            // A trailing '.*' only picks from a subtree here (issue #139): the picked exact names are what get
            // set or attached. A complete command's never reaches this -- the parser or the agent refuses it.
            List<String> known;
            TreeMap<String, LoggerInfoData> matches;
            try {
                known = Commands.isPattern(current) ? List.of() : atOrUnder(mbean, current);
                matches = Commands.isPattern(current) ? matching(mbean, current) : new TreeMap<>();
            } catch (Instances.TooMany tooMany) {
                if (!Commands.isPattern(current) && prompter.askYesNo("", "Too many loggers start with " + current
                        + " to list them; use that name as it is?", false)) {
                    return List.of(current);
                }
                if (Commands.isPattern(current)) {
                    out.println(tooMany.getMessage() + " Type a narrower name.");
                }
                current = null;
                continue;
            } catch (IllegalArgumentException invalid) {
                if (!typed) {
                    throw invalid;
                }
                out.println(Main.failureOf(invalid).message());
                current = null;
                continue;
            }
            if (!Commands.isPattern(current)) {
                if (known.contains(current)) {
                    return List.of(current);
                }
                if (!known.isEmpty()) {
                    // Issue #140: a package node is often not a logger itself (just after a restart, say)
                    // while the loggers under it are -- naming it is how to reach all of them.
                    out.println(current + " isn't a logger itself yet; " + known.size() + " logger"
                            + (known.size() == 1 ? "" : "s") + " under it inherit" + (known.size() == 1 ? "s" : "")
                            + " from it (e.g. " + known.get(0) + ").");
                    return List.of(current);
                }
                if (prompter.askYesNo("", "No logger named " + current + " exists yet; " + absentQuestion, false)) {
                    return List.of(current);
                }
                current = null;
                continue;
            }
            if (matches.isEmpty()) {
                out.println("No logger matches '" + current + "'.");
                current = null;
                continue;
            }
            List<String> names = new ArrayList<>(matches.keySet());
            if (names.size() == 1) {
                out.println("1 logger matches '" + current + "': " + names.get(0)
                        + describe(detail, matches.get(names.get(0))));
                return names;
            }
            Choice choice = pickOrNarrow(prompter, names, matches, current, detail);
            if (choice.narrowTo() != null) {
                current = narrowNameShorthand(choice.narrowTo());
                typed = true;
                continue;
            }
            return choice.picked(); // null if cancelled
        }
    }

    /** What the operator did at a pick list: chose names, typed a narrower name, or cancelled (both null). */
    private record Choice(List<String> picked, String narrowTo) {
    }

    /** Typed at a page of the pick list to see the next / previous page; not a logger name. */
    private static final String NEXT_PAGE = "n";
    private static final String PREVIOUS_PAGE = "p";

    /** Shows a numbered page of matching loggers and asks the operator to pick, page, narrow or cancel. */
    private static Choice pickOrNarrow(Prompter prompter, List<String> allNames,
            TreeMap<String, LoggerInfoData> matches, String currentPattern,
            Function<LoggerInfoData, String> detail) {
        PrintStream out = prompter.out();
        int total = allNames.size();
        int pages = (total + MAX_LISTED - 1) / MAX_LISTED;
        int offset = 0;
        while (true) {
            int pageEnd = Math.min(offset + MAX_LISTED, total);
            List<String> pageNames = allNames.subList(offset, pageEnd);
            int page = offset / MAX_LISTED + 1;
            if (offset == 0 && pages > 1) {
                out.println(total + " loggers match '" + currentPattern + "'. Page 1 of " + pages + ":");
            } else if (offset == 0) {
                out.println(total + " loggers match '" + currentPattern + "':");
            } else {
                out.println("Page " + page + " of " + pages + ":");
            }
            List<String> rows = new ArrayList<>();
            int width = pageNames.stream().mapToInt(String::length).max().orElse(0);
            for (String name : pageNames) {
                String described = describe(detail, matches.get(name));
                rows.add(described.isEmpty() ? name : String.format("%-" + width + "s", name) + described);
            }
            int baseWidth = Integer.toString(pageEnd).length();
            for (int i = 0; i < rows.size(); i++) {
                out.println(INDENT + String.format("%" + baseWidth + "d", offset + i + 1)
                        + "  " + rows.get(i));
            }
            String pageKeys = pages == 1 ? ""
                    : (page < pages ? NEXT_PAGE + " for next page, " : "") + (page > 1 ? PREVIOUS_PAGE + " for previous, " : "");
            while (true) {
                String answer = prompter.ask("", "Which? (e.g. 1,3 or 1-2 or all, " + pageKeys
                        + "Enter to cancel, or type to narrow)").strip();
                if (answer.isEmpty()) {
                    return new Choice(null, null);
                }
                if (pages > 1 && answer.equalsIgnoreCase(NEXT_PAGE) && page < pages) {
                    offset += MAX_LISTED;
                    break;
                }
                if (pages > 1 && answer.equalsIgnoreCase(PREVIOUS_PAGE) && page > 1) {
                    offset -= MAX_LISTED;
                    break;
                }
                if (!looksLikeSelection(answer)) {
                    // A name, not numbers: search again under it (drill-down).
                    return new Choice(null, answer);
                }
                try {
                    List<String> picked = new ArrayList<>();
                    for (int index : parseSelection(answer, total)) {
                        picked.add(allNames.get(index - 1));
                    }
                    return new Choice(picked, null);
                } catch (IllegalArgumentException invalid) {
                    // Numbers, but not valid ones: explained and asked again, like every other selection.
                    out.println(invalid.getMessage());
                }
            }
        }
    }

    /** Whether {@code answer} is meant as a selection ({@code 1,3-5}, {@code all}) rather than a name. */
    private static boolean looksLikeSelection(String answer) {
        return answer.equalsIgnoreCase("all") || answer.matches("[0-9,\\- ]+");
    }

    /** G4: a name with no {@code *} and no {@code .} is looked up as {@code *.<name>} -- what a log line shows. */
    static String shortNameShorthand(String name) {
        return name.indexOf('*') < 0 && name.indexOf('.') < 0 ? "*." + name : name;
    }

    /**
     * Drill-down at the pick list. A name with a {@code *} is used as typed; a dotted name is a prefix
     * ({@code org.hibernate} and {@code org.hibernate.} both become {@code org.hibernate.*}); a bare word
     * is the same {@code *.<word>} shorthand as at the first prompt (G4), so one word means one thing.
     */
    private static String narrowNameShorthand(String name) {
        if (name.indexOf('*') >= 0) {
            return name;
        }
        String trimmed = name;
        while (trimmed.endsWith(".")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        if (trimmed.isEmpty()) {
            return name;
        }
        return trimmed.indexOf('.') < 0 && trimmed.length() == name.length() ? shortNameShorthand(trimmed) : trimmed + ".*";
    }

    private static String describe(Function<LoggerInfoData, String> detail, LoggerInfoData row) {
        return detail == null ? "" : " (" + detail.apply(row) + ")";
    }

    /**
     * Prints {@code rows} numbered from 1 and asks which; the chosen 1-based positions, or {@code null}
     * if the operator cancelled. An invalid answer is explained and asked again.
     */
    static List<Integer> choose(Prompter prompter, List<String> rows) {
        PrintStream out = prompter.out();
        int width = Integer.toString(rows.size()).length();
        for (int i = 0; i < rows.size(); i++) {
            out.println(INDENT + String.format("%" + width + "d", i + 1) + "  " + rows.get(i));
        }
        return askSelection(prompter, rows.size());
    }

    /**
     * Asks which of {@code count} already-printed, numbered rows; the chosen 1-based positions, or
     * {@code null} if the operator cancelled. An invalid answer is explained and asked again.
     */
    static List<Integer> askSelection(Prompter prompter, int count) {
        PrintStream out = prompter.out();
        while (true) {
            String answer = prompter.ask("", "Which? (e.g. 1,3 or 1-2 or all; Enter to cancel)");
            if (answer.isEmpty()) {
                return null;
            }
            try {
                return parseSelection(answer, count);
            } catch (IllegalArgumentException invalid) {
                out.println(invalid.getMessage());
            }
        }
    }

    /** {@code 1,3-5}, or {@code all}: the chosen 1-based positions, ascending, each once. */
    static List<Integer> parseSelection(String answer, int count) {
        if (answer.equalsIgnoreCase("all")) {
            List<Integer> all = new ArrayList<>();
            for (int i = 1; i <= count; i++) {
                all.add(i);
            }
            return all;
        }
        TreeSet<Integer> chosen = new TreeSet<>();
        for (String part : answer.split(",")) {
            String token = part.trim();
            int dash = token.indexOf('-');
            int from = number(dash < 0 ? token : token.substring(0, dash), count, answer);
            int to = dash < 0 ? from : number(token.substring(dash + 1), count, answer);
            if (to < from) {
                throw new IllegalArgumentException("'" + token + "' is a backwards range -- write it low-high.");
            }
            for (int i = from; i <= to; i++) {
                chosen.add(i);
            }
        }
        return new ArrayList<>(chosen);
    }

    private static int number(String token, int count, String answer) {
        int n;
        try {
            n = Integer.parseInt(token.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("'" + answer + "' isn't a selection -- answer with numbers from the "
                    + "list, e.g. 1,3 or 1-2, or all.");
        }
        if (n < 1 || n > count) {
            throw new IllegalArgumentException(n + " isn't in the list -- choose from 1 to " + count + ".");
        }
        return n;
    }

    /** The loggers {@code pattern} currently matches, by name, in name order. */
    static List<String> matchingNames(LevelControlMXBean mbean, String pattern) {
        return new ArrayList<>(matching(mbean, pattern).keySet());
    }

    private static TreeMap<String, LoggerInfoData> matching(LevelControlMXBean mbean, String pattern) {
        TreeMap<String, LoggerInfoData> byName = new TreeMap<>();
        for (LoggerInfoData logger : mbean.listLoggers(pattern)) {
            byName.putIfAbsent(logger.getName(), logger);
        }
        return byName;
    }

    /**
     * When the operator asks for recent loggers and there are none, show the first two segments of every
     * known logger name as a quick browse aid. Two segments ({@code org.hibernate}, {@code
     * com.acme}) are more meaningful than one ({@code org}, {@code com}).
     */
    private static void showTopLevelPrefixes(LevelControlMXBean mbean, PrintStream out) {
        List<LoggerInfoData> all;
        try {
            all = mbean.listLoggers(null);
        } catch (Instances.NoneAnswered none) {
            throw none;
        } catch (Instances.TooMany tooMany) {
            out.println("There are too many loggers to list. Type a part of the name, e.g. the class.");
            return;
        } catch (RuntimeException e) {
            out.println("Could not list loggers: " + e);
            return;
        }
        showTopLevelPrefixes(all, out);
    }

    private static void showTopLevelPrefixes(List<LoggerInfoData> all, PrintStream out) {
        TreeSet<String> prefixes = new TreeSet<>();
        int seen = 0;
        for (LoggerInfoData logger : all) {
            String name = logger.getName();
            seen++;
            int firstDot = name.indexOf('.');
            if (firstDot < 0) {
                prefixes.add(name);
            } else {
                int secondDot = name.indexOf('.', firstDot + 1);
                prefixes.add(secondDot < 0 ? name : name.substring(0, secondDot));
            }
        }
        // A framework registers a logger for every level of a package (com, com.shop) and one for the root
        // (ROOT in Logback): neither says what to type, so keep only the deepest of each family. The set is
        // sorted, so the first name at or after "prefix." says whether anything lies under the prefix.
        TreeSet<String> shown = new TreeSet<>();
        for (String prefix : prefixes) {
            String deeper = prefixes.ceiling(prefix + ".");
            boolean hasDeeper = deeper != null && deeper.startsWith(prefix + ".");
            if (!hasDeeper && !prefix.isEmpty() && !prefix.equals("ROOT")) {
                shown.add(prefix);
            }
        }
        if (shown.isEmpty()) {
            out.println("No loggers are known yet on this JVM.");
        } else {
            out.println(shown.size() + " top-level package" + (shown.size() == 1 ? "" : "s")
                    + " (from " + seen + " logger" + (seen == 1 ? "" : "s") + "): " + String.join(", ", shown) + ".");
        }
    }

    /** A recent logger as the list shows it: its name, and what follows it ({@code ""} for nothing). */
    private record RecentRow(String name, String described, int under) {
    }

    /**
     * Shows the recent-loggers history as a numbered pick list, each with its current level where the command's
     * match list shows one, and without the loggers this JVM (or no instance) has now -- doc/specs/recent-list-levels.md
     * L1-L6, issue #406. Returns chosen names, or null if cancelled or there was nothing to pick.
     */
    private static List<String> pickRecent(LevelControlMXBean mbean, Prompter prompter, List<String> recent,
            Function<LoggerInfoData, String> detail) {
        PrintStream out = prompter.out();
        List<LoggerInfoData> all = null;
        try {
            all = mbean.listLoggers(null); // L4: one read, looked up locally
        } catch (Instances.NoneAnswered none) {
            // Nothing to look the names up in, but a fleet still takes one for the nodes that connect later:
            // the names as they are, as before levels were shown.
            out.println(none.getMessage());
        } catch (Instances.TooMany tooMany) {
            out.println("Too many loggers to show their levels.");
        } catch (RuntimeException e) {
            out.println("Could not read the loggers' levels: " + e);
        }
        List<RecentRow> rows = all == null ? recent.stream().map(name -> new RecentRow(name, "", 0)).toList()
                : recentRows(recent, all, detail);
        if (rows.isEmpty()) {
            out.println("None of your recent loggers is here now.");
            showTopLevelPrefixes(all, out);
            return null;
        }
        out.println("Recent:");
        int width = rows.stream().mapToInt(row -> row.name().length()).max().orElse(0);
        List<String> lines = new ArrayList<>();
        for (RecentRow row : rows) {
            lines.add(row.described().isEmpty() ? row.name() : String.format("%-" + width + "s", row.name())
                    + row.described());
        }
        List<Integer> chosen = choose(prompter, lines);
        if (chosen == null) {
            return null;
        }
        List<String> picked = new ArrayList<>();
        for (int index : chosen) {
            RecentRow row = rows.get(index - 1);
            if (row.under() > 0) { // L5: what a typed package name is told (#140)
                out.println(row.name() + " isn't a logger itself yet; " + row.under() + " logger"
                        + (row.under() == 1 ? "" : "s") + " under it inherit" + (row.under() == 1 ? "s" : "")
                        + " from it.");
            }
            picked.add(row.name());
        }
        return picked;
    }

    /** L1-L3: each recent name the loggers in {@code all} have, at or under it, in the history's order. */
    static List<RecentRow> recentRows(List<String> recent, List<LoggerInfoData> all,
            Function<LoggerInfoData, String> detail) {
        TreeMap<String, LoggerInfoData> byName = new TreeMap<>();
        for (LoggerInfoData logger : all) {
            byName.putIfAbsent(logger.getName(), logger);
        }
        List<RecentRow> rows = new ArrayList<>();
        for (String name : recent) {
            LoggerInfoData row = byName.get(name);
            if (row != null) {
                rows.add(new RecentRow(name, describe(detail, row), 0));
                continue;
            }
            int under = byName.subMap(name + ".", name + "/").size(); // '/' sorts just after '.'
            if (under > 0) {
                rows.add(new RecentRow(name, " (not a logger itself; " + under + " under it)", under));
            } // L2: not here now, so not offered; it stays in the history
        }
        return rows;
    }

    /** The known loggers named {@code name} or under it, in name order ({@code name} itself first if known). */
    private static List<String> atOrUnder(LevelControlMXBean mbean, String name) {
        TreeSet<String> names = new TreeSet<>();
        for (LoggerInfoData logger : mbean.listLoggers(name)) { // a prefix filter: also org.wildflyx
            if (logger.getName().equals(name) || logger.getName().startsWith(name + ".")) {
                names.add(logger.getName());
            }
        }
        return new ArrayList<>(names);
    }
}
