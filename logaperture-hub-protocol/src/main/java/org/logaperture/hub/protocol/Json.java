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

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The hub's JSON (doc/specs/hub.md C3): a strict reader and a deterministic writer, with no reflection and no
 * dependency. Values are {@code Map<String, Object>} (in document order), {@code List<Object>}, {@link String},
 * {@link Long}, {@link Boolean} and {@code null}. Only whole numbers that fit a {@code long} are accepted: nothing in
 * the protocol or the hub's files is fractional, and refusing the rest keeps a value's meaning unambiguous.
 *
 * <p>The reader enforces {@link Limits} as it goes, so a large or deep document is refused before it costs memory,
 * and refuses duplicate keys, unpaired surrogates and anything after the one value. The writer writes keys in the
 * map's order with no whitespace, so the same value always gives the same text (the hub's checksums rely on that).
 */
public final class Json {

    /**
     * What the reader accepts.
     *
     * @param maxChars       the document's length
     * @param maxDepth       how deeply objects and arrays may nest
     * @param maxStringChars one string's length, keys included
     * @param maxValues      how many values the whole document may hold
     */
    public record Limits(int maxChars, int maxDepth, int maxStringChars, int maxValues) {

        /** 1 MiB of text, the hub's message limit (C11), and room for 1,000 settings. */
        public static final Limits DEFAULT = new Limits(1 << 20, 32, 64 * 1024, 100_000);
    }

    private final String text;
    private final Limits limits;
    private int pos;
    private int values;

    private Json(String text, Limits limits) {
        this.text = text;
        this.limits = limits;
    }

    /** Reads one JSON value with {@link Limits#DEFAULT}. */
    public static Object parse(String text) {
        return parse(text, Limits.DEFAULT);
    }

    /**
     * Reads one JSON value.
     *
     * @throws JsonException naming the first problem and its offset
     */
    public static Object parse(String text, Limits limits) {
        if (text.length() > limits.maxChars()) {
            throw new JsonException("longer than " + limits.maxChars() + " characters");
        }
        Json reader = new Json(text, limits);
        reader.whitespace();
        Object value = reader.value(0);
        reader.whitespace();
        if (reader.pos != text.length()) {
            throw reader.error("text after the value");
        }
        return value;
    }

    /** Reads a document that must be an object. */
    public static Map<String, Object> parseObject(String text) {
        Object value = parse(text);
        if (!(value instanceof Map)) {
            throw new JsonException("not a JSON object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> object = (Map<String, Object>) value;
        return object;
    }

    private Object value(int depth) {
        if (++values > limits.maxValues()) {
            throw error("more than " + limits.maxValues() + " values");
        }
        char c = peek();
        switch (c) {
            case '{':
                return object(depth + 1);
            case '[':
                return array(depth + 1);
            case '"':
                return string();
            case 't':
                literal("true");
                return Boolean.TRUE;
            case 'f':
                literal("false");
                return Boolean.FALSE;
            case 'n':
                literal("null");
                return null;
            default:
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return number();
                }
                throw error("unexpected '" + c + "'");
        }
    }

    private Map<String, Object> object(int depth) {
        checkDepth(depth);
        pos++;
        Map<String, Object> object = new LinkedHashMap<>();
        whitespace();
        if (peek() == '}') {
            pos++;
            return Collections.unmodifiableMap(object);
        }
        while (true) {
            whitespace();
            if (peek() != '"') {
                throw error("expected a key");
            }
            int keyAt = pos;
            String key = string();
            if (object.containsKey(key)) {
                pos = keyAt;
                throw error("duplicate key \"" + key + "\"");
            }
            whitespace();
            expect(':');
            whitespace();
            object.put(key, value(depth));
            whitespace();
            char c = next();
            if (c == '}') {
                return Collections.unmodifiableMap(object);
            }
            if (c != ',') {
                pos--;
                throw error("expected ',' or '}'");
            }
        }
    }

    private List<Object> array(int depth) {
        checkDepth(depth);
        pos++;
        List<Object> array = new ArrayList<>();
        whitespace();
        if (peek() == ']') {
            pos++;
            return Collections.unmodifiableList(array);
        }
        while (true) {
            whitespace();
            array.add(value(depth));
            whitespace();
            char c = next();
            if (c == ']') {
                return Collections.unmodifiableList(array);
            }
            if (c != ',') {
                pos--;
                throw error("expected ',' or ']'");
            }
        }
    }

    private void checkDepth(int depth) {
        if (depth > limits.maxDepth()) {
            throw error("nested more than " + limits.maxDepth() + " deep");
        }
    }

    private String string() {
        expect('"');
        StringBuilder out = new StringBuilder();
        while (true) {
            char c = next();
            if (c == '"') {
                break;
            }
            if (c < 0x20) {
                pos--;
                throw error("control character in a string");
            }
            if (c == '\\') {
                char escape = next();
                switch (escape) {
                    case '"', '\\', '/' -> out.append(escape);
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> out.append(hex4());
                    default -> {
                        pos--;
                        throw error("unknown escape \\" + escape);
                    }
                }
            } else {
                out.append(c);
            }
            if (out.length() > limits.maxStringChars()) {
                throw error("a string longer than " + limits.maxStringChars() + " characters");
            }
        }
        checkSurrogates(out);
        return out.toString();
    }

    private char hex4() {
        int value = 0;
        for (int i = 0; i < 4; i++) {
            int digit = Character.digit(next(), 16);
            if (digit < 0) {
                pos--;
                throw error("bad \\u escape");
            }
            value = value * 16 + digit;
        }
        return (char) value;
    }

    private void checkSurrogates(CharSequence s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= s.length() || !Character.isLowSurrogate(s.charAt(i + 1))) {
                    throw error("unpaired surrogate in a string");
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                throw error("unpaired surrogate in a string");
            }
        }
    }

    private Long number() {
        int start = pos;
        if (peek() == '-') {
            pos++;
        }
        if (pos >= text.length() || text.charAt(pos) < '0' || text.charAt(pos) > '9') {
            throw error("bad number");
        }
        if (text.charAt(pos) == '0') {
            pos++;
        } else {
            while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
                pos++;
            }
        }
        if (pos < text.length() && (text.charAt(pos) == '.' || text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
            throw error("only whole numbers are allowed");
        }
        try {
            return Long.parseLong(text.substring(start, pos));
        } catch (NumberFormatException tooBig) {
            pos = start;
            throw error("number out of range");
        }
    }

    private void literal(String word) {
        if (!text.startsWith(word, pos)) {
            throw error("unexpected '" + text.charAt(pos) + "'");
        }
        pos += word.length();
    }

    private void expect(char c) {
        if (next() != c) {
            pos--;
            throw error("expected '" + c + "'");
        }
    }

    private char peek() {
        if (pos >= text.length()) {
            throw error("unexpected end");
        }
        return text.charAt(pos);
    }

    private char next() {
        char c = peek();
        pos++;
        return c;
    }

    private void whitespace() {
        while (pos < text.length()) {
            char c = text.charAt(pos);
            if (c != ' ' && c != '\t' && c != '\n' && c != '\r') {
                return;
            }
            pos++;
        }
    }

    private JsonException error(String problem) {
        return new JsonException(problem + " at offset " + pos);
    }

    /**
     * Writes a value as compact JSON: maps in their own order, no whitespace. Accepts what {@link #parse} returns,
     * plus {@link Integer}.
     *
     * @throws IllegalArgumentException for any other type, or a map key that isn't a string
     */
    public static String write(Object value) {
        StringBuilder out = new StringBuilder();
        write(value, out);
        return out.toString();
    }

    private static void write(Object value, StringBuilder out) {
        if (value == null) {
            out.append("null");
        } else if (value instanceof String s) {
            writeString(s, out);
        } else if (value instanceof Long || value instanceof Integer) {
            out.append(value);
        } else if (value instanceof Boolean b) {
            out.append(b.booleanValue());
        } else if (value instanceof Map<?, ?> map) {
            out.append('{');
            boolean first = true;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (!(entry.getKey() instanceof String key)) {
                    throw new IllegalArgumentException("JSON keys are strings, not " + entry.getKey());
                }
                if (!first) {
                    out.append(',');
                }
                first = false;
                writeString(key, out);
                out.append(':');
                write(entry.getValue(), out);
            }
            out.append('}');
        } else if (value instanceof List<?> list) {
            out.append('[');
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) {
                    out.append(',');
                }
                write(list.get(i), out);
            }
            out.append(']');
        } else {
            throw new IllegalArgumentException("can't write a " + value.getClass().getName() + " as JSON");
        }
    }

    private static void writeString(String s, StringBuilder out) {
        out.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        out.append('"');
    }

    /** The string member {@code key} of {@code object}; a missing or other-typed member is a {@link JsonException}. */
    public static String string(Map<String, Object> object, String key) {
        return typed(object, key, String.class);
    }

    /** The whole-number member {@code key}. */
    public static long number(Map<String, Object> object, String key) {
        return typed(object, key, Long.class);
    }

    /** The boolean member {@code key}. */
    public static boolean bool(Map<String, Object> object, String key) {
        return typed(object, key, Boolean.class);
    }

    /** The array member {@code key}. */
    public static List<Object> list(Map<String, Object> object, String key) {
        @SuppressWarnings("unchecked")
        List<Object> list = typed(object, key, List.class);
        return list;
    }

    /** The object member {@code key}. */
    public static Map<String, Object> object(Map<String, Object> object, String key) {
        @SuppressWarnings("unchecked")
        Map<String, Object> member = typed(object, key, Map.class);
        return member;
    }

    /** The string member {@code key}, or {@code fallback} when it is missing or {@code null}. */
    public static String stringOr(Map<String, Object> object, String key, String fallback) {
        return object.get(key) == null ? fallback : string(object, key);
    }

    /** The whole-number member {@code key}, or {@code null} when it is missing or {@code null}. */
    public static Long numberOrNull(Map<String, Object> object, String key) {
        return object.get(key) == null ? null : number(object, key);
    }

    /** The boolean member {@code key}, or {@code fallback} when it is missing or {@code null}. */
    public static boolean boolOr(Map<String, Object> object, String key, boolean fallback) {
        return object.get(key) == null ? fallback : bool(object, key);
    }

    /** The array member {@code key}, or an empty list when it is missing or {@code null}. */
    public static List<Object> listOrEmpty(Map<String, Object> object, String key) {
        return object.get(key) == null ? List.of() : list(object, key);
    }

    /** The object member {@code key}, or {@code null} when it is missing or {@code null}. */
    public static Map<String, Object> objectOrNull(Map<String, Object> object, String key) {
        return object.get(key) == null ? null : object(object, key);
    }

    /** {@code value} as an object, for the items of an array. */
    public static Map<String, Object> asObject(Object value, String what) {
        if (!(value instanceof Map)) {
            throw new JsonException(what + " is not an object");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> object = (Map<String, Object>) value;
        return object;
    }

    private static <T> T typed(Map<String, Object> object, String key, Class<T> type) {
        Object value = object.get(key);
        if (value == null) {
            throw new JsonException("\"" + key + "\" is missing");
        }
        if (!type.isInstance(value)) {
            throw new JsonException("\"" + key + "\" is not " + describe(type));
        }
        return type.cast(value);
    }

    private static String describe(Class<?> type) {
        if (type == String.class) {
            return "a string";
        }
        if (type == Long.class) {
            return "a whole number";
        }
        if (type == Boolean.class) {
            return "true or false";
        }
        return type == List.class ? "an array" : "an object";
    }
}
