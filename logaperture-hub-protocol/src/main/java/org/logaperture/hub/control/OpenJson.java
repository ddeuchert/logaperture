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

import org.logaperture.hub.protocol.JsonException;

import javax.management.ObjectName;
import javax.management.openmbean.ArrayType;
import javax.management.openmbean.CompositeData;
import javax.management.openmbean.CompositeDataSupport;
import javax.management.openmbean.CompositeType;
import javax.management.openmbean.OpenDataException;
import javax.management.openmbean.OpenType;
import javax.management.openmbean.SimpleType;
import javax.management.openmbean.TabularData;
import javax.management.openmbean.TabularDataSupport;
import javax.management.openmbean.TabularType;
import java.lang.reflect.Array;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * JMX open data as the hub protocol's JSON, so a read crosses from a node to {@code logctl} (doc/specs/hub.md slice 4).
 * The node writes what its agent operation returned; {@code logctl} reads it back as the operation's open type, as its
 * own copy of the interface declares it, and hands it to the MXBean proxy its commands already use.
 *
 * <p>A composite is an object of its items. Reading keeps only the items both sides know: one the reader doesn't know is
 * left out, and one the node didn't send is missing from the composite, which the MXBean proxy then rebuilds with the
 * constructor that fits, as it does for an agent of another version over JMX (§11.1). Numbers JSON can't hold exactly
 * here (fractions, big numbers) are strings; a date is its milliseconds.
 */
public final class OpenJson {

    private OpenJson() {
    }

    /** {@code value}, open data, as a JSON value: a map, list, string, {@code Long}, {@code Boolean} or null. */
    public static Object write(Object value) {
        if (value == null || value instanceof String || value instanceof Boolean || value instanceof Long) {
            return value;
        }
        if (value instanceof Integer || value instanceof Short || value instanceof Byte) {
            return ((Number) value).longValue();
        }
        if (value instanceof Double || value instanceof Float || value instanceof BigDecimal
                || value instanceof BigInteger || value instanceof Character || value instanceof ObjectName) {
            return value.toString();
        }
        if (value instanceof Date date) {
            return date.getTime();
        }
        if (value instanceof CompositeData composite) {
            Map<String, Object> json = new LinkedHashMap<>();
            for (String item : composite.getCompositeType().keySet()) {
                json.put(item, write(composite.get(item)));
            }
            return json;
        }
        if (value instanceof TabularData table) {
            List<Object> rows = new ArrayList<>();
            for (Object row : table.values()) {
                rows.add(write(row));
            }
            return rows;
        }
        if (value.getClass().isArray()) {
            List<Object> items = new ArrayList<>();
            for (int i = 0; i < Array.getLength(value); i++) {
                items.add(write(Array.get(value, i)));
            }
            return items;
        }
        throw new IllegalArgumentException("not open data: " + value.getClass().getName());
    }

    /**
     * {@code json} read back as open data of {@code type}.
     *
     * @throws JsonException when it doesn't fit the type
     */
    public static Object read(Object json, OpenType<?> type) {
        if (json == null) {
            return null;
        }
        try {
            if (type instanceof SimpleType<?> simple) {
                return simple(json, simple);
            }
            if (type instanceof CompositeType composite) {
                return composite(json, composite);
            }
            if (type instanceof ArrayType<?> array) {
                return array(json, array);
            }
            if (type instanceof TabularType tabular) {
                TabularDataSupport table = new TabularDataSupport(tabular);
                for (Object row : list(json, tabular.getTypeName())) {
                    table.put(composite(row, tabular.getRowType()));
                }
                return table;
            }
        } catch (OpenDataException | IllegalArgumentException | ClassCastException | ArithmeticException e) {
            throw new JsonException("a " + type.getTypeName() + " can't be read: " + e.getMessage());
        }
        throw new JsonException("no reader for " + type.getClass().getName());
    }

    private static Object simple(Object json, SimpleType<?> type) throws OpenDataException {
        String name = type.getClassName();
        if (name.equals(String.class.getName())) {
            return string(json, type);
        }
        if (name.equals(Boolean.class.getName())) {
            if (json instanceof Boolean bool) {
                return bool;
            }
            throw new JsonException("expected true or false, not " + json);
        }
        if (name.equals(Long.class.getName())) {
            return number(json, type);
        }
        if (name.equals(Integer.class.getName())) {
            return Math.toIntExact(number(json, type));
        }
        if (name.equals(Short.class.getName())) {
            return (short) Math.toIntExact(number(json, type));
        }
        if (name.equals(Byte.class.getName())) {
            return (byte) Math.toIntExact(number(json, type));
        }
        if (name.equals(Date.class.getName())) {
            return new Date(number(json, type));
        }
        String text = string(json, type);
        try {
            if (name.equals(Double.class.getName())) {
                return Double.valueOf(text);
            }
            if (name.equals(Float.class.getName())) {
                return Float.valueOf(text);
            }
            if (name.equals(BigDecimal.class.getName())) {
                return new BigDecimal(text);
            }
            if (name.equals(BigInteger.class.getName())) {
                return new BigInteger(text);
            }
        } catch (NumberFormatException e) {
            throw new JsonException("not a number: " + text);
        }
        if (name.equals(Character.class.getName()) && text.length() == 1) {
            return text.charAt(0);
        }
        if (name.equals(ObjectName.class.getName())) {
            try {
                return new ObjectName(text);
            } catch (javax.management.MalformedObjectNameException e) {
                throw new JsonException("not an object name: " + text);
            }
        }
        throw new JsonException("no reader for " + name);
    }

    private static CompositeData composite(Object json, CompositeType type) throws OpenDataException {
        if (!(json instanceof Map<?, ?> object)) {
            throw new JsonException("expected an object for " + type.getTypeName());
        }
        List<String> names = new ArrayList<>();
        List<String> descriptions = new ArrayList<>();
        List<OpenType<?>> types = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (String item : type.keySet()) {
            if (object.containsKey(item)) {
                names.add(item);
                descriptions.add(type.getDescription(item));
                types.add(type.getType(item));
                values.add(read(object.get(item), type.getType(item)));
            }
        }
        CompositeType sent = names.size() == type.keySet().size() ? type
                : new CompositeType(type.getTypeName(), type.getDescription(), names.toArray(String[]::new),
                        descriptions.toArray(String[]::new), types.toArray(OpenType<?>[]::new));
        return new CompositeDataSupport(sent, names.toArray(String[]::new), values.toArray());
    }

    private static Object array(Object json, ArrayType<?> type) throws OpenDataException {
        List<?> items = list(json, type.getTypeName());
        OpenType<?> element = type.getDimension() == 1 ? type.getElementOpenType()
                : ArrayType.getArrayType(type.getElementOpenType()); // one dimension less
        if (type.getDimension() > 2) {
            throw new JsonException("arrays of more than two dimensions aren't read");
        }
        Class<?> component;
        if (type.isPrimitiveArray() && type.getDimension() == 1) {
            component = primitive(type.getElementOpenType().getClassName());
        } else {
            component = componentClass(element);
        }
        Object array = Array.newInstance(component, items.size());
        for (int i = 0; i < items.size(); i++) {
            Array.set(array, i, read(items.get(i), element));
        }
        return array;
    }

    private static Class<?> componentClass(OpenType<?> element) {
        if (element instanceof CompositeType) {
            return CompositeData.class;
        }
        if (element instanceof TabularType) {
            return TabularData.class;
        }
        try {
            return Class.forName(element.getClassName(), false, OpenJson.class.getClassLoader());
        } catch (ClassNotFoundException e) {
            throw new JsonException("no class " + element.getClassName());
        }
    }

    private static Class<?> primitive(String boxed) {
        return switch (boxed) {
            case "java.lang.Boolean" -> boolean.class;
            case "java.lang.Character" -> char.class;
            case "java.lang.Byte" -> byte.class;
            case "java.lang.Short" -> short.class;
            case "java.lang.Integer" -> int.class;
            case "java.lang.Long" -> long.class;
            case "java.lang.Float" -> float.class;
            case "java.lang.Double" -> double.class;
            default -> throw new JsonException("no primitive for " + boxed);
        };
    }

    private static List<?> list(Object json, String what) {
        if (json instanceof List<?> list) {
            return list;
        }
        throw new JsonException("expected a list for " + what);
    }

    private static String string(Object json, OpenType<?> type) {
        if (json instanceof String text) {
            return text;
        }
        throw new JsonException("expected a string for " + type.getTypeName() + ", not " + json);
    }

    private static long number(Object json, OpenType<?> type) {
        if (json instanceof Long number) {
            return number;
        }
        throw new JsonException("expected a whole number for " + type.getTypeName() + ", not " + json);
    }
}
