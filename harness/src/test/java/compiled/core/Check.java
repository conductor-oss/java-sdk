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

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import compiled.core.Core.AnyT;
import compiled.core.Core.E;
import compiled.core.Core.EnumT;
import compiled.core.Core.ListT;
import compiled.core.Core.MapT;
import compiled.core.Core.NullT;
import compiled.core.Core.Opt;
import compiled.core.Core.Program;
import compiled.core.Core.RecordT;
import compiled.core.Core.S;
import compiled.core.Core.Scalar;
import compiled.core.Core.Type;

/**
 * The rules a program of the core language is valid by. A valid program applies every operation
 * to operands it is defined on, reads a variable only after it has a value, and lets no branch
 * change what another reads: with that, what a run does is a function of its input and of the
 * answers to its steps (the specification, docs/compiled-workflows-spec.md, gives the argument).
 */
public final class Check {

    /** A program that is not valid: the rule it breaks, and where. */
    public static final class Invalid extends RuntimeException {
        public final String rule;

        Invalid(String rule, String message) {
            super(rule + ": " + message);
            this.rule = rule;
        }
    }

    private final Program program;
    private final Map<String, Type> vars = new HashMap<>();
    private Set<String> assigned = new HashSet<>();
    /** Variables of the code around a branch: a branch reads them and does not set them. */
    private Set<String> outer = Set.of();
    private boolean inBranch;

    private Check(Program program) {
        this.program = program;
    }

    /** Checks the program: returns normally when it is valid. */
    public static void valid(Program p) {
        Check c = new Check(p);
        if (p.whole() != null) {
            c.declare(p.whole(), p.input().values().iterator().next(), true);
        } else {
            p.input().forEach((name, type) -> c.declare(name, type, true));
        }
        boolean ends = c.block(p.body());
        if (!ends && p.output() != null) {
            throw new Invalid("return", "the workflow can reach its end without a value to return");
        }
    }

    private void declare(String name, Type type, boolean hasValue) {
        if (vars.containsKey(name)) {
            throw new Invalid("variables", name + " is declared twice");
        }
        vars.put(name, type);
        if (hasValue) {
            assigned.add(name);
        }
    }

    // ------------------------------------------------------------------ statements

    /** Checks the statements in order; whether they always end the run (or the branch). */
    private boolean block(List<S> body) {
        boolean ended = false;
        for (S s : body) {
            if (ended) {
                throw new Invalid("order", "a statement after the run has ended");
            }
            ended = statement(s);
        }
        return ended;
    }

    private boolean statement(S s) {
        switch (s) {
            case Core.Let l -> {
                // a variable with no declared type has the type of its first value
                Type given = l.value() == null ? null : type(l.value());
                Type declared = l.type() != null ? l.type() : given;
                if (declared == null) {
                    throw new Invalid("variables", l.var() + " is declared with no type and no value");
                }
                if (given != null) {
                    assign(given, declared, l.var());
                }
                declare(l.var(), declared, given != null);
            }
            case Core.Set x -> {
                Type declared = declared(x.var());
                if (outer.contains(x.var())) {
                    throw new Invalid("branches", "a branch sets " + x.var() + ", a variable of the code around it");
                }
                assign(type(x.value()), declared, x.var());
                assigned.add(x.var());
            }
            case Core.Eval e -> type(e.value());
            case Core.Step st -> {
                call(st.call());
                bind(st.var(), st.declares(), st.call().result());
            }
            case Core.IfS i -> {
                expect(type(i.test()), Scalar.BOOL, "the test of an if");
                return arms(List.of(i.then(), i.otherwise()), true);
            }
            case Core.Switch w -> {
                Type on = type(w.on());
                Type b = Core.base(on);
                if (Core.nullable(on) || !(b == Scalar.INT || b == Scalar.CHAR || b == Scalar.TEXT || b == Scalar.BOOL || b instanceof EnumT)) {
                    throw new Invalid("operations", "a switch on " + Core.print(on) + ": it decides on an int, a char, text, a boolean or an enum, not null");
                }
                Set<Object> seen = new HashSet<>();
                List<List<S>> bodies = new java.util.ArrayList<>();
                for (Core.Case c : w.cases()) {
                    for (Object label : c.labels()) {
                        if (!seen.add(label)) {
                            throw new Invalid("order", "the case " + label + " is written twice");
                        }
                        if (b instanceof EnumT en && !en.constants().contains(label)) {
                            throw new Invalid("operations", label + " is not a constant of " + en.name());
                        }
                    }
                    bodies.add(c.body());
                }
                if (w.otherwise() != null) {
                    bodies.add(w.otherwise());
                }
                return arms(bodies, w.otherwise() != null);
            }
            case Core.Fork f -> {
                Set<String> before = new HashSet<>(vars.keySet());
                Map<String, Type> results = new LinkedHashMap<>();
                for (Core.Branch br : f.branches()) {
                    Set<String> keptOuter = outer;
                    Set<String> keptAssigned = new HashSet<>(assigned);
                    boolean keptIn = inBranch;
                    outer = before;
                    inBranch = true;
                    if (block(br.body())) {
                        throw new Invalid("branches", "a branch that always ends the run has no result to join");
                    }
                    assign(type(br.result()), br.type(), br.var());
                    // what a branch declared is its own: no other branch, and no code after, reads it
                    vars.keySet().retainAll(before);
                    assigned = keptAssigned;
                    outer = keptOuter;
                    inBranch = keptIn;
                    results.put(br.var(), br.type());
                }
                results.forEach((name, type) -> declare(name, type, true));
            }
            case Core.Many m -> {
                Type list = type(m.list());
                if (!(list instanceof ListT lt)) {
                    throw new Invalid("operations", "each and all go over a list that is not null, not " + Core.print(list));
                }
                declare(m.item(), lt.item(), true);
                call(m.task());
                vars.remove(m.item());
                assigned.remove(m.item());
                bind(m.var(), m.declares(), new ListT(m.task().result()));
            }
            case Core.Return r -> {
                if (inBranch) {
                    throw new Invalid("branches", "a branch returns from the workflow");
                }
                if (r.value() != null) {
                    assign(type(r.value()), program.output() == null ? AnyT.ANY : program.output(), "the output");
                }
                return true;
            }
            case Core.Fail f -> {
                Type t = Core.base(type(f.message()));
                if (t != Scalar.TEXT && t != NullT.NULL) {
                    throw new Invalid("operations", "the reason of a failure is text, not " + Core.print(t));
                }
                return true;
            }
        }
        return false;
    }

    /** Arms of a decision: a variable has a value after it when every arm that goes on gave it one. */
    private boolean arms(List<List<S>> bodies, boolean exhaustive) {
        Set<String> before = new HashSet<>(assigned);
        Set<String> declaredBefore = new HashSet<>(vars.keySet());
        Set<String> after = null;
        boolean allEnd = exhaustive;
        for (List<S> body : bodies) {
            assigned = new HashSet<>(before);
            boolean ends = block(body);
            vars.keySet().retainAll(declaredBefore);
            assigned.retainAll(declaredBefore);
            if (!ends) {
                allEnd = false;
                if (after == null) {
                    after = assigned;
                } else {
                    after.retainAll(assigned);
                }
            }
        }
        if (!exhaustive) {
            if (after == null) {
                after = before;
            } else {
                after.retainAll(before);
            }
        }
        assigned = after == null ? before : after;
        return allEnd;
    }

    private void bind(String var, boolean declares, Type type) {
        if (var == null) {
            return;
        }
        if (declares) {
            declare(var, type, true);
        } else {
            if (outer.contains(var)) {
                throw new Invalid("branches", "a branch sets " + var + ", a variable of the code around it");
            }
            assign(type, declared(var), var);
            assigned.add(var);
        }
    }

    private Type declared(String var) {
        Type t = vars.get(var);
        if (t == null) {
            throw new Invalid("variables", var + " is not declared");
        }
        return t;
    }

    private void call(Core.Call c) {
        switch (c) {
            case Core.Task t -> {
                expect(type(t.name()), Scalar.TEXT, "the name of a task");
                t.input().values().forEach(this::value);
            }
            case Core.Ask a -> a.input().values().forEach(this::value);
            case Core.Child ch -> value(ch.input());
            case Core.Start st -> value(st.input());
            case Core.Sleep sl -> {
                if (sl.millis() < 0) {
                    throw new Invalid("operations", "a wait of less than no time");
                }
            }
        }
    }

    /** A value handed to the world: any value of the language is one. */
    private void value(E e) {
        type(e);
    }

    // ------------------------------------------------------------------ expressions

    Type type(E e) {
        return switch (e) {
            case Core.Const c -> c.type();
            case Core.Var v -> {
                Type t = declared(v.name());
                if (!assigned.contains(v.name())) {
                    throw new Invalid("variables", v.name() + " is read where it may have no value");
                }
                yield t;
            }
            case Core.Field f -> {
                Type of = type(f.of());
                if (!(of instanceof RecordT r)) {
                    throw new Invalid("operations", "." + f.name() + " is read of " + Core.print(of) + ": a field is read of a record that is not null");
                }
                Type field = fields(r).get(f.name());
                if (field == null) {
                    throw new Invalid("operations", r.name() + " has no field " + f.name());
                }
                yield field;
            }
            case Core.Op o -> op(o);
            case Core.If i -> {
                expect(type(i.test()), Scalar.BOOL, "the test of a choice");
                yield join(type(i.then()), type(i.otherwise()));
            }
            case Core.MakeRecord r -> {
                LinkedHashMap<String, Type> fields = fields(new RecordT(r.record()));
                if (!fields.keySet().equals(r.fields().keySet())) {
                    throw new Invalid("operations", r.record() + " is made with fields " + r.fields().keySet() + ", not " + fields.keySet());
                }
                r.fields().forEach((name, value) -> assign(type(value), fields.get(name), r.record() + "." + name));
                yield new RecordT(r.record());
            }
            case Core.MakeList l -> {
                Type item = null;
                for (E x : l.items()) {
                    Type t = type(x);
                    item = item == null ? t : joinOrAny(item, t);
                }
                yield new ListT(item == null ? NullT.NULL : item);
            }
            case Core.MakeMap m -> {
                Type value = null;
                for (E x : m.entries().values()) {
                    Type t = type(x);
                    value = value == null ? t : joinOrAny(value, t);
                }
                yield new MapT(value == null ? NullT.NULL : value);
            }
            case Core.Text t -> {
                for (E part : t.parts()) {
                    Type p = Core.base(type(part));
                    if (!(p == Scalar.TEXT || p == Scalar.INT || p == Scalar.LONG || p == Scalar.BOOL || p == Scalar.CHAR
                            || p instanceof EnumT || p == NullT.NULL)) {
                        throw new Invalid("operations", "text is made of text, whole numbers, booleans, chars and enums: "
                                + Core.print(p) + " has no one way to be written");
                    }
                }
                yield Scalar.TEXT;
            }
            case Core.Seq s -> {
                type(s.first());
                yield type(s.then());
            }
            case Core.RunId r -> Scalar.TEXT;
        };
    }

    private Type op(Core.Op o) {
        Ops.Def def = Ops.TABLE.get(o.op());
        if (def == null) {
            throw new Invalid("operations", o.op() + " is not an operation of the language");
        }
        int given = o.args().size();
        boolean message = o.op().equals("need") && given == 2;
        if (given != def.params().length && !message) {
            throw new Invalid("operations", o.op() + " takes " + def.params().length + " operands");
        }
        Type[] types = new Type[given];
        for (int n = 0; n < given; n++) {
            types[n] = n < def.params().length && def.params()[n] == Ops.K.NAMES ? NullT.NULL : type(o.args().get(n));
        }
        for (int n = 0; n < def.params().length; n++) {
            Ops.K k = def.params()[n];
            Type t = types[n];
            if (k == Ops.K.NAMES || k == Ops.K.VALUE) {
                continue;
            }
            if (Core.nullable(t) && t != AnyT.ANY && !def.nullsafe()) {
                throw new Invalid("operations", o.op() + " is given " + Core.print(t) + ", which may be null: it has a result only for a value");
            }
            Type b = Core.base(t);
            boolean fits = b == NullT.NULL || switch (k) {
                case INT -> b == Scalar.INT;
                case DOUBLE -> b == Scalar.DOUBLE;
                case BOOL -> b == Scalar.BOOL;
                case CHAR -> b == Scalar.CHAR;
                case TEXT -> b == Scalar.TEXT;
                case ENUM -> b instanceof EnumT;
                case LIST -> b instanceof ListT;
                case MAP -> b instanceof MapT;
                case ANY -> b == AnyT.ANY;
                default -> true;
            };
            if (!fits) {
                throw new Invalid("operations", o.op() + " is given " + Core.print(t) + " as its operand " + (n + 1));
            }
        }
        if (o.op().equals("eq.enum") && types[0] instanceof Type a && types[1] instanceof Type b2
                && Core.base(a) instanceof EnumT ea && Core.base(b2) instanceof EnumT eb && !ea.equals(eb)) {
            throw new Invalid("operations", "eq.enum compares two values of one enum, not " + ea.name() + " and " + eb.name());
        }
        if (o.op().equals("map.get") && !(o.args().get(1) instanceof Core.Const)) {
            throw new Invalid("operations", "map.get reads a key written in the program");
        }
        return switch (def.result()) {
            case INT -> Scalar.INT;
            case DOUBLE -> Scalar.DOUBLE;
            case BOOL -> Scalar.BOOL;
            case TEXT -> Scalar.TEXT;
            case SAME -> Core.base(types[0]);
            case ITEM -> ((ListT) Core.base(types[0])).item();
            case ITEM_OR_NULL -> Core.opt(((MapT) Core.base(types[0])).value());
            case TEXT_OR_NULL -> Core.opt(Scalar.TEXT);
            case BOOL_OR_NULL -> Core.opt(Scalar.BOOL);
            default -> throw new IllegalStateException(def.result().name());
        };
    }

    private LinkedHashMap<String, Type> fields(RecordT r) {
        LinkedHashMap<String, Type> fields = program.records().get(r.name());
        if (fields == null) {
            throw new Invalid("types", "the record " + r.name() + " is not declared");
        }
        return fields;
    }

    private void expect(Type actual, Type wanted, String what) {
        if (!actual.equals(wanted)) {
            throw new Invalid("operations", what + " is " + Core.print(wanted) + ", not " + Core.print(actual));
        }
    }

    private void assign(Type from, Type to, String what) {
        if (!assignable(from, to)) {
            throw new Invalid("types", what + " is " + Core.print(to) + " and is given " + Core.print(from));
        }
    }

    /** Whether every value of {@code from} is a value of {@code to}. */
    static boolean assignable(Type from, Type to) {
        if (from.equals(to) || to == AnyT.ANY) {
            return true;
        }
        if (from == NullT.NULL) {
            return Core.nullable(to);
        }
        if (to instanceof Opt o) {
            return assignable(Core.base(from), o.of());
        }
        if (from instanceof ListT a && to instanceof ListT b) {
            return a.item() == NullT.NULL || assignable(a.item(), b.item());
        }
        if (from instanceof MapT a && to instanceof MapT b) {
            return a.value() == NullT.NULL || assignable(a.value(), b.value());
        }
        return false;
    }

    /** The type of the items of a list or the values of a map: one type, or any. */
    private static Type joinOrAny(Type a, Type b) {
        try {
            return join(a, b);
        } catch (Invalid e) {
            return AnyT.ANY;
        }
    }

    /** The type of a value that is one of two. */
    private static Type join(Type a, Type b) {
        if (assignable(a, b)) {
            return b;
        }
        if (assignable(b, a)) {
            return a;
        }
        Type oa = Core.opt(a);
        if (assignable(b, oa)) {
            return oa;
        }
        Type ob = Core.opt(b);
        if (assignable(a, ob)) {
            return ob;
        }
        throw new Invalid("types", "one of " + Core.print(a) + " and " + Core.print(b) + " has no single type");
    }
}
