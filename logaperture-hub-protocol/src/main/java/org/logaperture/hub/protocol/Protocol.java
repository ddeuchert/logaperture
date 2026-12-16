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
package org.logaperture.hub.protocol;

/**
 * What the node and the hub agree on before any message: the protocol's major version, the paths, the headers and
 * the limits (doc/specs/hub.md "The connection", C3, C11, C16).
 *
 * <p>Every request is a {@code POST} of one JSON object to a path below, with the join token in {@code
 * Authorization: Bearer <token>}. After a join, requests also carry the session secret in {@link #SECRET_HEADER}.
 * Secrets travel only in headers, so a message body can be logged as it is.
 */
public final class Protocol {

    /**
     * The protocol's major version, in every message. Within a major, either side may add members and capabilities;
     * a reader ignores members it doesn't know, and uses only what both sides declared (C16).
     */
    public static final int VERSION = 1;

    public static final String JOIN_PATH = "/v1/join";
    public static final String POLL_PATH = "/v1/poll";
    public static final String LEAVE_PATH = "/v1/leave";
    /** Where a node sends what a read gave (slice 4). */
    public static final String ANSWER_PATH = "/v1/answer";

    /** The session secret the hub gives at join, needed on every later request of the session. */
    public static final String SECRET_HEADER = "LogAperture-Session-Secret";

    /** The largest message either side reads (C11). */
    public static final int MAX_MESSAGE_CHARS = 1 << 20;

    /** The JSON limits for a message: 1 MiB, as {@link Json.Limits#DEFAULT}. */
    public static final Json.Limits LIMITS = Json.Limits.DEFAULT;

    /** The longest logger name a setting may name. */
    public static final int MAX_LOGGER_CHARS = 1024;

    /** The longest reason or operator a setting carries. */
    public static final int MAX_TEXT_CHARS = 1024;

    /** The most settings a fleet holds (C11). */
    public static final int MAX_SETTINGS = 1000;

    /** Node capabilities (a join's {@code capabilities}). */
    public static final String CAPABILITY_LEVELS = "levels";
    public static final String CAPABILITY_RULES = "rules";
    /** The node answers reads ({@link Messages.Read}); a node without it is too old for them. */
    public static final String CAPABILITY_READS = "reads";

    /**
     * The agent operations a read may ask of a node (#10, C13): what {@code status}, {@code list loggers}, {@code list
     * handlers}, {@code list rules}, {@code doctor}, {@code top}, {@code env}, {@code storms} and {@code export
     * vendor-defaults} call. None changes anything, and none carries message text: a node leaves a storm's message
     * and sample out of {@code activeStorms} (doc/specs/hub-more-commands.md M11). A node refuses any other.
     */
    public static final java.util.Set<String> READ_OPERATIONS = java.util.Set.of("listLoggers", "listHandlers",
            "listHandlerOverrides", "listRules", "diagnose", "topLoggers", "environmentReport", "activeStorms",
            "stormDetection", "exportVendorDefaults");

    /** The longest a read may wait for its node. */
    public static final long MAX_READ_MILLIS = 60_000;

    private Protocol() {
    }

    /** {@code text}, or a {@link JsonException} naming {@code what} when it is missing, empty or too long. */
    static String text(String text, String what, int maxChars) {
        if (text == null || text.isEmpty()) {
            throw new JsonException(what + " is empty");
        }
        if (text.length() > maxChars) {
            throw new JsonException(what + " is longer than " + maxChars + " characters");
        }
        // Texts end up in log and audit lines on the hub and every node (C17): a line break or other control
        // character in one could make a line that looks like another record.
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isISOControl(c) || c == '\u2028' || c == '\u2029') {
                throw new JsonException(what + " holds a control character");
            }
        }
        return text;
    }

    /** As {@link #text}, but {@code null} is allowed. */
    /**
     * {@code text} in at most {@code maxChars}, ending with "…" when it was cut. A cut never splits a surrogate pair,
     * which the hub's reader would refuse. Control characters become spaces, as a text in a message may hold none, and
     * a lone surrogate becomes U+FFFD.
     */
    public static String cut(String text, int maxChars) {
        StringBuilder clean = new StringBuilder(Math.min(text.length(), maxChars));
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c) && i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1))) {
                clean.append(c).append(text.charAt(++i));
            } else if (Character.isSurrogate(c)) {
                clean.append('\uFFFD');
            } else {
                clean.append(Character.isISOControl(c) || c == '\u2028' || c == '\u2029' ? ' ' : c);
            }
        }
        if (clean.length() <= maxChars) {
            return clean.toString();
        }
        int end = maxChars - 1;
        if (Character.isHighSurrogate(clean.charAt(end - 1))) {
            end--;
        }
        return clean.substring(0, end) + "\u2026";
    }

    static String optionalText(String text, String what, int maxChars) {
        return text == null ? null : text(text, what, maxChars);
    }
}
