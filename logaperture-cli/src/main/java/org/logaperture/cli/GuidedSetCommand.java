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
import org.logaperture.api.RuleExpression;
import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;

import java.io.InputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * {@code logctl set} with a part left out, on a terminal (doc/specs/guided-commands.md #6, #8, #9):
 * {@code set} alone asks which kind; {@code set handler [<name>]} picks handlers from the catalog and asks
 * the level, lifetime and reason; {@code set default-handler} picks the new membership. Each prints the
 * equivalent command and confirms (#1). Guided {@code set logger} is {@link SetLoggerCommand}'s.
 */
final class GuidedSetCommand implements EveryMode {

    static final String LOGGER = "logger";
    static final String HANDLER = "handler";
    static final String DEFAULT_HANDLER = "default-handler";

    private final String noun;
    private final String handlerRef;
    private final String reason;

    /**
     * @param noun       {@link #LOGGER}, {@link #HANDLER}, {@link #DEFAULT_HANDLER}, or {@code null} to ask
     * @param handlerRef the handler named on the command line, or {@code null} to pick
     */
    GuidedSetCommand(String noun, String handlerRef, String reason) {
        this.noun = noun;
        this.handlerRef = handlerRef;
        this.reason = reason;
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
    public boolean asks() {
        return true;
    }

    @Override
    public int run(Mode mode, PrintStream out, PrintStream err, InputStream in) {
        Prompter prompter = new Prompter(in, out);
        SetLoggerCommand setLogger = (SetLoggerCommand) Commands.setLoggerGuided(null, reason);
        try {
            if (mode.isFleet() && DEFAULT_HANDLER.equals(noun)) {
                out.println("The default handlers can't be set with --fleet yet.");
                return CliError.USAGE;
            }
            // doc/specs/hub-more-commands.md: a fleet has handlers; its default handlers come with M10
            String chosen = noun != null ? noun : mode.isFleet()
                    ? Questions.askChoice(prompter, "Set a logger or a handler?", List.of(LOGGER, HANDLER))
                    : Questions.askChoice(prompter, "Set a logger, a handler, or the default handlers?",
                            List.of(LOGGER, HANDLER, DEFAULT_HANDLER));
            return switch (chosen) {
                case LOGGER -> setLogger.run(mode, out, err, in);
                case HANDLER -> setHandler(mode, prompter, err, in);
                default -> setDefaultHandler(mode, prompter, err, in);
            };
        } catch (Prompter.Cancelled cancelled) {
            out.println("Not applied.");
            return CliError.OK;
        }
    }

    // --- set handler (#8) -----------------------------------------------------------------------

    private int setHandler(Mode mode, Prompter prompter, PrintStream err, InputStream in) {
        PrintStream out = prompter.out();
        List<String> refs;
        if (handlerRef != null) {
            refs = List.of(handlerRef);
        } else {
            List<HandlerInfoData> catalog = catalog(mode.agent());
            if (catalog.isEmpty()) {
                out.println("This framework's handlers have no level of their own; nothing to set.");
                return CliError.OK;
            }
            out.println("Handlers:");
            refs = pick(mode, prompter, catalog);
        }
        String level = Questions.askLevel(prompter, "Level? (i=INFO, d=DEBUG, t=TRACE, w=WARN, e=ERROR, o=OFF, or AUTO)", true);
        Parser.TierChoice tier = Questions.askTier(prompter, "How long?", !mode.isFleet());
        String chosenReason = reason != null ? reason : Questions.askOptional(prompter, "Reason (optional)");

        List<Mode.Line> lines = new ArrayList<>();
        for (String ref : refs) {
            List<String> args = new ArrayList<>(List.of("set", "handler", ref, level));
            Questions.addTier(args, tier);
            if (chosenReason != null) {
                args.add("--reason");
                args.add(chosenReason);
            }
            // named on the command line, it wasn't looked up: every instance is asked, as for the complete command
            lines.add(new Mode.Line(args, handlerRef != null ? null : mode.onlyWith(List.of(ref))));
        }
        mode.confirm(prompter, lines, () -> { });
        if (!mode.isOneJvm()) {
            return mode.run(lines, out, err);
        }
        List<Command> commands = new ArrayList<>();
        for (String ref : refs) {
            commands.add(level.equals("AUTO")
                    ? Commands.setHandlerAuto(ref, chosenReason, tier.tierName(), tier.forSeconds(), false)
                    : Commands.setHandlerLevel(ref, level, chosenReason, tier.tierName(), tier.forSeconds(), false));
        }
        return Commands.runEach(mode.agent(), out, err, in, true, refs, commands);
    }

    // --- set default-handler (#9) ---------------------------------------------------------------

    private int setDefaultHandler(Mode mode, Prompter prompter, PrintStream err, InputStream in) {
        PrintStream out = prompter.out();
        List<HandlerInfoData> catalog = catalog(mode.agent());
        String current = null;
        List<HandlerInfoData> members = new ArrayList<>();
        for (HandlerInfoData row : catalog) {
            if (row.getRef().equals(HandlerRef.DEFAULT_HANDLERS.value())) {
                current = row.getMembersSummary() == null ? null
                        : mode.describe(row, one -> String.valueOf(one.getMembersSummary()));
            } else if (!row.getRef().equals(HandlerRef.ALL_HANDLERS.value())) {
                members.add(row);
            }
        }
        if (members.isEmpty()) {
            out.println("There are no handlers to choose from.");
            return CliError.OK;
        }
        if (current != null) {
            out.println("DEFAULT_HANDLERS is now: " + current);
        }
        out.println("Choose its members:");
        List<String> names = pick(mode, prompter, members);

        List<String> args = new ArrayList<>(List.of("set", "default-handler"));
        args.addAll(names);
        List<String> only = mode.onlyWith(names);
        if (only != null && only.isEmpty()) {
            out.println("No instance has all of these handlers.");
            throw new Prompter.Cancelled();
        }
        List<Mode.Line> lines = List.of(new Mode.Line(args, only));
        mode.confirm(prompter, lines, () -> { });
        return mode.isOneJvm() ? Commands.setDefaultHandlerMembers(names, false).run(mode.agent(), out, in, true)
                : mode.run(lines, out, err);
    }

    // --- the handler list (#3) ------------------------------------------------------------------

    /** Every handler once, in the agent's order -- a handler in several logging contexts is listed once. */
    private static List<HandlerInfoData> catalog(LevelControlMXBean mbean) {
        Map<String, HandlerInfoData> byRef = new LinkedHashMap<>();
        for (HandlerInfoData row : mbean.listHandlers()) {
            byRef.putIfAbsent(row.getRef(), row);
        }
        return new ArrayList<>(byRef.values());
    }

    /** The chosen handler names; Enter cancels. */
    private static List<String> pick(Mode mode, Prompter prompter, List<HandlerInfoData> rows) {
        int width = rows.stream().mapToInt(row -> row.getRef().length()).max().orElse(0);
        List<String> labels = new ArrayList<>();
        for (HandlerInfoData row : rows) {
            labels.add(String.format("%-" + width + "s", row.getRef()) + "  "
                    + mode.describe(row, GuidedSetCommand::describe));
        }
        List<Integer> chosen = Picker.choose(prompter, labels);
        if (chosen == null) {
            throw new Prompter.Cancelled();
        }
        List<String> refs = new ArrayList<>();
        for (int index : chosen) {
            refs.add(rows.get(index - 1).getRef());
        }
        return refs;
    }

    /** What a handler row shows next to its name: its current level, and any override on it. */
    private static String describe(HandlerInfoData row) {
        if (row.getRef().equals(HandlerRef.ALL_HANDLERS.value())) {
            return "every handler";
        }
        if (row.getRef().equals(HandlerRef.DEFAULT_HANDLERS.value())) {
            return row.getMembersSummary() == null ? "" : "now " + row.getMembersSummary();
        }
        String level = row.getLevel() == null ? "no level" : row.getLevel();
        if (!row.isOverrideActive()) {
            return level;
        }
        return level + ("AUTO".equals(row.getOverrideMode()) ? ", AUTO" : ", override");
    }
}
