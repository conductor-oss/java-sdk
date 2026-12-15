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
package compiled.fuzz;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

import compiled.fuzz.FuzzTypes.In;
import compiled.fuzz.FuzzTypes.Inner;
import compiled.fuzz.FuzzTypes.Kind;

/**
 * Writes random workflow programs: Java a developer could write, with task calls, decisions,
 * arithmetic, strings, nulls, early returns and throws, typed so that it compiles. Each program is
 * a class with the same body twice, as a native workflow and as a compiled one.
 */
final class Generator {

    enum T { INT, STR, BOOL, DBL, KIND, INNER }

    /**
     * Whether programs also use code outside the compiled language (String methods the server does
     * not have, doubles written into text, casts between number types...), which the compiler
     * refuses: {@code -Dfuzz.outside=true}. Off, every form is one the language has, so that most
     * programs compile and run; on, the round checks that what is refused is refused cleanly.
     */
    private static final boolean OUTSIDE = Boolean.getBoolean("fuzz.outside");

    private final Random r;
    private final int index;
    private final List<Map<String, T>> scopes = new ArrayList<>();
    private int next;
    private int calls;
    private boolean record;

    Generator(long seed, int index) {
        this.r = new Random(seed * 1_000_003L + index);
        this.index = index;
    }

    String className() {
        return "P" + index;
    }

    String nativeName() {
        return "fz" + index + "_native";
    }

    String compiledName() {
        return "fz" + index;
    }

    /** The program's source. */
    String program() {
        record = r.nextInt(4) == 0;
        scopes.add(new LinkedHashMap<>());
        StringBuilder body = new StringBuilder();
        int statements = 3 + r.nextInt(7);
        for (int k = 0; k < statements; k++) {
            statement(body, 2, "        ", true);
        }
        body.append("        return ").append(record ? recordResult() : stringResult()).append(";\n");
        String type = record ? "Out" : "String";
        String cls = className();
        return """
                package compiled.fuzz.gen;

                import java.util.*;
                import org.conductoross.conductor.sdk.Conductor;
                import org.conductoross.conductor.sdk.Workflow;
                import org.conductoross.conductor.sdk.WorkflowHandle;
                import compiled.fuzz.FuzzTypes.*;

                public class %1$s {
                    private final Tasks tasks;

                    public %1$s(Tasks tasks) {
                        this.tasks = tasks;
                    }

                    @Workflow(name = "%2$s")
                    public %4$s nativeRun(In in) {
                %5$s    }

                    @Workflow(name = "%3$s", compiled = true)
                    public %4$s compiledRun(In in) {
                %5$s    }

                    public static WorkflowHandle<?> startNative(Conductor c, In in) {
                        return c.start(%1$s::nativeRun, in);
                    }

                    public static WorkflowHandle<?> startCompiled(Conductor c, In in) {
                        return c.start(%1$s::compiledRun, in);
                    }

                    public static WorkflowHandle<?> attachNative(Conductor c, String id) {
                        return c.attach(%1$s::nativeRun, id);
                    }

                    public static WorkflowHandle<?> attachCompiled(Conductor c, String id) {
                        return c.attach(%1$s::compiledRun, id);
                    }
                }
                """.formatted(cls, nativeName(), compiledName(), type, body);
    }

    // ------------------------------------------------------------------ statements

    private void statement(StringBuilder out, int depth, String ind, boolean top) {
        int pick = r.nextInt(100);
        if (pick < 30 || scopes.get(scopes.size() - 1).size() < 2) {
            T type = randomType();
            String name = "v" + next++;
            out.append(ind).append(javaType(type)).append(' ').append(name).append(" = ").append(callOrExpr(type, 2)).append(";\n");
            scopes.get(scopes.size() - 1).put(name, type);
        } else if (pick < 42) {
            // a variable of an outer scope set again: arms that differ meet after the if
            List<String[]> vars = visible();
            String[] v = vars.get(r.nextInt(vars.size()));
            T type = T.valueOf(v[1]);
            out.append(ind).append(v[0]).append(" = ").append(callOrExpr(type, 2)).append(";\n");
        } else if (pick < 62 && depth > 0) {
            out.append(ind).append("if (").append(bool(2)).append(") {\n");
            block(out, depth - 1, ind + "    ", true);
            out.append(ind).append("}");
            if (r.nextBoolean()) {
                out.append(" else {\n");
                block(out, depth - 1, ind + "    ", false);
                out.append(ind).append("}");
            }
            out.append("\n");
        } else if (pick < 72 && depth > 0) {
            switchStatement(out, depth, ind);
        } else if (pick < 78) {
            T type = randomType();
            String name = "v" + next++;
            out.append(ind).append(javaType(type)).append(' ').append(name).append(" = ").append(switchExpression(type))
                    .append(";\n");
            scopes.get(scopes.size() - 1).put(name, type);
        } else if (pick < 88) {
            out.append(ind).append(call(randomType())).append(";\n");
        } else if (pick < 92) {
            out.append(ind).append("if (").append(bool(1)).append(") {\n");
            out.append(ind).append("    tasks.fail(\"failed on \" + ").append(str(1)).append(");\n");
            out.append(ind).append("}\n");
        } else {
            out.append(ind).append("if (").append(bool(1)).append(") {\n");
            out.append(ind).append("    throw new IllegalStateException(\"thrown: \" + ").append(str(1)).append(");\n");
            out.append(ind).append("}\n");
        }
    }

    /** A block of an if: may end in a return or a throw (never both arms, so the code after is reachable). */
    private void block(StringBuilder out, int depth, String ind, boolean mayEnd) {
        scopes.add(new LinkedHashMap<>());
        int n = 1 + r.nextInt(3);
        for (int k = 0; k < n; k++) {
            statement(out, depth, ind, false);
        }
        if (mayEnd && r.nextInt(4) == 0) {
            if (r.nextBoolean()) {
                out.append(ind).append("return ").append(resultExpr()).append(";\n");
            } else {
                out.append(ind).append("throw new IllegalArgumentException(\"early: \" + ").append(str(1)).append(");\n");
            }
        }
        scopes.remove(scopes.size() - 1);
    }

    private String resultExpr() {
        return record ? recordResult() : stringResult();
    }

    private void switchStatement(StringBuilder out, int depth, String ind) {
        int kind = r.nextInt(3);
        String subject;
        List<String> labels;
        if (kind == 0) {
            subject = str(1);
            labels = pickSome(List.of("\"Aa\"", "\"BB\"", "\"\"", "\"x\"", "\"NULL\"", "\"A!\"", "\"red\""));
        } else if (kind == 1) {
            subject = integer(1);
            labels = pickSome(List.of("0", "1", "2", "-1", "7", "100"));
        } else {
            subject = kind(1);
            labels = pickSome(List.of("RED", "GREEN", "BLUE"));
        }
        out.append(ind).append("switch (").append(subject).append(") {\n");
        for (String label : labels) {
            out.append(ind).append("    case ").append(label).append(" -> {\n");
            block(out, depth - 1, ind + "        ", true);
            out.append(ind).append("    }\n");
        }
        if (r.nextBoolean() || kind != 2) {
            out.append(ind).append("    default -> {\n");
            block(out, depth - 1, ind + "        ", false);
            out.append(ind).append("    }\n");
        }
        out.append(ind).append("}\n");
    }

    private String switchExpression(T type) {
        int kind = r.nextInt(3);
        StringBuilder s = new StringBuilder("switch (");
        List<String> labels;
        if (kind == 0) {
            s.append(str(1));
            labels = pickSome(List.of("\"Aa\"", "\"BB\"", "\"\"", "\"x\"", "\"NULL\""));
        } else if (kind == 1) {
            s.append(integer(1));
            labels = pickSome(List.of("0", "1", "2", "-1", "7"));
        } else {
            s.append(kind(1));
            labels = pickSome(List.of("RED", "GREEN", "BLUE"));
        }
        s.append(") { ");
        for (String label : labels) {
            s.append("case ").append(label).append(" -> ").append(callOrExpr(type, 1)).append("; ");
        }
        s.append("default -> ").append(callOrExpr(type, 1)).append("; }");
        return s.toString();
    }

    private List<String> pickSome(List<String> all) {
        List<String> copy = new ArrayList<>(all);
        java.util.Collections.shuffle(copy, r);
        return copy.subList(0, 1 + r.nextInt(Math.min(3, copy.size())));
    }

    // ------------------------------------------------------------------ results

    private String stringResult() {
        StringBuilder s = new StringBuilder("\"r\"");
        for (String[] v : visible()) {
            if (!OUTSIDE && (T.valueOf(v[1]) == T.DBL || T.valueOf(v[1]) == T.INNER)) {
                continue; // a double's text and a record's toString are Java's own
            }
            if (r.nextInt(3) > 0) {
                s.append(" + \"|\" + ").append(v[0]);
            }
        }
        return s.toString();
    }

    private String recordResult() {
        return "new Out(" + str(1) + ", " + integer(1) + ", " + bool(1) + ", " + kind(1) + ", " + dbl(1) + ")";
    }

    // ------------------------------------------------------------------ expressions

    private String callOrExpr(T type, int depth) {
        return r.nextInt(3) == 0 ? call(type) : expr(type, depth);
    }

    private String call(T type) {
        calls++;
        return switch (type) {
            case STR -> switch (r.nextInt(3)) {
                case 0 -> "tasks.up(" + str(1) + ")";
                case 1 -> "tasks.pair(" + str(1) + ", " + str(1) + ")";
                default -> "tasks.note(" + any(1) + ")";
            };
            case INT -> r.nextBoolean() ? "tasks.len(" + str(1) + ")" : "tasks.add(" + integer(1) + ", " + integer(1) + ")";
            case BOOL -> "tasks.flag(" + str(1) + ")";
            case DBL -> r.nextBoolean() ? "tasks.half(" + integer(1) + ")" : "tasks.dbl(" + dbl(1) + ")";
            case KIND -> "tasks.kind(" + str(1) + ")";
            case INNER -> "tasks.inner(" + str(1) + ", " + integer(1) + ")";
        };
    }

    private String expr(T type, int depth) {
        return switch (type) {
            case INT -> integer(depth);
            case STR -> str(depth);
            case BOOL -> bool(depth);
            case DBL -> dbl(depth);
            case KIND -> kind(depth);
            case INNER -> inner(depth);
        };
    }

    private String any(int depth) {
        return expr(randomType(), depth);
    }

    /** A value whose text the server writes as Java does: not a double, not a record. */
    private String textSafe(int depth) {
        if (OUTSIDE) {
            return any(depth);
        }
        T type = randomType();
        return expr(type == T.DBL || type == T.INNER ? T.STR : type, depth);
    }

    private String var(T type) {
        List<String> names = new ArrayList<>();
        for (String[] v : visible()) {
            if (T.valueOf(v[1]) == type) {
                names.add(v[0]);
            }
        }
        return names.isEmpty() ? null : names.get(r.nextInt(names.size()));
    }

    private String integer(int depth) {
        String v = var(T.INT);
        int pick = r.nextInt(depth > 0 ? 18 : 4);
        if (!OUTSIDE && (pick == 10 || pick == 12 || pick == 13 || pick == 15 || pick == 16)) {
            pick = r.nextInt(4); // Math, parseInt, a cast from double, Map.getOrDefault
        }
        switch (pick) {
            case 0:
                return pick(new String[] {"0", "1", "2", "3", "7", "10", "100", "(-1)", "Integer.MAX_VALUE", "Integer.MIN_VALUE"});
            case 1:
                return r.nextBoolean() ? "in.i()" : "in.j()";
            case 2:
            case 3:
                return v != null ? v : "in.i()";
            case 4:
            case 5:
            case 6:
                return "(" + integer(depth - 1) + " " + pick(new String[] {"+", "-", "*", "/", "%", "+", "-"}) + " "
                        + integer(depth - 1) + ")";
            case 7:
                return "(-" + integer(depth - 1) + ")";
            case 8:
                return str(depth - 1) + ".length()";
            case 9:
                return "(" + bool(depth - 1) + " ? " + integer(depth - 1) + " : " + integer(depth - 1) + ")";
            case 10:
                return "Math.max(" + integer(depth - 1) + ", " + integer(depth - 1) + ")";
            case 11:
                return "in.inner().score()";
            case 12:
                return "Integer.parseInt(" + str(depth - 1) + ")";
            case 13:
                return "(int) " + dbl(0);
            case 14:
                return "in.xs().size()";
            case 15:
                return "Math.abs(" + integer(depth - 1) + ")";
            case 16:
                return "in.m().getOrDefault(\"a\", 0)";
            default:
                return kind(depth - 1) + ".name().length()";
        }
    }

    private String str(int depth) {
        String v = var(T.STR);
        int pick = r.nextInt(depth > 0 ? 20 : 4);
        if (!OUTSIDE && (pick == 9 || pick == 12 || pick >= 17)) {
            pick = r.nextInt(4); // String's other methods, String.join, Objects.toString, a record's toString
        }
        switch (pick) {
            case 0:
                return pick(new String[] {"\"\"", "\"Aa\"", "\"BB\"", "\"x\"", "\"${workflow.input.s}\"", "\"a\\\"b\"",
                    "\"back\\\\slash\"", "\"é世\"", "\"null\"", "\"true\"", "\"12\"", "\" pad \"", "\"$${x}\"", "\"red\""});
            case 1:
                return r.nextBoolean() ? "in.s()" : "in.t()";
            case 2:
            case 3:
                return v != null ? v : "in.s()";
            case 4:
            case 5:
            case 6:
            case 7:
                return "(" + str(depth - 1) + " + " + textSafe(depth - 1) + ")";
            case 8:
                return "(" + textSafe(depth - 1) + " + " + str(depth - 1) + ")";
            case 9:
                return str(depth - 1) + pick(new String[] {".trim()", ".toUpperCase()", ".toLowerCase()", ".substring(1)",
                    ".strip()", ".repeat(2)", ".intern()"});
            case 10:
                return "String.valueOf(" + textSafe(depth - 1) + ")";
            case 11:
                return kind(depth - 1) + ".name()";
            case 12:
                return "String.join(\"-\", in.xs())";
            case 13:
                return "in.xs().get(" + (OUTSIDE ? integer(0) : pick(new String[] {"0", "1", "2"})) + ")";
            case 14:
                return "(" + bool(depth - 1) + " ? " + str(depth - 1) + " : " + str(depth - 1) + ")";
            case 15:
                return "in.inner().name()";
            case 16:
                return "(\"\" + in.big())";
            case 17:
                return "Objects.toString(" + str(depth - 1) + ", \"none\")";
            case 18:
                return "(\"c\" + " + str(depth - 1) + ".charAt(0))";
            default:
                return "(\"\" + " + inner(depth - 1) + ")";
        }
    }

    private String bool(int depth) {
        String v = var(T.BOOL);
        int pick = r.nextInt(depth > 0 ? 22 : 3);
        if (!OUTSIDE && (pick == 10 || pick >= 20)) {
            pick = pick == 10 ? 6 : r.nextInt(3); // == on text is identity; a long compared; Boolean.parseBoolean
        }
        switch (pick) {
            case 0:
                return r.nextBoolean() ? "true" : "false";
            case 1:
                return "in.b()";
            case 2:
                return v != null ? v : "in.b()";
            case 3:
            case 4:
            case 5:
                return "(" + integer(depth - 1) + " " + pick(new String[] {"<", "<=", ">", ">=", "==", "!="}) + " "
                        + integer(depth - 1) + ")";
            case 6:
                return str(depth - 1) + ".equals(" + str(depth - 1) + ")";
            case 7:
                return pick(new String[] {"\"Aa\"", "\"x\"", "\"\""}) + ".equals(" + str(depth - 1) + ")";
            case 8:
                return str(depth - 1) + ".isEmpty()";
            case 9:
                return str(depth - 1) + pick(new String[] {".startsWith(", ".endsWith(", ".contains("}) + str(depth - 1) + ")";
            case 10:
                return "(" + str(depth - 1) + " == " + str(depth - 1) + ")";
            case 11:
                return "(" + kind(depth - 1) + " == Kind." + pick(new String[] {"RED", "GREEN", "BLUE"}) + ")";
            case 12:
                return "(" + kind(depth - 1) + " != null)";
            case 13:
                return "(" + str(depth - 1) + " == null)";
            case 14:
                return "!" + bool(depth - 1);
            case 15:
            case 16:
                return "(" + bool(depth - 1) + (r.nextBoolean() ? " && " : " || ") + bool(depth - 1) + ")";
            case 17:
                return "(" + computed(depth - 1) + pick(new String[] {" < ", " > ", " == "}) + computed(depth - 1) + ")";
            case 18:
                return "Objects.equals(" + textSafe(depth - 1) + ", " + textSafe(depth - 1) + ")";
            case 19:
                return "(in.inner() == null)";
            case 20:
                return "(in.big() > " + pick(new String[] {"0L", "5L", "9007199254740992L"}) + ")";
            default:
                return "Boolean.parseBoolean(" + str(depth - 1) + ")";
        }
    }

    /** A double for a comparison: there, and only there, a compiled workflow may compute one. */
    private String computed(int depth) {
        if (OUTSIDE || depth <= 0) {
            return dbl(depth);
        }
        return switch (r.nextInt(6)) {
            case 0, 1 -> "(" + computed(depth - 1) + " " + pick(new String[] {"+", "-", "*", "/"}) + " " + computed(depth - 1) + ")";
            case 2 -> "(" + integer(depth - 1) + " / 2.0)";
            case 3 -> "(-" + dbl(depth - 1) + ")";
            default -> dbl(depth);
        };
    }

    private String dbl(int depth) {
        String v = var(T.DBL);
        int pick = r.nextInt(depth > 0 ? 9 : 3);
        if (!OUTSIDE && pick >= 3 && pick <= 7) {
            pick = r.nextInt(3); // a double the workflow computes is passed on nowhere: only compared
        }
        switch (pick) {
            case 0:
                return pick(new String[] {"0.5", "1.5", "2.0", "(-0.0)", "1e10", "0.1", "3.0"});
            case 1:
                return "in.d()";
            case 2:
                return v != null ? v : "in.d()";
            case 3:
            case 4:
                return "(" + dbl(depth - 1) + " " + pick(new String[] {"+", "-", "*", "/"}) + " " + dbl(depth - 1) + ")";
            case 5:
                return "(double) " + integer(depth - 1);
            case 6:
                return "(" + integer(depth - 1) + " / 2.0)";
            case 7:
                return "Math.floor(" + dbl(depth - 1) + ")";
            default:
                return "(" + bool(depth - 1) + " ? " + dbl(depth - 1) + " : " + dbl(depth - 1) + ")";
        }
    }

    private String kind(int depth) {
        String v = var(T.KIND);
        int pick = r.nextInt(depth > 0 ? 6 : 3);
        if (!OUTSIDE && pick >= 4) {
            pick = r.nextInt(3); // Kind.valueOf and Kind.values()
        }
        switch (pick) {
            case 0:
                return "Kind." + pick(new String[] {"RED", "GREEN", "BLUE"});
            case 1:
                return "in.k()";
            case 2:
                return v != null ? v : "in.k()";
            case 3:
                return "(" + bool(depth - 1) + " ? Kind.RED : " + kind(depth - 1) + ")";
            case 4:
                return "Kind.valueOf(" + str(depth - 1) + ")";
            default:
                return "Kind.values()[Math.floorMod(" + integer(depth - 1) + ", 3)]";
        }
    }

    private String inner(int depth) {
        String v = var(T.INNER);
        int pick = r.nextInt(depth > 0 ? 4 : 2);
        switch (pick) {
            case 0:
                return "in.inner()";
            case 1:
                return v != null ? v : "in.inner()";
            default:
                return "new Inner(" + str(depth - 1) + ", " + (r.nextBoolean() ? "null" : integer(depth - 1)) + ")";
        }
    }

    private String pick(String[] options) {
        return options[r.nextInt(options.length)];
    }

    private T randomType() {
        int p = r.nextInt(20);
        return p < 7 ? T.STR : p < 12 ? T.INT : p < 15 ? T.BOOL : p < 17 ? T.DBL : p < 19 ? T.KIND : T.INNER;
    }

    private static String javaType(T type) {
        return switch (type) {
            case INT -> "int";
            case STR -> "String";
            case BOOL -> "boolean";
            case DBL -> "double";
            case KIND -> "Kind";
            case INNER -> "Inner";
        };
    }

    private List<String[]> visible() {
        List<String[]> out = new ArrayList<>();
        for (Map<String, T> scope : scopes) {
            scope.forEach((k, v) -> out.add(new String[] {k, v.name()}));
        }
        return out;
    }

    int calls() {
        return calls;
    }

    // ------------------------------------------------------------------ inputs

    private static final String[] STRINGS = {null, "", "Aa", "BB", "x", "12", "-3", " pad ", "${workflow.input.t}",
        "é世", "true", "RED", "GREEN", "a\"b\\c", "null", "NULL", "0", "A!"};

    /** Inputs for a program: typed, as the SDK's client sends them. */
    static List<In> inputs(long seed, int index, int count) {
        Random r = new Random(seed * 7_919L + index);
        List<In> out = new ArrayList<>();
        for (int k = 0; k < count; k++) {
            int[] ints = {0, 1, 2, 3, -1, 7, 100, Integer.MAX_VALUE, Integer.MIN_VALUE, 12};
            double[] doubles = {0.0, 1.5, 0.1, 2.0, -0.0, 1e10, 30.0, 0.30000000000000004};
            Long[] longs = {null, 1L, 9007199254740993L, Long.MAX_VALUE, -5L};
            Inner[] inners = {null, new Inner(null, null), new Inner("n", 5), new Inner("", null), new Inner("Aa", 0)};
            List<List<String>> lists = Arrays.asList(null, List.of(), List.of("a"), Arrays.asList("a", null, "BB"));
            List<Map<String, Integer>> maps = Arrays.asList(null, Map.of(), Map.of("a", 4));
            Kind[] kinds = {null, Kind.RED, Kind.GREEN, Kind.BLUE};
            out.add(new In(STRINGS[r.nextInt(STRINGS.length)], STRINGS[r.nextInt(STRINGS.length)], ints[r.nextInt(ints.length)],
                    ints[r.nextInt(ints.length)], doubles[r.nextInt(doubles.length)], r.nextBoolean(),
                    kinds[r.nextInt(kinds.length)], inners[r.nextInt(inners.length)], longs[r.nextInt(longs.length)],
                    lists.get(r.nextInt(lists.size())), maps.get(r.nextInt(maps.size()))));
        }
        return out;
    }

    /** Inputs as another client may send them: wrong types, missing fields, values Java would refuse. */
    static List<Map<String, Object>> rawInputs(long seed, int index, int count) {
        Random r = new Random(seed * 104_729L + index);
        Object[][] choices = {
            {"s", null, "x", 5, true, "Aa", Map.of("a", 1)},
            {"t", "BB", 12, "", 1.5},
            {"i", 3, "3", 1.9, "x", true, null, 2147483648L},
            {"j", 0, "-1", 7.0},
            {"d", 1.5, "2.5", 3, "x", null},
            {"b", true, "true", 1, "yes", 0, null},
            {"k", "RED", "PURPLE", "red", 1, null},
            {"inner", Map.of("name", "q"), Map.of("score", "7"), Map.of("score", 1.9), "x", null},
            {"big", 9007199254740993L, "12", 1.5, null},
            {"xs", List.of("a"), "a", List.of(1, 2), null},
        };
        List<Map<String, Object>> out = new ArrayList<>();
        for (int k = 0; k < count; k++) {
            Map<String, Object> m = new HashMap<>();
            for (Object[] c : choices) {
                if (r.nextInt(4) == 0) {
                    continue; // missing
                }
                m.put((String) c[0], c[1 + r.nextInt(c.length - 1)]);
            }
            out.add(m);
        }
        return out;
    }
}
