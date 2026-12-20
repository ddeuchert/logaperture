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
package org.logaperture.core.loader;

import org.logaperture.core.spi.ContextHandle;
import org.logaperture.core.spi.LoggingAdapter;

import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.List;

/**
 * Shared between a test and the fake entry class the bridge loader defines: the entry's own
 * statics would be a different copy, but this class is in {@code org.logaperture.core}, which the
 * bridge takes from the system loader.
 */
public final class FakeFrameworkState {
    public static final AtomicBoolean ready = new AtomicBoolean();
    public static final AtomicInteger opened = new AtomicInteger();
    public static final AtomicInteger closed = new AtomicInteger();
    public static final AtomicInteger readyCalls = new AtomicInteger();
    public static final AtomicReference<Runnable> shutdown = new AtomicReference<>();
    public static final AtomicReference<ClassLoader> pollerContextLoader = new AtomicReference<>();
    public static final AtomicBoolean shutdownDuringOpen = new AtomicBoolean();
    public static final AtomicBoolean readyThrows = new AtomicBoolean();
    public static final AtomicBoolean tooOld = new AtomicBoolean();
    /** When set, the entry's {@code close()} blocks on it (after {@link #closeStarted}), to hold a close open. */
    public static final AtomicReference<CountDownLatch> closeGate = new AtomicReference<>();
    public static final AtomicBoolean closeStarted = new AtomicBoolean();
    public static final List<String> keys = new CopyOnWriteArrayList<>(List.of("fake:one"));

    private FakeFrameworkState() {
    }

    /**
     * Stops what an earlier test left behind, then clears the state. An instance still waiting when its test ended
     * polls this shared state on its own thread: left running, it opens when the next test sets {@link #ready} and
     * takes {@link #shutdown} for itself, so the next test's shutdown closes the wrong instance (issue #325).
     */
    public static void reset() {
        stopBindThreads();
        ready.set(false);
        opened.set(0);
        closed.set(0);
        readyCalls.set(0);
        shutdown.set(null);
        pollerContextLoader.set(null);
        shutdownDuringOpen.set(false);
        readyThrows.set(false);
        tooOld.set(false);
        closeGate.set(null);
        closeStarted.set(false);
        keys.clear();
        keys.add("fake:one");
    }

    /** Interrupts each waiting fake instance (it lets go, as on a shutdown) and waits for its thread to end. */
    private static void stopBindThreads() {
        List<Thread> waiting = Thread.getAllStackTraces().keySet().stream()
                .filter(t -> t.getName().equals("logaperture-fake-bind")).toList();
        waiting.forEach(Thread::interrupt);
        for (Thread thread : waiting) {
            try {
                thread.join(5_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError("interrupted while stopping an earlier test's bind thread", e);
            }
            if (thread.isAlive()) {
                throw new AssertionError("an earlier test's bind thread did not stop within 5 s");
            }
        }
    }

    /** A context with no adapter behind it: the instance only passes handles on. */
    public static ContextHandle handle(String key) {
        return new ContextHandle() {
            @Override public String stableKey() { return key; }
            @Override public String displayName() { return key; }
            @Override public LoggingAdapter adapter() { return null; }
        };
    }
}
