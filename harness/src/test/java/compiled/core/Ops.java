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
package compiled.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.internal.compiled.Spec;

/**
 * The operations of the core language: the whole table. Each has the kinds of its operands, the
 * kind of its result, and its meaning as a function of its operands. Where the function has no
 * result ({@link Def#undefined}), applying it is a {@link Fault}: the run ends as failed, there.
 * Nothing else is an operation: a program cannot compute what this table does not define.
 */
public final class Ops {

    private Ops() {}

    /** The kinds an operand or a result is declared with. {@code SAME}: the type of the first operand, without "or null". */
    public enum K { INT, DOUBLE, BOOL, CHAR, TEXT, ENUM, LIST, MAP, ANY, VALUE, ITEM, ITEM_OR_NULL, SAME, TEXT_OR_NULL, BOOL_OR_NULL }

    /** An operation applied where it has no result: {@code kind} says which way, {@code detail} the particulars. */
    public static final class Fault extends RuntimeException {
        public final String kind;
        public final String detail;

        Fault(String kind, String detail) {
            super(kind + (detail == null ? "" : ": " + detail), null, false, false);
            this.kind = kind;
            this.detail = detail;
        }
    }

    /** The kinds of fault: the complete list of ways an operation has no result (the specification's faults). */
    public static final String NULL = "null";
    public static final String ZERO = "zero-divisor";
    public static final String RANGE = "out-of-range";
    public static final String NOT_TEXT = "not-text";
    public static final String NOT_BOOL = "not-a-boolean";

    interface Fn {
        Object apply(Object[] a);
    }

    /** One operation. {@code nullsafe}: its operands may be null; any other operation is given none. */
    public record Def(String name, K[] params, K result, boolean nullsafe, String undefined, Fn fn) {}

    /**
     * The table: each operation of the specification ({@code spec.json}, which the compiler reads
     * too) with its operands, its result, whether its operands may be null and where it has no
     * result, as the specification gives them; and its meaning, written here.
     */
    public static final Map<String, Def> TABLE = table();

    private static void fn(Map<String, Fn> f, String name, Fn fn) {
        if (f.put(name, fn) != null) {
            throw new IllegalStateException("two meanings for " + name);
        }
    }

    private static K kind(String k) {
        return K.valueOf(k.endsWith("?") ? k.substring(0, k.length() - 1).toUpperCase() + "_OR_NULL" : k.toUpperCase());
    }

    private static Map<String, Def> table() {
        if (!List.of(NULL, ZERO, RANGE, NOT_TEXT, NOT_BOOL).equals(Spec.get().faults())) {
            throw new IllegalStateException("the model's faults are not the specification's: " + Spec.get().faults());
        }
        Map<String, Fn> meanings = meanings();
        Map<String, Def> t = new LinkedHashMap<>();
        for (Spec.Op op : Spec.get().ops().values()) {
            Fn fn = meanings.remove(op.name());
            if (fn == null) {
                throw new IllegalStateException("the specification has the operation " + op.name() + ", and the model gives it no meaning");
            }
            K[] params = op.params().stream().map(Ops::kind).toArray(K[]::new);
            t.put(op.name(), new Def(op.name(), params, kind(op.result()), op.nullsafe(), op.noResult(), fn));
        }
        if (!meanings.isEmpty()) {
            throw new IllegalStateException("the model gives a meaning to operations the specification does not have: " + meanings.keySet());
        }
        return java.util.Collections.unmodifiableMap(t);
    }

    /** What each operation means, as a function of its operands. */
    private static Map<String, Fn> meanings() {
        Map<String, Fn> f = new LinkedHashMap<>();

        // null: the two operations that read whether a value is there
        fn(f, "isnull", a -> a[0] == null);
        fn(f, "need", a -> {
            if (a[0] == null) {
                throw new Fault(NULL, a.length > 1 ? (String) a[1] : null);
            }
            return a[0];
        });

        // 32-bit integers: results wrap; division rounds toward zero
        fn(f, "int.add", a -> i(a[0]) + i(a[1]));
        fn(f, "int.sub", a -> i(a[0]) - i(a[1]));
        fn(f, "int.mul", a -> i(a[0]) * i(a[1]));
        fn(f, "int.div", a -> {
            if (i(a[1]) == 0) {
                throw new Fault(ZERO, null);
            }
            return i(a[0]) / i(a[1]);
        });
        fn(f, "int.rem", a -> {
            if (i(a[1]) == 0) {
                throw new Fault(ZERO, null);
            }
            return i(a[0]) % i(a[1]);
        });
        fn(f, "int.neg", a -> -i(a[0]));
        fn(f, "int.and", a -> i(a[0]) & i(a[1]));
        fn(f, "int.or", a -> i(a[0]) | i(a[1]));
        fn(f, "int.xor", a -> i(a[0]) ^ i(a[1]));
        fn(f, "int.shl", a -> i(a[0]) << i(a[1]));
        fn(f, "int.shr", a -> i(a[0]) >> i(a[1]));
        fn(f, "int.ushr", a -> i(a[0]) >>> i(a[1]));
        fn(f, "int.lt", a -> i(a[0]) < i(a[1]));
        fn(f, "int.le", a -> i(a[0]) <= i(a[1]));
        fn(f, "int.gt", a -> i(a[0]) > i(a[1]));
        fn(f, "int.ge", a -> i(a[0]) >= i(a[1]));
        fn(f, "int.toDouble", a -> (double) i(a[0]));

        // IEEE 754 binary64: every operation has a result
        fn(f, "double.add", a -> d(a[0]) + d(a[1]));
        fn(f, "double.sub", a -> d(a[0]) - d(a[1]));
        fn(f, "double.mul", a -> d(a[0]) * d(a[1]));
        fn(f, "double.div", a -> d(a[0]) / d(a[1]));
        fn(f, "double.rem", a -> d(a[0]) % d(a[1]));
        fn(f, "double.neg", a -> -d(a[0]));
        fn(f, "double.lt", a -> d(a[0]) < d(a[1]));
        fn(f, "double.le", a -> d(a[0]) <= d(a[1]));
        fn(f, "double.gt", a -> d(a[0]) > d(a[1]));
        fn(f, "double.ge", a -> d(a[0]) >= d(a[1]));
        fn(f, "double.eq", a -> d(a[0]) == d(a[1]));

        // booleans (the lazy "and" and "or" are a choice between values: Core.If)
        fn(f, "bool.not", a -> !z(a[0]));
        fn(f, "bool.and", a -> z(a[0]) & z(a[1]));
        fn(f, "bool.or", a -> z(a[0]) | z(a[1]));
        fn(f, "bool.xor", a -> z(a[0]) ^ z(a[1]));

        // equality, of two values of one scalar type: null is equal to null alone
        fn(f, "eq.int", a -> a[0] == null || a[1] == null ? a[0] == a[1] : i(a[0]) == i(a[1]));
        fn(f, "eq.bool", a -> a[0] == null || a[1] == null ? a[0] == a[1] : z(a[0]) == z(a[1]));
        fn(f, "eq.char", a -> same(a));
        fn(f, "eq.text", a -> same(a));
        fn(f, "eq.enum", a -> same(a));

        // text: a sequence of UTF-16 code units
        fn(f, "char.code", a -> (int) c(a[0]));
        fn(f, "text.isEmpty", a -> s(a[0]).isEmpty());
        fn(f, "text.length", a -> s(a[0]).length());
        fn(f, "text.startsWith", a -> s(a[0]).startsWith(s(a[1])));
        fn(f, "text.endsWith", a -> s(a[0]).endsWith(s(a[1])));
        fn(f, "text.contains", a -> s(a[0]).contains(s(a[1])));

        // enums: a value is the name of a constant
        fn(f, "enum.name", a -> a[0]);

        // lists and maps
        fn(f, "list.size", a -> ((List<?>) a[0]).size());
        fn(f, "list.isEmpty", a -> ((List<?>) a[0]).isEmpty());
        fn(f, "list.at", a -> {
            List<?> l = (List<?>) a[0];
            int at = i(a[1]);
            if (at < 0 || at >= l.size()) {
                throw new Fault(RANGE, "index " + at + ", size " + l.size());
            }
            return l.get(at);
        });
        fn(f, "map.get", a -> ((Map<?, ?>) a[0]).get(a[1]));

        // a value of any type, checked late
        fn(f, "as.text", a -> {
            if (a[0] != null && !(a[0] instanceof String)) {
                throw new Fault(NOT_TEXT, null);
            }
            return a[0];
        });
        fn(f, "as.bool", a -> {
            if (a[0] != null && !(a[0] instanceof Boolean)) {
                throw new Fault(NOT_BOOL, null);
            }
            return a[0];
        });
        return f;
    }

    private static boolean same(Object[] a) {
        return a[0] == null || a[1] == null ? a[0] == a[1] : String.valueOf(a[0]).equals(String.valueOf(a[1]));
    }

    // ------------------------------------------------------------------ how a JSON value is read as its type

    /** An int: a whole JSON number in range, however it was spelled ({@code 3}, {@code 3.0}). */
    static int i(Object v) {
        return ((Number) v).intValue();
    }

    static double d(Object v) {
        if (v instanceof String s) {
            return switch (s) {
                case "NaN" -> Double.NaN;
                case "Infinity" -> Double.POSITIVE_INFINITY;
                default -> Double.NEGATIVE_INFINITY;
            };
        }
        return ((Number) v).doubleValue();
    }

    static boolean z(Object v) {
        return (Boolean) v;
    }

    static char c(Object v) {
        return v instanceof Character ch ? ch : ((String) v).charAt(0);
    }

    static String s(Object v) {
        return (String) v;
    }

    /**
     * The text of a part: text, a char and an enum as they are; a whole number in decimal; a
     * boolean as {@code true} or {@code false}; null as {@code null}. No other value has a text.
     */
    public static String text(Object v) {
        if (v == null) {
            return "null";
        }
        if (v instanceof Double || v instanceof Float || v instanceof BigDecimal) {
            return new BigDecimal(v.toString()).toBigInteger().toString();
        }
        if (v instanceof Number || v instanceof String || v instanceof Boolean || v instanceof Character || v instanceof BigInteger) {
            return v.toString();
        }
        throw new IllegalStateException("no text for " + v.getClass().getSimpleName());
    }
}
