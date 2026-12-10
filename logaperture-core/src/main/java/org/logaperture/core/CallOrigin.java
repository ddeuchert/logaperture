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
import java.util.function.Supplier;

/**
 * Where a change comes from, for the calls made inside {@link #as} on this thread (doc/specs/hub.md C17, Q9): its audit
 * source, and what made it beyond that source. The engine's services are built with a fixed source ({@code jmx}); a
 * managed node's hub client wraps each fleet change in {@code as("hub", "fleet=… revision=… operator=…", …)}, so the
 * change is held and audited as the hub's, and its audit record carries the details as its {@link AuditRecord#origin()
 * origin}. The principal stays the JVM's account.
 *
 * <p>Calls outside {@link #as}, such as the expiry sweep, keep the fixed source and no origin.
 */
public final class CallOrigin {

    /** The audit source of a fleet change on a managed node. */
    public static final String HUB_SOURCE = "hub";

    private record Origin(String source, String detail) {
    }

    private static final ThreadLocal<Origin> CURRENT = new ThreadLocal<>();

    private CallOrigin() {
    }

    /**
     * Runs {@code call} with {@code source} as the source of every change it makes, and {@code detail} as the origin
     * of every audit record written meanwhile on this thread.
     */
    public static <T> T as(String source, String detail, Supplier<T> call) {
        Origin previous = CURRENT.get();
        CURRENT.set(new Origin(Objects.requireNonNull(source, "source"), Objects.requireNonNull(detail, "detail")));
        try {
            return call.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    /** The source of a change made now: the caller's, else {@code fixed}. */
    static String source(String fixed) {
        Origin origin = CURRENT.get();
        return origin == null ? fixed : origin.source();
    }

    /**
     * The details of the fleet setting a re-applied override or rule belongs to (doc/specs/hub-wildfly.md W4). The
     * verification sweep and a logging context that registers late re-apply settings outside {@link #as}; their audit
     * records ask this, so they still name the fleet, revision, request and operator.
     */
    @FunctionalInterface
    public interface Standing {

        /**
         * @param loggerName the logger the record is about
         * @param newValue   what the record says was set: a level, or a rule's {@code "<id> (<action>)"}
         * @return the setting's details, or {@code null} when no fleet setting matches
         */
        String detail(String loggerName, String newValue);
    }

    private static volatile Standing standing;

    /** Set by a managed node's hub client while it runs; {@code null} to clear. */
    public static void standing(Standing lookup) {
        standing = lookup;
    }

    /** The details of the fleet setting behind a re-applied change, or {@code null}. Never throws. */
    static String standingDetail(String loggerName, String newValue) {
        Standing lookup = standing;
        if (lookup == null || loggerName == null) {
            return null;
        }
        try {
            return lookup.detail(loggerName, newValue);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Whether {@code origin} is a fleet setting's details, printed as its own fields (C17). */
    static boolean isFleetDetail(String origin) {
        return origin != null && origin.startsWith(FLEET_DETAIL_PREFIX);
    }

    /** How a fleet setting's details start: {@code fleet=… revision=… request=… operator=…}. */
    public static final String FLEET_DETAIL_PREFIX = "fleet=";

    /** What made a change now beyond its source, or {@code null} outside {@link #as}. */
    static String detail() {
        Origin origin = CURRENT.get();
        return origin == null ? null : origin.detail();
    }
}
