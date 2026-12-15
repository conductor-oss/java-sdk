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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.internal.Entries;

/**
 * A value as the server computes it: where it is read from ({@code ${...}}), a string built from
 * such reads, an object or list of them, or a JavaScript expression. {@link Tainted} is a value
 * the server cannot read: the method is refused where the code uses it.
 */
sealed interface Expr {

    /** A constant, as JSON (already {@code Json.plain}). */
    record Lit(Object value) implements Expr {}

    /**
     * A value read from the execution: {@code path} is what goes between {@code ${ and }}, such as
     * {@code workflow.input.name}, {@code greet.output.result}, or an indirection {@code
     * ${workflow.variables.phi_1}.label}.
     */
    record Path(String path) implements Expr {
        private static final Pattern NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

        Path field(String name) {
            return new Path(NAME.matcher(name).matches() ? path + "." + name
                    : path + "['" + name.replace("\\", "\\\\").replace("'", "\\'") + "']");
        }

        Path index(int i) {
            return new Path(path + "[" + i + "]");
        }
    }

    /** A string: literal parts and values the server renders with {@code toString}. */
    record Tmpl(List<Object> parts) implements Expr {}

    /** An object whose fields are values, in order. */
    record Obj(LinkedHashMap<String, Expr> fields) implements Expr {}

    /** A list of values. */
    record Arr(List<Expr> items) implements Expr {}

    /** A value computed by a JavaScript expression of other values; an INLINE task makes it readable. */
    record Js(JsNode node) implements Expr {}

    /** A value the server cannot read (why, and where the code made it): using it is refused. */
    record Tainted(String why, String site) implements Expr {}

    /** Whether the server can place this value in a task's input as it is, with no task to compute it. */
    static boolean placeable(Expr e) {
        return switch (e) {
            case Lit l -> true;
            case Path p -> true;
            case Tmpl t -> t.parts().stream().allMatch(p -> p instanceof String || p instanceof Expr x && placeable(x));
            case Obj o -> o.fields().values().stream().allMatch(Expr::placeable);
            case Arr a -> a.items().stream().allMatch(Expr::placeable);
            case Js j -> false;
            case Tainted t -> false;
        };
    }

    /** The first value inside that only Java can compute, or null. */
    static Tainted taint(Expr e) {
        return switch (e) {
            case Tainted t -> t;
            case Tmpl t -> t.parts().stream().filter(p -> p instanceof Expr).map(p -> taint((Expr) p))
                    .filter(x -> x != null).findFirst().orElse(null);
            case Obj o -> o.fields().values().stream().map(Expr::taint).filter(x -> x != null).findFirst().orElse(null);
            case Arr a -> a.items().stream().map(Expr::taint).filter(x -> x != null).findFirst().orElse(null);
            default -> null;
        };
    }

    /**
     * The value as a task's input holds it: constants with {@code ${} escaped as {@code $${}, reads
     * as {@code ${...}}. Only for {@link #placeable} values.
     */
    static Object server(Expr e) {
        return switch (e) {
            case Lit l -> Entries.escape(l.value());
            case Path p -> "${" + p.path() + "}";
            case Tmpl t -> {
                StringBuilder sb = new StringBuilder();
                for (Object part : t.parts()) {
                    if (part instanceof String s) {
                        sb.append(Entries.escape(s));
                    } else if (part instanceof Lit l) {
                        sb.append(Entries.escape(String.valueOf(l.value())));
                    } else if (part instanceof Path p) {
                        sb.append("${").append(p.path()).append('}');
                    } else if (part instanceof Tmpl inner) {
                        sb.append(server(inner));
                    } else {
                        throw new IllegalStateException("not placeable in a string: " + part);
                    }
                }
                yield sb.toString();
            }
            case Obj o -> {
                Map<String, Object> m = new LinkedHashMap<>();
                o.fields().forEach((k, v) -> m.put(k, server(v)));
                yield m;
            }
            case Arr a -> {
                List<Object> l = new ArrayList<>();
                a.items().forEach(v -> l.add(server(v)));
                yield l;
            }
            case Js j -> throw new IllegalStateException("a JavaScript value needs a task to compute it");
            case Tainted t -> throw new IllegalStateException("a value the server cannot read: " + t.why());
        };
    }
}
