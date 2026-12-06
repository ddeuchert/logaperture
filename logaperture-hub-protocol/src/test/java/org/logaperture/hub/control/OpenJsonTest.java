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
package org.logaperture.hub.control;

import org.junit.jupiter.api.Test;
import org.logaperture.hub.protocol.Json;
import org.logaperture.hub.protocol.JsonException;

import javax.management.openmbean.ArrayType;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.CompositeDataSupport;
import javax.management.openmbean.CompositeType;
import javax.management.openmbean.OpenType;
import javax.management.openmbean.SimpleType;
import javax.management.openmbean.TabularData;
import javax.management.openmbean.TabularDataSupport;
import javax.management.openmbean.TabularType;
import java.math.BigDecimal;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Open data through the hub's JSON and back (doc/specs/hub.md slice 4). */
class OpenJsonTest {

    private static final CompositeType LOGGER = type("Logger", new String[] {"name", "level", "count", "active"},
            new OpenType<?>[] {SimpleType.STRING, SimpleType.STRING, SimpleType.INTEGER, SimpleType.BOOLEAN});

    private static CompositeType type(String name, String[] items, OpenType<?>[] types) {
        try {
            return new CompositeType(name, name, items, items, types);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static CompositeData logger(String name, String level, int count) throws Exception {
        return new CompositeDataSupport(LOGGER, new String[] {"name", "level", "count", "active"},
                new Object[] {name, level, count, true});
    }

    /** Written, sent as text, and read back, as a read's result travels. */
    private static Object roundTrip(Object value, OpenType<?> type) {
        return OpenJson.read(Json.parse(Json.write(OpenJson.write(value))), type);
    }

    @Test
    void compositesListsAndValuesComeBackAsTheyWere() throws Exception {
        CompositeData one = logger("com.acme", null, 3);
        assertEquals(one, roundTrip(one, LOGGER));
        ArrayType<CompositeData[]> loggers = ArrayType.getArrayType(LOGGER);
        CompositeData[] list = {one, logger("org.x", "DEBUG", 0)};
        assertArrayEquals(list, (Object[]) roundTrip(list, loggers));
        assertArrayEquals(new String[] {"a", null}, (Object[]) roundTrip(new String[] {"a", null},
                ArrayType.getArrayType(SimpleType.STRING)));
        assertArrayEquals(new int[] {1, 2}, (int[]) roundTrip(new int[] {1, 2},
                ArrayType.getPrimitiveArrayType(int[].class)));
        assertEquals(2.5d, roundTrip(2.5d, SimpleType.DOUBLE));
        assertEquals(new BigDecimal("1.10"), roundTrip(new BigDecimal("1.10"), SimpleType.BIGDECIMAL));
        assertEquals(new Date(1_700_000_000_000L), roundTrip(new Date(1_700_000_000_000L), SimpleType.DATE));
        assertEquals(7L, roundTrip(7L, SimpleType.LONG));
        assertEquals((short) 7, roundTrip((short) 7, SimpleType.SHORT));
        assertEquals('x', roundTrip('x', SimpleType.CHARACTER));
        assertEquals(null, roundTrip(null, LOGGER));
    }

    @Test
    void tablesComeBackRowByRow() throws Exception {
        TabularType table = new TabularType("Loggers", "Loggers", LOGGER, new String[] {"name"});
        TabularDataSupport data = new TabularDataSupport(table);
        data.put(logger("a", "INFO", 1));
        data.put(logger("b", "WARN", 2));
        TabularData back = (TabularData) roundTrip(data, table);
        assertEquals(2, back.size());
        assertEquals(logger("b", "WARN", 2), back.get(new Object[] {"b"}));
    }

    @Test
    void onlyItemsBothSidesKnowAreKept() {
        Map<String, Object> fromANewerNode = Map.of("name", "com.acme", "level", "INFO", "count", 1L, "active", true,
                "somethingNew", "x");
        CompositeData read = (CompositeData) OpenJson.read(fromANewerNode, LOGGER);
        assertEquals(LOGGER, read.getCompositeType(), "an item this side doesn't know is left out");

        Map<String, Object> fromAnOlderNode = Map.of("name", "com.acme", "level", "INFO");
        CompositeData older = (CompositeData) OpenJson.read(fromAnOlderNode, LOGGER);
        assertEquals("Logger", older.getCompositeType().getTypeName());
        assertTrue(older.containsKey("name"));
        assertFalse(older.containsKey("count"), "missing, for the MXBean proxy to rebuild without it");
    }

    @Test
    void whatDoesntFitTheTypeIsRefused() {
        assertThrows(JsonException.class, () -> OpenJson.read("three", SimpleType.INTEGER));
        assertThrows(JsonException.class, () -> OpenJson.read(1L << 40, SimpleType.INTEGER));
        assertThrows(JsonException.class, () -> OpenJson.read(List.of(), LOGGER));
        assertThrows(JsonException.class, () -> OpenJson.read(Map.of(), SimpleType.STRING));
        assertThrows(JsonException.class, () -> OpenJson.read("1.x", SimpleType.DOUBLE));
        assertThrows(JsonException.class, () -> OpenJson.read(Map.of("name", 5L), LOGGER));
        assertThrows(IllegalArgumentException.class, () -> OpenJson.write(new Object()));
    }
}
