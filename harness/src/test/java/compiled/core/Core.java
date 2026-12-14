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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The core language of a compiled workflow, as data: the structure of
 * {@code design/native-workflows/compiled-core.md}. It names no programming language and no
 * server: values are JSON, an expression is an operation on values, a step asks the world, and the
 * statements say in which order. {@link Check} holds the rules a program is valid by, {@link Run}
 * what a valid program means.
 */
public final class Core {

    private Core() {}

    // ------------------------------------------------------------------ types

    /** The type a value is declared with: what is checked where a value arrives from outside. */
    public sealed interface Type permits Scalar, EnumT, RecordT, ListT, MapT, AnyT, Opt, NullT {}

    public enum Scalar implements Type { TEXT, INT, LONG, DOUBLE, BOOL, CHAR }

    /** Text that is one of the names. */
    public record EnumT(String name, List<String> constants) implements Type {}

    /** An object with the fields the program declares for {@code name}: see {@link Program#records}. */
    public record RecordT(String name) implements Type {}

    public record ListT(Type item) implements Type {}

    /** An object: text keys, values of one type. */
    public record MapT(Type value) implements Type {}

    /** Any value, not checked: it is only passed on, tested for null, or checked later. */
    public enum AnyT implements Type { ANY }

    /** {@code of}, or null. */
    public record Opt(Type of) implements Type {}

    /** The type of the literal null. */
    public enum NullT implements Type { NULL }

    public static Type opt(Type t) {
        return t instanceof Opt || t == AnyT.ANY || t == NullT.NULL ? t : new Opt(t);
    }

    /** The type without "or null". */
    public static Type base(Type t) {
        return t instanceof Opt o ? o.of() : t;
    }

    public static boolean nullable(Type t) {
        return t instanceof Opt || t == AnyT.ANY || t == NullT.NULL;
    }

    // ------------------------------------------------------------------ expressions

    /** An expression: a value computed from other values, with no effect on anything. */
    public sealed interface E permits Const, Var, Field, Op, If, MakeRecord, MakeList, MakeMap, Text, Seq, RunId {}

    /** A constant: null, a Boolean, Integer, Long, Double, String, Character, or an enum's name (with its type). */
    public record Const(Object value, Type type) implements E {}

    public record Var(String name) implements E {}

    /** A field of a record that is not null. */
    public record Field(E of, String name) implements E {}

    /** An operation of {@link Ops}; {@code site} is where the program wrote it, for the reason of a fault. */
    public record Op(String op, List<E> args, String site) implements E {}

    /** One of two values, by a test: only the chosen one is evaluated. */
    public record If(E test, E then, E otherwise) implements E {}

    public record MakeRecord(String record, LinkedHashMap<String, E> fields) implements E {}

    public record MakeList(List<E> items) implements E {}

    public record MakeMap(LinkedHashMap<String, E> entries) implements E {}

    /** Text made of parts: each part written as {@link Ops#text} writes it. */
    public record Text(List<E> parts) implements E {}

    /** {@code first} evaluated for its fault alone, then {@code then}. */
    public record Seq(E first, E then) implements E {}

    /** The id of the run: fixed when the run starts. */
    public record RunId() implements E {}

    // ------------------------------------------------------------------ steps

    /** A request to the world, and the type its answer is checked against. */
    public sealed interface Call permits Task, Child, Start, Sleep, Ask {
        Type result();

        String site();
    }

    /**
     * A task: its name (text; a constant in all but a dynamic task), its input by key, and where in
     * the task's output the result is ({@code null}: the output itself).
     */
    public record Task(E name, LinkedHashMap<String, E> input, Type result, String resultKey, String site) implements Call {}

    /**
     * A step the server does itself, of a kind it knows ({@code http}, {@code llm}): its input by
     * key, and the path in the answer where the result is.
     */
    public record Ask(String kind, LinkedHashMap<String, E> input, Type result, List<String> resultPath, String site) implements Call {}

    /** Another workflow, run to its end: its output is the answer. */
    public record Child(String workflow, Integer version, E input, Type result, String resultKey, String site) implements Call {}

    /** Another workflow, started and not waited for. */
    public record Start(String workflow, Integer version, E input, String site) implements Call {
        @Override
        public Type result() {
            return NullT.NULL;
        }
    }

    /** A wait: the world answers when the time has passed. */
    public record Sleep(long millis, String site) implements Call {
        @Override
        public Type result() {
            return NullT.NULL;
        }
    }

    // ------------------------------------------------------------------ statements

    public sealed interface S permits Let, Set, Eval, Step, IfS, Switch, Fork, Many, Return, Fail {}

    /** A new variable; {@code value} null declares it with no value yet. */
    public record Let(String var, Type type, E value) implements S {}

    public record Set(String var, E value) implements S {}

    /** An expression evaluated for its fault alone. */
    public record Eval(E value) implements S {}

    /** A step; its checked answer is {@code var} (null: not kept), declared here when {@code declares}. */
    public record Step(String var, boolean declares, Call call) implements S {}

    public record IfS(E test, List<S> then, List<S> otherwise) implements S {}

    /** {@code otherwise} null: no case for other values, which go on after the switch. */
    public record Switch(E on, List<Case> cases, List<S> otherwise, String site) implements S {}

    public record Case(List<Object> labels, List<S> body) {}

    /** Branches at once; after all have ended, each one's result is its variable. */
    public record Fork(List<Branch> branches) implements S {}

    public record Branch(String var, Type type, List<S> body, E result) {}

    /**
     * One task per item of a list: at once ({@code atOnce}), or in turn. {@code var} is the list of
     * the tasks' results, in the items' order.
     */
    public record Many(String var, boolean declares, boolean atOnce, String item, E list, Task task, String site) implements S {}

    public record Return(E value) implements S {}

    /** Ends the run as failed: the reason is {@code kind: message}, or the message alone when kind is null. */
    public record Fail(String kind, E message) implements S {}

    // ------------------------------------------------------------------ program

    /**
     * A workflow. Its input is an object: one variable per key ({@code input}), or, when {@code
     * whole} names a variable, that variable is the whole input, of the one type in {@code input}.
     * The output is the returned value; one that is not an object is given under {@code result}
     * when {@code wrapped}.
     */
    public record Program(String name, LinkedHashMap<String, Type> input, String whole, Type output, boolean wrapped,
            Map<String, LinkedHashMap<String, Type>> records, List<S> body, String site) {}

    // ------------------------------------------------------------------ text form

    /** The program in the notation of the design note. */
    public static String print(Program p) {
        StringBuilder sb = new StringBuilder("workflow ").append(p.name()).append('(');
        boolean first = true;
        for (Map.Entry<String, Type> in : p.input().entrySet()) {
            sb.append(first ? "" : ", ").append(in.getKey()).append(": ").append(print(in.getValue()));
            first = false;
        }
        sb.append(") : ").append(p.output() == null ? "nothing" : print(p.output())).append(" {\n");
        print(sb, p.body(), "  ");
        return sb.append("}\n").toString();
    }

    public static String print(Type t) {
        return switch (t) {
            case Scalar s -> s.name().toLowerCase(java.util.Locale.ROOT);
            case EnumT e -> "enum " + e.name();
            case RecordT r -> r.name();
            case ListT l -> "list<" + print(l.item()) + ">";
            case MapT m -> "map<" + print(m.value()) + ">";
            case AnyT a -> "any";
            case Opt o -> print(o.of()) + "?";
            case NullT n -> "null";
        };
    }

    private static void print(StringBuilder sb, List<S> body, String ind) {
        for (S s : body) {
            switch (s) {
                case Let l -> sb.append(ind).append("let ").append(l.var()).append(l.type() == null ? "" : ": " + print(l.type()))
                        .append(l.value() == null ? "" : " = " + print(l.value())).append('\n');
                case Set x -> sb.append(ind).append(x.var()).append(" = ").append(print(x.value())).append('\n');
                case Eval e -> sb.append(ind).append(print(e.value())).append('\n');
                case Step st -> sb.append(ind).append(st.var() == null ? "" : st.var() + " = ").append(print(st.call())).append('\n');
                case IfS i -> {
                    sb.append(ind).append("if ").append(print(i.test())).append(" {\n");
                    print(sb, i.then(), ind + "  ");
                    if (!i.otherwise().isEmpty()) {
                        sb.append(ind).append("} else {\n");
                        print(sb, i.otherwise(), ind + "  ");
                    }
                    sb.append(ind).append("}\n");
                }
                case Switch w -> {
                    sb.append(ind).append("switch ").append(print(w.on())).append(" {\n");
                    for (Case c : w.cases()) {
                        sb.append(ind).append("  case ").append(c.labels().stream().map(Core::literal)
                                .collect(java.util.stream.Collectors.joining(", "))).append(" {\n");
                        print(sb, c.body(), ind + "    ");
                        sb.append(ind).append("  }\n");
                    }
                    if (w.otherwise() != null) {
                        sb.append(ind).append("  default {\n");
                        print(sb, w.otherwise(), ind + "    ");
                        sb.append(ind).append("  }\n");
                    }
                    sb.append(ind).append("}\n");
                }
                case Fork f -> {
                    sb.append(ind).append("fork {\n");
                    for (Branch b : f.branches()) {
                        sb.append(ind).append("  ").append(b.var()).append(" = branch {\n");
                        print(sb, b.body(), ind + "    ");
                        sb.append(ind).append("    ").append(print(b.result())).append('\n').append(ind).append("  }\n");
                    }
                    sb.append(ind).append("}\n");
                }
                case Many m -> sb.append(ind).append(m.var() == null ? "" : m.var() + " = ").append(m.atOnce() ? "all " : "each ")
                        .append(m.item()).append(" in ").append(print(m.list())).append(": ").append(print(m.task())).append('\n');
                case Return r -> sb.append(ind).append("return").append(r.value() == null ? "" : " " + print(r.value())).append('\n');
                case Fail f -> sb.append(ind).append("fail ").append(f.kind() == null ? "" : f.kind() + ": ")
                        .append(print(f.message())).append('\n');
            }
        }
    }

    private static String print(Call c) {
        return switch (c) {
            case Task t -> "task " + (t.name() instanceof Const k ? String.valueOf(k.value()) : "(" + print(t.name()) + ")")
                    + args(t.input()) + " : " + print(t.result());
            case Ask a -> a.kind() + args(a.input()) + " : " + print(a.result());
            case Child ch -> "child " + ch.workflow() + "(" + print(ch.input()) + ") : " + print(ch.result());
            case Start st -> "start " + st.workflow() + "(" + print(st.input()) + ")";
            case Sleep sl -> "sleep " + sl.millis() + "ms";
        };
    }

    private static String args(LinkedHashMap<String, E> input) {
        StringBuilder sb = new StringBuilder("(");
        input.forEach((k, v) -> sb.append(sb.length() > 1 ? ", " : "").append(k).append(": ").append(print(v)));
        return sb.append(')').toString();
    }

    public static String print(E e) {
        return switch (e) {
            case Const c -> literal(c.value());
            case Var v -> v.name();
            case Field f -> print(f.of()) + "." + f.name();
            case Op o -> o.op() + "(" + o.args().stream().map(Core::print).collect(java.util.stream.Collectors.joining(", ")) + ")";
            case If i -> "(" + print(i.test()) + " ? " + print(i.then()) + " : " + print(i.otherwise()) + ")";
            case MakeRecord r -> r.record() + braces(r.fields());
            case MakeList l -> "[" + l.items().stream().map(Core::print).collect(java.util.stream.Collectors.joining(", ")) + "]";
            case MakeMap m -> braces(m.entries());
            case Text t -> "text(" + t.parts().stream().map(Core::print).collect(java.util.stream.Collectors.joining(", ")) + ")";
            case Seq s -> "(" + print(s.first()) + "; " + print(s.then()) + ")";
            case RunId r -> "run.id";
        };
    }

    private static String braces(LinkedHashMap<String, E> fields) {
        StringBuilder sb = new StringBuilder("{");
        fields.forEach((k, v) -> sb.append(sb.length() > 1 ? ", " : "").append(k).append(": ").append(print(v)));
        return sb.append('}').toString();
    }

    static String literal(Object v) {
        if (v instanceof String s) {
            return '"' + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + '"';
        }
        if (v instanceof Character c) {
            return "'" + c + "'";
        }
        return String.valueOf(v);
    }
}
