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

/**
 * Whether a text is exactly one JSON value (RFC 8259), with only whitespace around it. Fan-out embeds each
 * instance's {@code --json} reply unchanged in its own document, so it checks the reply is one value first
 * (doc/specs/exec-fan-out.md "What the operator sees"). It reads nothing into objects: {@code logctl} has no use
 * for the values themselves (E2).
 */
final class JsonCheck {

    private static final int MAX_DEPTH = 512;

    private final String text;
    private int pos;

    private JsonCheck(String text) {
        this.text = text;
    }

    static boolean isOneValue(String text) {
        JsonCheck check = new JsonCheck(text);
        try {
            check.whitespace();
            check.value(0);
            check.whitespace();
            return check.pos == text.length();
        } catch (IllegalArgumentException | IndexOutOfBoundsException e) {
            return false;
        }
    }

    private void value(int depth) {
        if (depth > MAX_DEPTH) {
            throw new IllegalArgumentException("too deep");
        }
        char c = text.charAt(pos);
        switch (c) {
            case '{' -> object(depth);
            case '[' -> array(depth);
            case '"' -> string();
            case 't' -> literal("true");
            case 'f' -> literal("false");
            case 'n' -> literal("null");
            default -> number();
        }
    }

    private void object(int depth) {
        pos++;
        whitespace();
        if (text.charAt(pos) == '}') {
            pos++;
            return;
        }
        while (true) {
            whitespace();
            if (text.charAt(pos) != '"') {
                throw new IllegalArgumentException("key");
            }
            string();
            whitespace();
            expect(':');
            whitespace();
            value(depth + 1);
            whitespace();
            char c = text.charAt(pos++);
            if (c == '}') {
                return;
            }
            if (c != ',') {
                throw new IllegalArgumentException("object");
            }
        }
    }

    private void array(int depth) {
        pos++;
        whitespace();
        if (text.charAt(pos) == ']') {
            pos++;
            return;
        }
        while (true) {
            whitespace();
            value(depth + 1);
            whitespace();
            char c = text.charAt(pos++);
            if (c == ']') {
                return;
            }
            if (c != ',') {
                throw new IllegalArgumentException("array");
            }
        }
    }

    private void string() {
        expect('"');
        while (true) {
            char c = text.charAt(pos++);
            if (c == '"') {
                return;
            }
            if (c < 0x20) {
                throw new IllegalArgumentException("control character");
            }
            if (c == '\\') {
                char escape = text.charAt(pos++);
                if (escape == 'u') {
                    for (int i = 0; i < 4; i++) {
                        if (Character.digit(text.charAt(pos++), 16) < 0) {
                            throw new IllegalArgumentException("escape");
                        }
                    }
                } else if ("\"\\/bfnrt".indexOf(escape) < 0) {
                    throw new IllegalArgumentException("escape");
                }
            }
        }
    }

    private void number() {
        int start = pos;
        if (text.charAt(pos) == '-') {
            pos++;
        }
        if (text.charAt(pos) == '0') {
            pos++;
        } else {
            digits();
        }
        if (pos < text.length() && text.charAt(pos) == '.') {
            pos++;
            digits();
        }
        if (pos < text.length() && (text.charAt(pos) == 'e' || text.charAt(pos) == 'E')) {
            pos++;
            if (text.charAt(pos) == '+' || text.charAt(pos) == '-') {
                pos++;
            }
            digits();
        }
        if (pos == start) {
            throw new IllegalArgumentException("number");
        }
    }

    private void digits() {
        int start = pos;
        while (pos < text.length() && text.charAt(pos) >= '0' && text.charAt(pos) <= '9') {
            pos++;
        }
        if (pos == start) {
            throw new IllegalArgumentException("digits");
        }
    }

    private void literal(String word) {
        if (!text.startsWith(word, pos)) {
            throw new IllegalArgumentException(word);
        }
        pos += word.length();
    }

    private void expect(char c) {
        if (text.charAt(pos++) != c) {
            throw new IllegalArgumentException(String.valueOf(c));
        }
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
}
