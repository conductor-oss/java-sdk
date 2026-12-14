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

/**
 * The operations of the core language: the whole table. Each has the kinds of its operands, the
 * kind of its result, and its meaning as a function of its operands. Where the function has no
 * result ({@link Def#undefined}), applying it is a {@link Fault}: the run ends as failed, there.
 * Nothing else is an operation: a program cannot compute what this table does not define.
 */
public final class Ops {

    private Ops() {}

    /** The kinds an operand or a result is declared with. {@code SAME}: the type of the first operand, without "or null". */
    public enum K { INT, DOUBLE, BOOL, CHAR, TEXT, ENUM, LIST, MAP, ANY, VALUE, ITEM, ITEM_OR_NULL, SAME, TEXT_OR_NULL, BOOL_OR_NULL, NAMES }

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

    /** The kinds of fault: the complete list of ways an operation has no result. */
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

    public static final Map<String, Def> TABLE = table();

    private static void def(Map<String, Def> t, String name, K[] params, K result, Fn fn) {
        t.put(name, new Def(name, params, result, false, null, fn));
    }

    private static void partial(Map<String, Def> t, String name, K[] params, K result, boolean nullsafe, String undefined, Fn fn) {
        t.put(name, new Def(name, params, result, nullsafe, undefined, fn));
    }

    private static K[] k(K... ks) {
        return ks;
    }

    private static Map<String, Def> table() {
        Map<String, Def> t = new LinkedHashMap<>();
        K[] ii = k(K.INT, K.INT);
        K[] dd = k(K.DOUBLE, K.DOUBLE);
        K[] bb = k(K.BOOL, K.BOOL);
        K[] tt = k(K.TEXT, K.TEXT);

        // null: the two operations that read whether a value is there
        partial(t, "isnull", k(K.VALUE), K.BOOL, true, null, a -> a[0] == null);
        partial(t, "need", k(K.VALUE), K.SAME, true, "the value is null", a -> {
            if (a[0] == null) {
                throw new Fault(NULL, a.length > 1 ? (String) a[1] : null);
            }
            return a[0];
        });

        // 32-bit integers: results wrap; division rounds toward zero
        def(t, "int.add", ii, K.INT, a -> i(a[0]) + i(a[1]));
        def(t, "int.sub", ii, K.INT, a -> i(a[0]) - i(a[1]));
        def(t, "int.mul", ii, K.INT, a -> i(a[0]) * i(a[1]));
        partial(t, "int.div", ii, K.INT, false, "the divisor is 0", a -> {
            if (i(a[1]) == 0) {
                throw new Fault(ZERO, null);
            }
            return i(a[0]) / i(a[1]);
        });
        partial(t, "int.rem", ii, K.INT, false, "the divisor is 0", a -> {
            if (i(a[1]) == 0) {
                throw new Fault(ZERO, null);
            }
            return i(a[0]) % i(a[1]);
        });
        def(t, "int.neg", k(K.INT), K.INT, a -> -i(a[0]));
        def(t, "int.and", ii, K.INT, a -> i(a[0]) & i(a[1]));
        def(t, "int.or", ii, K.INT, a -> i(a[0]) | i(a[1]));
        def(t, "int.xor", ii, K.INT, a -> i(a[0]) ^ i(a[1]));
        def(t, "int.shl", ii, K.INT, a -> i(a[0]) << i(a[1]));
        def(t, "int.shr", ii, K.INT, a -> i(a[0]) >> i(a[1]));
        def(t, "int.ushr", ii, K.INT, a -> i(a[0]) >>> i(a[1]));
        def(t, "int.lt", ii, K.BOOL, a -> i(a[0]) < i(a[1]));
        def(t, "int.le", ii, K.BOOL, a -> i(a[0]) <= i(a[1]));
        def(t, "int.gt", ii, K.BOOL, a -> i(a[0]) > i(a[1]));
        def(t, "int.ge", ii, K.BOOL, a -> i(a[0]) >= i(a[1]));
        def(t, "int.toDouble", k(K.INT), K.DOUBLE, a -> (double) i(a[0]));

        // IEEE 754 binary64: every operation has a result
        def(t, "double.add", dd, K.DOUBLE, a -> d(a[0]) + d(a[1]));
        def(t, "double.sub", dd, K.DOUBLE, a -> d(a[0]) - d(a[1]));
        def(t, "double.mul", dd, K.DOUBLE, a -> d(a[0]) * d(a[1]));
        def(t, "double.div", dd, K.DOUBLE, a -> d(a[0]) / d(a[1]));
        def(t, "double.rem", dd, K.DOUBLE, a -> d(a[0]) % d(a[1]));
        def(t, "double.neg", k(K.DOUBLE), K.DOUBLE, a -> -d(a[0]));
        def(t, "double.lt", dd, K.BOOL, a -> d(a[0]) < d(a[1]));
        def(t, "double.le", dd, K.BOOL, a -> d(a[0]) <= d(a[1]));
        def(t, "double.gt", dd, K.BOOL, a -> d(a[0]) > d(a[1]));
        def(t, "double.ge", dd, K.BOOL, a -> d(a[0]) >= d(a[1]));
        def(t, "double.eq", dd, K.BOOL, a -> d(a[0]) == d(a[1]));

        // booleans (the lazy "and" and "or" are a choice between values: Core.If)
        def(t, "bool.not", k(K.BOOL), K.BOOL, a -> !z(a[0]));
        def(t, "bool.and", bb, K.BOOL, a -> z(a[0]) & z(a[1]));
        def(t, "bool.or", bb, K.BOOL, a -> z(a[0]) | z(a[1]));
        def(t, "bool.xor", bb, K.BOOL, a -> z(a[0]) ^ z(a[1]));

        // equality, of two values of one scalar type: null is equal to null alone
        partial(t, "eq.int", ii, K.BOOL, true, null, a -> a[0] == null || a[1] == null ? a[0] == a[1] : i(a[0]) == i(a[1]));
        partial(t, "eq.bool", bb, K.BOOL, true, null, a -> a[0] == null || a[1] == null ? a[0] == a[1] : z(a[0]) == z(a[1]));
        partial(t, "eq.char", k(K.CHAR, K.CHAR), K.BOOL, true, null, a -> same(a));
        partial(t, "eq.text", tt, K.BOOL, true, null, a -> same(a));
        partial(t, "eq.enum", k(K.ENUM, K.ENUM), K.BOOL, true, null, a -> same(a));

        // text: a sequence of UTF-16 code units
        def(t, "char.code", k(K.CHAR), K.INT, a -> (int) c(a[0]));
        def(t, "text.isEmpty", k(K.TEXT), K.BOOL, a -> s(a[0]).isEmpty());
        def(t, "text.length", k(K.TEXT), K.INT, a -> s(a[0]).length());
        // the sum of unit[i] * 31^(length - 1 - i), kept to 32 bits
        def(t, "text.hash", k(K.TEXT), K.INT, a -> {
            int hash = 0;
            for (char unit : s(a[0]).toCharArray()) {
                hash = 31 * hash + unit;
            }
            return hash;
        });
        def(t, "text.startsWith", tt, K.BOOL, a -> s(a[0]).startsWith(s(a[1])));
        def(t, "text.endsWith", tt, K.BOOL, a -> s(a[0]).endsWith(s(a[1])));
        def(t, "text.contains", tt, K.BOOL, a -> s(a[0]).contains(s(a[1])));

        // enums: a value is the name of a constant
        def(t, "enum.name", k(K.ENUM), K.TEXT, a -> a[0]);
        def(t, "enum.ordinal", k(K.ENUM, K.NAMES), K.INT, a -> ((List<?>) a[1]).indexOf(a[0]));

        // lists and maps
        def(t, "list.size", k(K.LIST), K.INT, a -> ((List<?>) a[0]).size());
        def(t, "list.isEmpty", k(K.LIST), K.BOOL, a -> ((List<?>) a[0]).isEmpty());
        partial(t, "list.at", k(K.LIST, K.INT), K.ITEM, false, "the index is not below the list's size", a -> {
            List<?> l = (List<?>) a[0];
            int at = i(a[1]);
            if (at < 0 || at >= l.size()) {
                throw new Fault(RANGE, "index " + at + ", size " + l.size());
            }
            return l.get(at);
        });
        def(t, "map.get", k(K.MAP, K.TEXT), K.ITEM_OR_NULL, a -> ((Map<?, ?>) a[0]).get(a[1]));

        // a value of any type, checked late
        partial(t, "as.text", k(K.ANY), K.TEXT_OR_NULL, true, "the value is not text and not null", a -> {
            if (a[0] != null && !(a[0] instanceof String)) {
                throw new Fault(NOT_TEXT, null);
            }
            return a[0];
        });
        partial(t, "as.bool", k(K.ANY), K.BOOL_OR_NULL, true, "the value is not a boolean and not null", a -> {
            if (a[0] != null && !(a[0] instanceof Boolean)) {
                throw new Fault(NOT_BOOL, null);
            }
            return a[0];
        });
        return java.util.Collections.unmodifiableMap(t);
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
