/*
 * Copyright 2026 Conductor Authors.
 * <p>
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 * <p>
 * http://www.apache.org/licenses/LICENSE-2.0
 * <p>
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on
 * an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations under the License.
 */
package org.conductoross.conductor.sdk.internal;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.time.temporal.Temporal;
import java.time.temporal.TemporalAmount;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JavaType;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.cfg.EnumFeature;
import tools.jackson.databind.introspect.BeanPropertyDefinition;
import tools.jackson.databind.introspect.ClassIntrospector;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.TypeFactory;

/**
 * JSON conventions shared by workflow code, workers and the client. Task output follows the same
 * rule as annotated workers: a scalar, string, enum or collection is {@code {"result": value}}, a
 * map is the output itself, and any other object is converted to a map of its properties.
 */
public final class Json {

    public static final ObjectMapper MAPPER = create();

    private Json() {}

    /**
     * The settings name each Jackson 2 default that Jackson 3 changed, so the JSON of a task's
     * input and output, and of a recorded value, is the same with both: enums by name, durations
     * as numbers, properties in declaration order, getters and final fields as mutators.
     */
    private static ObjectMapper create() {
        return JsonMapper.builder()
                .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
                .disable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
                .disable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .disable(SerializationFeature.FAIL_ON_EMPTY_BEANS)
                .disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS)
                .enable(DateTimeFeature.WRITE_DURATIONS_AS_TIMESTAMPS)
                .disable(EnumFeature.READ_ENUMS_USING_TO_STRING, EnumFeature.WRITE_ENUMS_USING_TO_STRING)
                .enable(MapperFeature.USE_GETTERS_AS_SETTERS, MapperFeature.ALLOW_FINAL_FIELDS_AS_MUTATORS)
                .disable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
                .changeDefaultPropertyInclusion(v -> v.withValueInclusion(JsonInclude.Include.NON_NULL))
                .build();
    }

    /**
     * The properties {@link #MAPPER} finds on a bean type, each with its JSON name and type, as it
     * writes the type: one answer for the schemas a task declares and for the compiler.
     */
    public static List<BeanPropertyDefinition> serializedProperties(JavaType type) {
        ClassIntrospector introspector = MAPPER.serializationConfig().classIntrospectorInstance();
        return introspector.introspectForSerialization(type, introspector.introspectClassAnnotations(type)).findProperties();
    }

    /** Converts a value to plain JSON structures: maps, lists, strings, numbers, booleans. */
    public static Object plain(Object value) {
        return value == null ? null : converted(value, MAPPER.constructType(Object.class));
    }

    /**
     * A conversion that fails throws {@link IllegalArgumentException}, as the callers expect and as
     * Jackson 2 did; Jackson 3 throws its own exception.
     */
    private static <T> T converted(Object value, JavaType type) {
        try {
            return MAPPER.convertValue(value, type);
        } catch (JacksonException e) {
            throw new IllegalArgumentException(e.getMessage(), e);
        }
    }

    public static <T> T convert(Object value, Type type) {
        if (value == null) {
            return null;
        }
        JavaType javaType = MAPPER.getTypeFactory().constructType(type);
        return converted(value, javaType);
    }

    /**
     * A server's answer (an HTTP body, a model's reply) as {@code type}. The server parses an
     * answer that is JSON, so text asked of an object or an array is that JSON, as text.
     */
    @SuppressWarnings("unchecked")
    public static <T> T convertAnswer(Object value, Type type) {
        if (type == String.class && (value instanceof Map<?, ?> || value instanceof List<?>)) {
            return (T) MAPPER.writeValueAsString(value);
        }
        return convert(value, type);
    }

    @SuppressWarnings("unchecked")
    public static Map<String, Object> map(Object value) {
        if (value == null) {
            return new LinkedHashMap<>();
        }
        return converted(value, MAPPER.constructType(LinkedHashMap.class));
    }

    /** Whether values of this type travel as {@code {"result": value}}. */
    public static boolean isWrapped(Type type) {
        Class<?> raw = raw(type);
        return raw.isPrimitive()
                || CharSequence.class.isAssignableFrom(raw)
                || Number.class.isAssignableFrom(raw)
                || Boolean.class == raw
                || Character.class == raw
                || raw.isEnum()
                || Collection.class.isAssignableFrom(raw)
                || raw.isArray()
                // values JSON writes as a string or a number, not as an object
                || Temporal.class.isAssignableFrom(raw)
                || TemporalAmount.class.isAssignableFrom(raw)
                || Date.class.isAssignableFrom(raw)
                || UUID.class == raw;
    }

    /** Encodes a task result or workflow result as an output map. */
    public static Map<String, Object> encodeOutput(Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (value == null) {
            return out;
        }
        if (value instanceof Map<?, ?> m) {
            m.forEach((k, v) -> out.put(String.valueOf(k), plain(v)));
            return out;
        }
        // an object spreads into the output; any other value (a scalar, a list, or a type JSON
        // writes as one value, such as a UUID) is the result
        Object plain = plain(value);
        if (!isWrapped(value.getClass()) && plain instanceof Map<?, ?> m) {
            m.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        out.put("result", plain);
        return out;
    }

    /** Decodes an output map produced by {@link #encodeOutput} into the given type. */
    public static Object decodeOutput(Map<String, Object> output, Type type) {
        Class<?> raw = raw(type);
        if (raw == void.class || raw == Void.class) {
            return null;
        }
        if (output == null) {
            return null;
        }
        if (isWrapped(type)) {
            return convert(output.get("result"), type);
        }
        if (Object.class == raw) {
            return output.containsKey("result") && output.size() == 1 ? output.get("result") : output;
        }
        try {
            return convert(output, type);
        } catch (IllegalArgumentException e) {
            // a value that is not a JSON object (a UUID, say) is carried under "result"
            if (output.size() == 1 && output.containsKey("result")) {
                return convert(output.get("result"), type);
            }
            throw e;
        }
    }

    /**
     * A value as it is recorded for a re-run to read back: its JSON, and the type to read that
     * JSON as. The type is the value's class, with the element types of a list, set or map taken
     * from its elements, since a re-run has only the JSON: a {@code List<Order>} is recorded as a
     * list of {@code Order}, not as the list class that happened to hold it.
     */
    public static Map<String, Object> record(Object value) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("value", plain(value));
        if (value != null) {
            record.put("type", typeOf(value).toCanonical());
        }
        return record;
    }

    /** Reads back a value recorded with {@link #record}; classes are found through {@code loader}. */
    public static Object recorded(Map<?, ?> record, ClassLoader loader) {
        Object value = record.get("value");
        Object type = record.get("type");
        if (value == null || type == null) {
            return value;
        }
        JavaType javaType;
        try {
            javaType = MAPPER.getTypeFactory().withClassLoader(loader).constructFromCanonical(type.toString());
        } catch (IllegalArgumentException e) {
            return value; // a class this build no longer has: the plain JSON value
        }
        return converted(value, javaType);
    }

    /** The type to read a value's JSON back as. */
    private static JavaType typeOf(Object value) {
        TypeFactory types = MAPPER.getTypeFactory();
        if (value instanceof Map<?, ?> m) {
            return types.constructMapType(LinkedHashMap.class, common(m.keySet()), common(m.values()));
        }
        if (value instanceof Collection<?> c) {
            @SuppressWarnings("rawtypes") // what TypeFactory.constructCollectionType takes
            Class<? extends Collection> holder = value instanceof SortedSet ? TreeSet.class
                    : value instanceof Set ? LinkedHashSet.class
                    : ArrayList.class;
            return types.constructCollectionType(holder, common(c));
        }
        // an enum constant with a body is its own class: the enum is what reads it back
        return types.constructType(value instanceof Enum<?> e ? e.getDeclaringClass() : value.getClass());
    }

    /** The one type all of these values are read back as; any JSON value when they differ. */
    private static JavaType common(Collection<?> values) {
        JavaType common = null;
        for (Object v : values) {
            if (v == null) {
                continue;
            }
            JavaType type = typeOf(v);
            if (common != null && !common.equals(type)) {
                return MAPPER.getTypeFactory().constructType(Object.class);
            }
            common = type;
        }
        return common == null ? MAPPER.getTypeFactory().constructType(Object.class) : common;
    }

    private static Class<?> raw(Type type) {
        if (type instanceof Class<?> c) {
            return c;
        }
        if (type instanceof ParameterizedType p) {
            return (Class<?>) p.getRawType();
        }
        return Object.class;
    }
}
