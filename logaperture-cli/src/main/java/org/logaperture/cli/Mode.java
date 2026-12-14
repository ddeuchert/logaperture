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

import org.logaperture.control.jmx.HandlerInfoData;
import org.logaperture.control.jmx.LevelControlMXBean;
import org.logaperture.control.jmx.LoggerInfoData;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * How {@code logctl} reaches what it changes: one JVM, a fleet through its hub, or a target's instances
 * (doc/specs/guided-commands-every-mode.md). A guided command asks the same questions in each; what differs between
 * them is here.
 */
abstract class Mode {

    /**
     * One complete command, without {@code logctl} and the mode's own options.
     *
     * @param instances the only instances it is for (P5), or {@code null} for all of them
     */
    record Line(List<String> args, List<String> instances) {

        static Line of(List<String> args) {
            return new Line(List.copyOf(args), null);
        }
    }

    /** The JVM {@code mbean} controls. The guided commands apply their own changes there. */
    static Mode oneJvm(LevelControlMXBean mbean) {
        return new OneJvm(mbean);
    }

    /** What the choices are read from: the JVM's agent, or every instance's, combined. */
    abstract LevelControlMXBean agent();

    /** {@code read} on each instance that answers; just the one JVM's result there. */
    abstract <T> List<T> each(Function<LevelControlMXBean, T> read);

    /** {@code detail} of a logger {@link #agent} listed, saying where the instances differ (P2). */
    abstract String describe(LoggerInfoData row, Function<LoggerInfoData, String> detail);

    /** As above, for a handler, also saying so when only some instances have it. */
    abstract String describe(HandlerInfoData row, Function<HandlerInfoData, String> detail);

    /** The instances that have every one of {@code handlers}, or {@code null} when all that answered do. */
    List<String> onlyWith(List<String> handlers) {
        return null;
    }

    /**
     * {@code read} of what is changed, to reset or alter it: the one JVM's, the fleet's own settings (P4), or each
     * instance of a target by name, without those that don't answer.
     */
    abstract <T> Map<String, T> changes(Function<LevelControlMXBean, T> read);

    /**
     * The instances a command must name to reach exactly {@code instances}, or {@code null} when it needn't name any.
     * One that didn't answer may know another rule by the same id, so it counts as one the command mustn't reach.
     */
    List<String> exactly(List<String> instances) {
        return null;
    }

    /** Starts reading these lists at once, where reading them one after the other is slow (P10). */
    void readAhead(String... nouns) {
    }

    /** The mode's options, as the printed command repeats them after {@code logctl}. */
    List<String> options(Line line) {
        return List.of();
    }

    /** The whole command as it would be typed. */
    final String text(Line line) {
        List<String> words = new ArrayList<>(options(line));
        words.addAll(line.args());
        return text(words);
    }

    /** {@code words} as they are typed after {@code logctl}, quoted where a shell needs it. */
    static String text(List<String> words) {
        StringBuilder text = new StringBuilder("logctl");
        for (String word : words) {
            text.append(' ').append(RuleExpression.quote(word));
        }
        return text.toString();
    }

    /** The one confirmation (P6); Enter applies. */
    String applyQuestion(List<Line> lines) {
        return "Apply?";
    }

    /** Whether this is the one JVM, where a guided command applies its own changes. */
    boolean isOneJvm() {
        return false;
    }

    /** Whether the mode is a fleet, which has fewer commands and no {@code session} (P8). */
    boolean isFleet() {
        return false;
    }

    /**
     * Runs the printed commands one after another, as if typed and confirmed. A failed one doesn't stop the others.
     *
     * @return the first failure's exit code, else {@link CliError#OK}
     */
    abstract int run(List<Line> lines, PrintStream out, PrintStream err);

    /** Shows {@code lines} and asks once; {@link Prompter.Cancelled} unless the answer is yes. */
    final void confirm(Prompter prompter, List<Line> lines, Runnable note) {
        PrintStream out = prompter.out();
        out.println();
        out.println(lines.size() == 1 ? "This is the command:" : "These are the commands:");
        for (Line line : lines) {
            out.println("  " + text(line));
        }
        note.run();
        if (!prompter.askYesNo("", applyQuestion(lines), true)) {
            throw new Prompter.Cancelled();
        }
    }

    private static final class OneJvm extends Mode {
        private final LevelControlMXBean mbean;

        OneJvm(LevelControlMXBean mbean) {
            this.mbean = mbean;
        }

        @Override
        LevelControlMXBean agent() {
            return mbean;
        }

        @Override
        <T> List<T> each(Function<LevelControlMXBean, T> read) {
            List<T> one = new ArrayList<>(); // read may give null
            one.add(read.apply(mbean));
            return one;
        }

        @Override
        <T> Map<String, T> changes(Function<LevelControlMXBean, T> read) {
            return Map.of("", read.apply(mbean));
        }

        @Override
        String describe(LoggerInfoData row, Function<LoggerInfoData, String> detail) {
            return detail.apply(row);
        }

        @Override
        String describe(HandlerInfoData row, Function<HandlerInfoData, String> detail) {
            return detail.apply(row);
        }

        @Override
        boolean isOneJvm() {
            return true;
        }

        @Override
        int run(List<Line> lines, PrintStream out, PrintStream err) {
            throw new IllegalStateException("a command applies its own changes on one JVM");
        }
    }
}
