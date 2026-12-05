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

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** doc/specs/hub.md C3: a strict reader with limits, and a writer that always gives the same text. */
class JsonTest {

    @Test
    void readsEveryKindOfValue() {
        Map<String, Object> object = Json.parseObject(
                " {\"s\":\"a\\\"b\\u00e9\\n\",\"n\":-42,\"t\":true,\"f\":false,\"z\":null,\"a\":[1,[],{}]} ");
        assertEquals("a\"b\u00e9\n", object.get("s"));
        assertEquals(-42L, object.get("n"));
        assertEquals(Boolean.TRUE, object.get("t"));
        assertEquals(Boolean.FALSE, object.get("f"));
        assertTrue(object.containsKey("z"));
        assertNull(object.get("z"));
        assertEquals(List.of(1L, List.of(), Map.of()), object.get("a"));
        assertEquals(List.of("s", "n", "t", "f", "z", "a"), List.copyOf(object.keySet()));
    }

    @Test
    void writesCompactlyInTheMapsOrder() {
        Map<String, Object> object = new LinkedHashMap<>();
        object.put("b", "x\"\\\n\u0001é");
        object.put("a", List.of(1L, 2, true, Map.of()));
        object.put("c", null);
        assertEquals("{\"b\":\"x\\\"\\\\\\n\\u0001é\",\"a\":[1,2,true,{}],\"c\":null}", Json.write(object));
    }

    @Test
    void roundTripsToTheSameText() {
        String text = "{\"fleet\":\"KeywordService\",\"revision\":42,\"settings\":[{\"logger\":\"com.acme\","
                + "\"level\":\"DEBUG\",\"note\":\"tab\\there \\ud83d\\ude00\"}]}";
        String written = Json.write(Json.parse(text));
        assertEquals(text.replace("\\ud83d\\ude00", "\ud83d\ude00"), written);
        assertEquals(written, Json.write(Json.parse(written)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", " ", "{", "[1,]", "{\"a\":1,}", "{\"a\" 1}", "{a:1}", "01", "-", "1.5", "1e3",
            "\"\\x\"", "\"\\u12g4\"", "\"a\u0001\"", "\"\\ud800\"", "\"\\udc00x\"", "tru", "nul", "[1] 2",
            "{\"a\":1,\"a\":2}", "99999999999999999999", "'a'", "\"unterminated"})
    void refusesWhatIsNotStrictJson(String text) {
        assertThrows(JsonException.class, () -> Json.parse(text));
    }

    @Test
    void enforcesItsLimits() {
        Json.Limits small = new Json.Limits(100, 3, 5, 10);
        assertThrows(JsonException.class, () -> Json.parse(" ".repeat(101), small));
        Json.parse("[[[1]]]", small);
        assertThrows(JsonException.class, () -> Json.parse("[[[[1]]]]", small));
        Json.parse("\"abcde\"", small);
        assertThrows(JsonException.class, () -> Json.parse("\"abcdef\"", small));
        assertThrows(JsonException.class, () -> Json.parse("[1,2,3,4,5,6,7,8,9,10]", small));
        assertThrows(JsonException.class, () -> Json.parse("[".repeat(10_000) + "]".repeat(10_000)));
    }

    @Test
    void typedAccessorsNameTheMember() {
        Map<String, Object> object = Json.parseObject("{\"n\":1,\"s\":\"x\"}");
        assertEquals(1L, Json.number(object, "n"));
        assertEquals("\"n\" is not a string", assertThrows(JsonException.class, () -> Json.string(object, "n"))
                .getMessage());
        assertEquals("\"m\" is missing", assertThrows(JsonException.class, () -> Json.list(object, "m"))
                .getMessage());
    }

    /** Random bytes never escape as anything but a JsonException, and never hang. */
    @Test
    void randomInputFailsCleanly() {
        Random random = new Random(448);
        String alphabet = "{}[]\",:\\u0123456789-eE.tfnrl aA\n\t\u0001\ud800";
        for (int round = 0; round < 20_000; round++) {
            StringBuilder text = new StringBuilder();
            int length = random.nextInt(40);
            for (int i = 0; i < length; i++) {
                text.append(alphabet.charAt(random.nextInt(alphabet.length())));
            }
            try {
                Object value = Json.parse(text.toString());
                assertEquals(Json.write(value), Json.write(Json.parse(Json.write(value))));
            } catch (JsonException expected) {
                // refused cleanly
            }
        }
    }

    @Test
    void fleetNames() {
        assertTrue(Names.isValid("KeywordService"));
        assertTrue(Names.isValid("smtp-service_2.prod"));
        for (String bad : new String[] {"", ".hidden", "-x", "../etc", "a/b", "a b", "ä", "x".repeat(65), "a\\b"}) {
            assertTrue(Names.problem(bad, "fleet") != null, bad);
        }
        assertEquals("keywordservice", Names.key("KeywordService"));
        assertEquals("i", Names.key("I"));
    }
}
