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
package org.logaperture.adapter.jul;

import org.logaperture.bridge.Diagnostics;
import org.logaperture.core.StormObserver;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Filter;
import java.util.logging.LogRecord;

/**
 * The gate-stage observer wearing a {@link Filter}'s clothes — doc/specs/
 * storm-detection.md "Adapter SPI". Installed on a real {@link
 * java.util.logging.Handler} (the one-Filter-per-Handler attach point every
 * enabled record reaches, regardless of which logger it originated on),
 * capturing whatever {@link Filter} was already there and delegating to it
 * for the actual allow/deny verdict — this filter <b>never denies an
 * event</b>, so the observer is verdict-transparent. While storm detection
 * is disabled it stays installed and only passes the verdict through
 * (doc/specs/storm-detection-toggle.md T5).
 *
 * <p>All fingerprinting, normalization, the tally counter, and the state
 * machine live in {@code core}'s {@link org.logaperture.core.StormDetector};
 * this class does the framework-specific extraction only, and nothing else.
 * A failure feeding the observer is swallowed here too, defense in depth on
 * top of {@code StormDetector}'s own try/catch (doc/specs/storm-detection.md
 * "Failure handling").
 */
final class JulStormFilter implements Filter {

    /** Sampled once per storm engagement, never per event -- doc/specs/storm-detection.md "Detection algorithm". */
    private static final int MAX_TOP_FRAMES = 5;

    /**
     * Issue #500: the record this thread last observed, as its sequence number and identity hash, so a record is
     * counted once. A record reaches every handler of its logger and of the loggers above it, one after the other on
     * the logging thread, and a handler may ask its filter more than once: the JDK's {@code FileHandler} asks, then
     * its {@code StreamHandler.publish} asks again. Filters are only on handlers attached to loggers (never inside
     * another handler), so every ask for one record comes in a row on its thread.
     *
     * <p>Both numbers, because a bridge may give every record the same sequence number: a new record is then still
     * told apart by its identity. Numbers, not the record: holding the record would keep it, and what it references,
     * alive until the thread logs again. One case this can't tell apart is the same {@code LogRecord} object logged
     * again and again in a row: it is counted once (doc/specs/storm-detection.md, "One record, one event").
     */
    private static final ThreadLocal<long[]> LAST_OBSERVED = ThreadLocal.withInitial(() -> new long[] {-1, 0});

    private final Filter delegate;
    private final StormObserver observer;

    JulStormFilter(Filter delegate, StormObserver observer) {
        this.delegate = delegate;
        this.observer = observer;
    }

    /** The filter this instance captured -- restored by {@link JulLoggingAdapter} on teardown. */
    Filter delegate() {
        return delegate;
    }

    /** Kept across a {@link FilterLayering} rebuild triggered by the rule filter's install. */
    StormObserver observer() {
        return observer;
    }

    @Override
    public boolean isLoggable(LogRecord record) {
        // doc/specs/storm-detection-toggle.md T5: installed in both positions, inert when disabled --
        // one volatile read, then straight to the verdict.
        if (!observer.isActive()) {
            return delegate == null || delegate.isLoggable(record);
        }
        long[] last = LAST_OBSERVED.get();
        long sequence = record.getSequenceNumber();
        int identity = System.identityHashCode(record);
        if (last[0] == sequence && last[1] == identity) {
            return delegate == null || delegate.isLoggable(record); // seen by an earlier handler, or ask (#500)
        }
        last[0] = sequence;
        last[1] = identity;
        try {
            // Issue #147: the event's fields go to the detector directly; the record itself is the
            // source RECORD_DETAILS renders from if this event engages a storm. Nothing per event.
            Throwable thrown = record.getThrown();
            observer.observe(
                    record.getLoggerName() != null ? record.getLoggerName() : "",
                    LevelMapper.toApi(record.getLevel()),
                    thrown == null ? null : thrown.getClass().getName(),
                    record.getMessage() != null ? record.getMessage() : "",
                    record.getInstant(),
                    record,
                    RECORD_DETAILS);
        } catch (RuntimeException e) {
            Diagnostics.warnThrottled("storm-observation", "storm observation failed, record unaffected: " + e, null);
        }
        return delegate == null || delegate.isLoggable(record);
    }

    /** Renders a storm's sampled details from the record that engaged it, during that same observe call. */
    private static final StormObserver.Details<LogRecord> RECORD_DETAILS = new StormObserver.Details<>() {
        @Override
        public List<String> topFrames(LogRecord record) {
            return record.getThrown() == null ? null : sampleTopFrames(record.getThrown());
        }

        @Override
        public String firstOccurrence(LogRecord record) {
            return renderFirstOccurrence(record, record.getThrown());
        }
    };

    private static List<String> sampleTopFrames(Throwable thrown) {
        StackTraceElement[] trace = thrown.getStackTrace();
        List<String> frames = new ArrayList<>(Math.min(MAX_TOP_FRAMES, trace.length));
        for (int i = 0; i < trace.length && i < MAX_TOP_FRAMES; i++) {
            frames.add(trace[i].toString());
        }
        return frames;
    }

    /**
     * doc/specs/storm-detection.md Decision #6: the storm's sample, message as logged + trace,
     * uncapped here -- {@code StormDetector} applies the 8KB cap.
     */
    private static String renderFirstOccurrence(LogRecord record, Throwable thrown) {
        StringBuilder sb = new StringBuilder();
        sb.append(record.getInstant()).append(' ').append(record.getLevel()).append(" [")
                .append(record.getLoggerName()).append("] ")
                .append(FormattedMessages.of(record));
        if (thrown != null) {
            StringWriter sink = new StringWriter();
            try (PrintWriter writer = new PrintWriter(sink)) {
                thrown.printStackTrace(writer);
            }
            sb.append('\n').append(sink);
        }
        return sb.toString();
    }
}
