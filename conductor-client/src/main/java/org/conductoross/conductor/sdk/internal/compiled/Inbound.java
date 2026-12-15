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
package org.conductoross.conductor.sdk.internal.compiled;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;

/**
 * The check a value from outside passes on the server before the code reads it: a workflow's
 * input, a task's result. A native run decodes such a value into its Java type; a compiled one has
 * no host to decode it, so the server checks that the value has the type's shape and the code then
 * reads it as it was sent. The check admits the value or fails the workflow; it never changes the
 * value (a script that rebuilt it would write a whole double as an integer).
 *
 * <p>What is admitted, by declared type: text or null for a String; a whole number in range for an
 * int, a long, a short or a byte; a number, or the text Java writes for NaN and the infinities,
 * for a double or a float; true or false for a boolean; text of one character for a char; one of
 * the constants' names for an enum; an object whose components are each admitted for a record
 * (other keys are let through); a list of admitted items; an object of admitted values for a map.
 * Null is admitted wherever Java can hold it: anywhere but a primitive. A value typed Object or
 * {@code Map<String, Object>} is any JSON.
 */
final class Inbound {

    /** Every declared type the check can admit: the types whose JSON form follows from their structure. */
    static final String PLAIN_TYPES = "String, int, long, double, boolean, char and their boxes, an enum, a record of these,"
            + " List<T>, Map<String, T>, or Object";

    private final Evaluator ev;
    private final String site;
    /** The records the schemas name: each one's components, by the name it has in JSON. */
    private final Map<String, Object> records = new LinkedHashMap<>();
    private final List<String> checks = new ArrayList<>();
    final JsNode.Script script = new JsNode.Script();

    Inbound(Evaluator ev, String site) {
        this.ev = ev;
        this.site = site;
    }

    /** Whether a value of this type needs a check: all but those that are any JSON, or nothing at all. */
    static boolean typed(Type type) {
        Class<?> raw = Evaluator.rawOf(type);
        return raw != void.class && raw != Void.class && raw != Object.class;
    }

    /** Adds the check of one value: where the server keeps it, and the type the code declares for it. */
    void add(Expr.Path where, Type type) {
        Object schema = schema(type);
        if (!"any".equals(schema)) {
            checks.add("chk($." + script.bind(Expr.server(where)) + ", " + json(schema) + ", " + JsNode.quote(where.path()) + ")");
        }
    }

    boolean isEmpty() {
        return checks.isEmpty();
    }

    /** The script of a SWITCH: {@code ok}, or the reason the workflow fails with. */
    String program() {
        StringBuilder sb = new StringBuilder();
        sb.append("var T = ").append(json(records)).append(";\n").append(CHECK).append("\n(function () {\n  var why = ");
        sb.append(String.join("\n      || ", checks));
        sb.append(";\n  return why ? why + ' (' + ").append(JsNode.quote(site)).append(" + ')' : '").append(JsNode.OK).append("';\n})();");
        return sb.toString();
    }

    private Object schema(Type type) {
        Class<?> raw = Evaluator.rawOf(type);
        if (!(type instanceof Class<?>) && !(type instanceof ParameterizedType) || raw == Object.class) {
            // a type variable or a wildcard: whatever arrives
            ev.admit(ev.language.type(Object.class), site, "reads a value of any type from outside the workflow");
            return "any";
        }
        if (raw.isEnum()) {
            if (!Evaluator.plainEnum(raw)) {
                throw notPlain(raw, "an enum with its own toString or a Jackson annotation");
            }
            ev.admit(ev.language.form("type.enum"), site, "reads an enum from outside the workflow");
            List<Object> names = new ArrayList<>();
            for (Object constant : raw.getEnumConstants()) {
                names.add(String.valueOf(Json.plain(constant)));
            }
            return Map.of("e", names, "n", raw.getSimpleName());
        }
        if (raw.isRecord()) {
            if (!ev.plainRecord(raw)) {
                throw notPlain(raw, "a record with its own constructor, accessors or getters, or a Jackson annotation");
            }
            ev.admit(ev.language.form("type.record"), site, "reads a record from outside the workflow");
            String key = raw.getName();
            if (!records.containsKey(key)) {
                Map<String, Object> fields = new LinkedHashMap<>();
                records.put(key, Map.of("n", raw.getSimpleName(), "f", fields)); // before its components: a record may hold itself
                for (RecordComponent rc : raw.getRecordComponents()) {
                    fields.put(MethodRefs.propertyName(rc.getAccessor()), schema(rc.getGenericType()));
                }
            }
            return Map.of("r", key);
        }
        // every other type is one the specification names, or it is not a value type
        Language.Entry rule = ev.language.type(raw);
        if (rule == null) {
            throw notPlain(raw, null);
        }
        ev.used.add(rule.key());
        if (raw == List.class) {
            return Map.of("l", argument(type, 0));
        }
        if (raw == Map.class) {
            Type key = type instanceof ParameterizedType pt && pt.getActualTypeArguments().length == 2 ? pt.getActualTypeArguments()[0]
                    : String.class;
            if (key instanceof Class<?> k && k != String.class && k != Object.class) {
                throw notPlain(raw, "a map whose keys are not text");
            }
            return Map.of("m", argument(type, 1));
        }
        return raw.getSimpleName(); // text, a number, a boolean, a char: checked by its name
    }

    private Object argument(Type type, int index) {
        return type instanceof ParameterizedType pt && pt.getActualTypeArguments().length > index
                ? schema(pt.getActualTypeArguments()[index]) : "any";
    }

    private Refused notPlain(Class<?> raw, String what) {
        return new Refused(site, "reads a " + raw.getSimpleName() + " from outside the workflow" + (what == null ? "" : " (" + what + ")")
                + ", a type whose JSON form the server cannot check",
                "declare it as one of: " + PLAIN_TYPES);
    }

    /** A schema as a JavaScript literal: names of types, components and constants only. */
    private static String json(Object v) {
        if (v instanceof Map<?, ?> m) {
            StringBuilder sb = new StringBuilder("{");
            for (Map.Entry<?, ?> e : m.entrySet()) {
                sb.append(sb.length() > 1 ? ", " : "").append(JsNode.quote(String.valueOf(e.getKey()))).append(": ").append(json(e.getValue()));
            }
            return sb.append('}').toString();
        }
        if (v instanceof List<?> l) {
            StringBuilder sb = new StringBuilder("[");
            for (Object x : l) {
                sb.append(sb.length() > 1 ? ", " : "").append(json(x));
            }
            return sb.append(']').toString();
        }
        return JsNode.quote(String.valueOf(v));
    }

    /**
     * {@code chk(value, type, path)}: null when the value is admitted, else what is wrong with it.
     * A JSON object arrives as a map of the server's: its keys are listed with {@code for in}, a
     * key it lacks reads as undefined.
     */
    private static final String CHECK = String.join("\n",
            "function kind(v) {",
            "  return v === null || v === undefined ? 'null' : Array.isArray(v) ? 'a list' : typeof v === 'object' ? 'an object'",
            "      : typeof v === 'string' ? 'text' : typeof v === 'boolean' ? 'a boolean' : 'the number ' + v;",
            "}",
            "function bad(p, t, v) { return p + ': expected ' + t + ', got ' + kind(v); }",
            "function whole(v, lo, hi) { return typeof v === 'number' && Number.isInteger(v) && v >= lo && v <= hi; }",
            "function chk(v, t, p) {",
            "  var nul = v === null || v === undefined;",
            "  if (t === 'any') { return null; }",
            "  if (typeof t === 'string') {",
            "    if (nul) { return t.charAt(0) === t.charAt(0).toLowerCase() ? bad(p, t, v) : null; }",
            "    switch (t) {",
            "      case 'String': return typeof v === 'string' ? null : bad(p, t, v);",
            "      case 'int': case 'Integer': return whole(v, -2147483648, 2147483647) ? null : bad(p, t, v);",
            "      case 'short': case 'Short': return whole(v, -32768, 32767) ? null : bad(p, t, v);",
            "      case 'byte': case 'Byte': return whole(v, -128, 127) ? null : bad(p, t, v);",
            // 2^63 is a double exactly: a whole number below it, and not below -2^63, is a long
            "      case 'long': case 'Long':",
            "        return typeof v === 'number' && Number.isInteger(v) && v >= -9223372036854775808 && v < 9223372036854775808",
            "            ? null : bad(p, t, v);",
            "      case 'double': case 'Double': case 'float': case 'Float':",
            "        return typeof v === 'number' || v === 'NaN' || v === 'Infinity' || v === '-Infinity' ? null : bad(p, t, v);",
            "      case 'boolean': case 'Boolean': return typeof v === 'boolean' ? null : bad(p, t, v);",
            "      case 'char': case 'Character': return typeof v === 'string' && v.length === 1 ? null : bad(p, t, v);",
            "    }",
            "    return bad(p, t, v);",
            "  }",
            "  if (nul) { return null; }",
            "  var w, i, k;",
            "  if (t.e) { return typeof v === 'string' && t.e.indexOf(v) >= 0 ? null : bad(p, t.n, v); }",
            "  if (t.l) {",
            "    if (!Array.isArray(v)) { return bad(p, 'a list', v); }",
            "    for (i = 0; i < v.length; i++) { w = chk(v[i], t.l, p + '[' + i + ']'); if (w) { return w; } }",
            "    return null;",
            "  }",
            "  if (typeof v !== 'object' || Array.isArray(v)) { return bad(p, t.m ? 'a map' : T[t.r].n, v); }",
            "  if (t.m) {",
            "    for (k in v) { w = chk(v[k], t.m, p + '.' + k); if (w) { return w; } }",
            "    return null;",
            "  }",
            "  var f = T[t.r].f;",
            "  for (k in f) { w = chk(v[k], f[k], p + '.' + k); if (w) { return w; } }",
            "  return null;",
            "}");
}
