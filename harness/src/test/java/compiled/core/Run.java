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

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import compiled.core.Core.E;
import compiled.core.Core.EnumT;
import compiled.core.Core.ListT;
import compiled.core.Core.MapT;
import compiled.core.Core.Opt;
import compiled.core.Core.Program;
import compiled.core.Core.RecordT;
import compiled.core.Core.S;
import compiled.core.Core.Scalar;
import compiled.core.Core.Type;

/**
 * What a program of the core language means: the reference interpreter. A run is a function of
 * the program, its input and the answers the {@link World} gives to its steps, and of nothing
 * else: this class reads no clock, no random number and no state of its own, and holds values as
 * the JSON they are. It is written from the specification's rules, not from the compiler.
 */
public final class Run {

    /** A step asked of the world. {@code inOrder}: asked alone; false: one of several asked at once. */
    public record Request(String kind, String name, Object input, boolean inOrder) {}

    /**
     * The world's answer: the output of a step that succeeded, the reason of one that failed, or
     * none yet. {@code at}: the answer's place in the history, the order the answers came in.
     */
    public record Answer(State state, Object output, long at) {

        public enum State { OK, FAILED, NONE }

        public static Answer ok(Object output, long at) {
            return new Answer(State.OK, output, at);
        }

        public static Answer failed(String reason, long at) {
            return new Answer(State.FAILED, reason, at);
        }

        public static Answer none() {
            return new Answer(State.NONE, null, 0);
        }
    }

    public interface World {
        Answer ask(Request request);
    }

    /**
     * How a run ended. {@code cause}: result, fail (the program's own), fault, mismatch, step, or
     * waiting (the history has no answer for a step the run waits for: it has not ended).
     * {@code others}: the reasons of the other failures among things done at once, which did not
     * come first. {@code otherSteps}: those of them that are steps answered with a failure.
     */
    public record Outcome(boolean completed, Object output, String reason, String cause, boolean atOnce, List<String> others,
            List<String> otherSteps) {

        public Outcome(boolean completed, Object output, String reason, String cause, boolean atOnce, List<String> others) {
            this(completed, output, reason, cause, atOnce, others, List.of());
        }
    }

    /** The run ends: with its result, or failed. {@code at}: the place in the history where it did. */
    private static final class Ended extends RuntimeException {
        final Outcome outcome;
        final long at;

        Ended(Outcome outcome, long at) {
            super(null, null, false, false);
            this.outcome = outcome;
            this.at = at;
        }
    }

    /** A step has no answer in the history: what asked it goes no further. */
    private static final class Waiting extends RuntimeException {
        Waiting() {
            super(null, null, false, false);
        }
    }

    /**
     * A reading of the language that differs from its rules in one place: an operation with
     * another result, or a rule not kept. No program means it; it is there to show which recorded
     * runs tell the rules from it.
     */
    public record Variant(String name, Map<String, Ops.Fn> ops, java.util.Set<String> off) {
        public static final Variant RULES = new Variant("the rules", Map.of(), java.util.Set.of());

        boolean keeps(String rule) {
            return !off.contains(rule);
        }
    }

    /**
     * Who runs the program. {@code LANGUAGE}: the rules, as the specification gives them. The two
     * hosts keep them but for what their bindings name: the server ends a run at the first failure
     * among things done at once, in the order they happened, and finds what a branch computes
     * after its last step once the branches are joined; Java asks for the items after one that
     * failed in turn (and converts a value its type does not admit, which is not modelled here).
     */
    public enum Host { LANGUAGE, SERVER, JAVA }

    /** A value that could not be computed, on a host that finds the failure later. */
    private static final Object POISON = new Object() {
        @Override
        public String toString() {
            return "(not computed)";
        }
    };

    /** An expression read a value that could not be computed. */
    private static final class Poisoned extends RuntimeException {
        Poisoned() {
            super(null, null, false, false);
        }
    }

    /** The failed computations a branch has not yet had to answer for (the server finds them before its next step). */
    private static final class Owed {
        Ended first;
    }

    private final Program program;
    private final World world;
    private final String runId;
    private final Variant variant;
    private final Host host;
    /** On the server, inside a branch: what it computes is checked before its next step, or at the join. */
    private Owed owed;
    /** Depth of "at once": inside a fork or an all, a step is one of several asked together. */
    private int atOnce;
    /** The place in the history of the last answer read on the way here. */
    private long now;

    private Run(Program program, World world, String runId, Variant variant, Host host) {
        this.program = program;
        this.world = world;
        this.runId = runId;
        this.variant = variant;
        this.host = host;
    }

    /** Runs the program on an input (a JSON object) against a world, by the language's rules. */
    public static Outcome run(Program program, Map<String, Object> input, World world, String runId) {
        return run(program, input, world, runId, Variant.RULES, Host.LANGUAGE);
    }

    public static Outcome run(Program program, Map<String, Object> input, World world, String runId, Variant variant, Host host) {
        Run r = new Run(program, world, runId, variant, host);
        try {
            Map<String, Object> env = new HashMap<>();
            // rule 6: the input is checked against its declared types before anything else happens
            if (program.whole() != null) {
                r.fit(input, program.input().values().iterator().next(), "workflow.input", program.site());
                env.put(program.whole(), input);
            } else {
                for (Map.Entry<String, Type> in : program.input().entrySet()) {
                    Object v = input == null ? null : input.get(in.getKey());
                    r.fit(v, in.getValue(), "workflow.input." + in.getKey(), program.site());
                    env.put(in.getKey(), v);
                }
            }
            r.block(program.body(), env);
            return new Outcome(true, new LinkedHashMap<String, Object>(), null, "result", false, List.of());
        } catch (Ended e) {
            return e.outcome;
        } catch (Waiting w) {
            return new Outcome(false, null, null, "waiting", false, List.of());
        }
    }

    private Ended failed(String reason, String cause) {
        return new Ended(new Outcome(false, null, reason, cause, atOnce > 0, List.of()), now);
    }

    /**
     * Rule 7, for things done at once. Each reads what was there before and nothing of the
     * others, and runs to its own end; then, if any failed, the run fails with the failure of the
     * one written first. With none failed, all must have ended.
     *
     * <p>The server departs from it: the run ends at the first failure in the order things
     * happened (two at the same place: the one written first), and what a branch left for the
     * join ({@code each} returns it) is found there, branch by branch, when no step failed.
     */
    private void atOnce(int count, java.util.function.IntFunction<Ended> each) {
        long start = now;
        long end = now;
        List<Ended> failures = new ArrayList<>();
        List<Ended> left = new ArrayList<>();
        boolean waiting = false;
        Owed outer = owed;
        atOnce++;
        try {
            for (int n = 0; n < count; n++) {
                now = start;
                owed = null;
                try {
                    Ended forJoin = each.apply(n);
                    if (forJoin != null) {
                        left.add(forJoin);
                    }
                } catch (Ended e) {
                    failures.add(e);
                } catch (Waiting w) {
                    waiting = true;
                }
                end = Math.max(end, now);
            }
        } finally {
            atOnce--;
            owed = outer;
        }
        now = end;
        boolean firstWins = variant.keeps("the first failure at once is the run's");
        Ended chosen = null;
        long at = end;
        if (host == Host.SERVER) {
            for (Ended e : failures) {
                if (chosen == null || (firstWins ? e.at < chosen.at : e.at >= chosen.at)) {
                    chosen = e;
                }
            }
            if (chosen != null) {
                at = chosen.at;
            } else if (waiting) {
                throw new Waiting();
            } else if (!left.isEmpty()) {
                chosen = left.get(firstWins ? 0 : left.size() - 1);
            }
        } else {
            if (waiting) {
                throw new Waiting();
            }
            if (!failures.isEmpty()) {
                chosen = failures.get(firstWins ? 0 : failures.size() - 1);
            }
        }
        if (chosen != null) {
            List<String> others = new ArrayList<>();
            List<String> otherSteps = new ArrayList<>();
            for (Ended e : failures) {
                if (e != chosen) {
                    others.add(e.outcome.reason());
                    if (e.outcome.cause().equals("step")) {
                        otherSteps.add(e.outcome.reason());
                    }
                    otherSteps.addAll(e.outcome.otherSteps());
                }
            }
            for (Ended e : left) {
                if (e != chosen) {
                    others.add(e.outcome.reason());
                }
            }
            Outcome o = chosen.outcome;
            others.addAll(o.others());
            otherSteps.addAll(o.otherSteps());
            throw new Ended(new Outcome(false, null, o.reason(), o.cause(), true, others, otherSteps), at);
        }
    }

    /**
     * The value of an expression where a statement needs it. On the server, inside a branch, a
     * computation that fails is not the run's failure yet: the branch owes it.
     */
    private Object value(E e, Map<String, Object> env) {
        if (owed == null) {
            return eval(e, env);
        }
        try {
            return eval(e, env);
        } catch (Poisoned p) {
            return POISON;
        } catch (Ended failure) {
            if (!failure.outcome.cause().equals("fault")) {
                throw failure;
            }
            if (owed.first == null) {
                owed.first = failure;
            }
            return POISON;
        }
    }

    /** The branch answers for what it owes: before a step, a choice between steps, a failure of its own. */
    private void answerForOwed() {
        if (owed != null && owed.first != null) {
            throw owed.first;
        }
    }

    /** Whether the statements ask the world for anything, or end the run: what the server does something for. */
    private static boolean events(List<S> body) {
        for (S s : body) {
            boolean event = switch (s) {
                case Core.Step st -> true;
                case Core.Fork f -> true;
                case Core.Many m -> true;
                case Core.Return r -> true;
                case Core.Fail f -> true;
                case Core.IfS i -> events(i.then()) || events(i.otherwise());
                case Core.Switch w -> w.cases().stream().anyMatch(c -> events(c.body())) || w.otherwise() != null && events(w.otherwise());
                default -> false;
            };
            if (event) {
                return true;
            }
        }
        return false;
    }

    /** The variables the statements set are not computed: the choice between them was not. */
    private static void notComputed(List<S> body, Map<String, Object> env) {
        for (S s : body) {
            switch (s) {
                case Core.Let l -> env.put(l.var(), POISON);
                case Core.Set x -> env.put(x.var(), POISON);
                case Core.IfS i -> {
                    notComputed(i.then(), env);
                    notComputed(i.otherwise(), env);
                }
                case Core.Switch w -> {
                    w.cases().forEach(c -> notComputed(c.body(), env));
                    if (w.otherwise() != null) {
                        notComputed(w.otherwise(), env);
                    }
                }
                default -> { }
            }
        }
    }

    /** Runs the arm chosen. One that asks the world for something answers for itself, as the code outside a branch does. */
    private void arm(List<S> chosen, boolean events, Map<String, Object> env) {
        if (chosen == null) {
            return;
        }
        if (!events || owed == null) {
            block(chosen, env);
            return;
        }
        Owed branch = owed;
        owed = null;
        try {
            block(chosen, env);
        } finally {
            owed = branch;
        }
    }

    // ------------------------------------------------------------------ statements

    private void block(List<S> body, Map<String, Object> env) {
        for (S s : body) {
            statement(s, env);
        }
    }

    private void statement(S s, Map<String, Object> env) {
        switch (s) {
            case Core.Let l -> {
                if (l.value() != null) {
                    env.put(l.var(), value(l.value(), env));
                }
            }
            case Core.Set x -> env.put(x.var(), value(x.value(), env));
            case Core.Eval e -> value(e.value(), env);
            case Core.Step st -> {
                Object v = step(st.call(), env);
                if (st.var() != null) {
                    env.put(st.var(), v);
                }
            }
            case Core.IfS i -> {
                boolean events = events(i.then()) || events(i.otherwise());
                Object test = value(i.test(), env);
                if (events) {
                    answerForOwed();
                }
                if (test == POISON) {
                    notComputed(i.then(), env);
                    notComputed(i.otherwise(), env);
                } else {
                    arm((Boolean) test ? i.then() : i.otherwise(), events, env);
                }
            }
            case Core.Switch w -> {
                boolean events = events(List.of(s));
                Object on = value(w.on(), env);
                if (events) {
                    answerForOwed();
                }
                if (on == POISON) {
                    notComputed(List.of(s), env);
                    return;
                }
                List<S> chosen = w.otherwise();
                for (Core.Case c : w.cases()) {
                    if (c.labels().stream().anyMatch(label -> matches(label, on))) {
                        chosen = c.body();
                        break;
                    }
                }
                arm(chosen, events, env);
            }
            case Core.Fork f -> {
                answerForOwed();
                // the results are joined in the order the branches are written
                Map<String, Object> results = new LinkedHashMap<>();
                atOnce(f.branches().size(), n -> {
                    Core.Branch br = f.branches().get(n);
                    Map<String, Object> own = new HashMap<>(env);
                    Owed branch = host == Host.SERVER && variant.keeps("on the server, what a branch computes last is found at the join")
                            ? new Owed() : null;
                    owed = branch;
                    block(br.body(), own);
                    results.put(br.var(), value(br.result(), own));
                    return branch == null ? null : branch.first;
                });
                env.putAll(results);
            }
            case Core.Many m -> {
                Object list = value(m.list(), env);
                answerForOwed();
                List<?> items = (List<?>) list;
                Object[] results = new Object[items.size()];
                java.util.function.IntConsumer one = n -> {
                    Map<String, Object> own = new HashMap<>(env);
                    own.put(m.item(), items.get(n));
                    results[n] = step(m.task(), own);
                };
                // Java asks for the items after one that failed, and fails when all are done
                boolean endsThere = variant.keeps("a failure in turn ends the run there") == (host != Host.JAVA);
                if (m.atOnce()) {
                    atOnce(items.size(), n -> {
                        one.accept(n);
                        return null;
                    });
                } else if (endsThere) {
                    for (int n = 0; n < items.size(); n++) {
                        one.accept(n);
                    }
                } else {
                    Ended first = null;
                    for (int n = 0; n < items.size(); n++) {
                        try {
                            one.accept(n);
                        } catch (Ended e) {
                            first = first == null ? e : first;
                        }
                    }
                    if (first != null) {
                        throw first;
                    }
                }
                if (m.var() != null) {
                    env.put(m.var(), new ArrayList<>(java.util.Arrays.asList(results)));
                }
            }
            case Core.Return r -> {
                Object v = r.value() == null ? null : value(r.value(), env);
                answerForOwed();
                Object output;
                if (program.wrapped() && variant.keeps("a result that is no record is the output's result")) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("result", v);
                    output = m;
                } else {
                    output = v == null ? new LinkedHashMap<String, Object>() : v;
                }
                throw new Ended(new Outcome(true, output, null, "result", false, List.of()), now);
            }
            case Core.Fail f -> {
                Object said = value(f.message(), env);
                answerForOwed();
                String message = Ops.text(said);
                throw failed(f.kind() == null ? message : f.kind() + ": " + message, "fail");
            }
        }
    }

    private static boolean matches(Object label, Object value) {
        if (value == null) {
            return false;
        }
        if (label instanceof Integer i) {
            return value instanceof Number && Ops.i(value) == i;
        }
        if (label instanceof Character c) {
            return Ops.c(value) == c;
        }
        return label.equals(value);
    }

    // ------------------------------------------------------------------ steps

    /** Rule 3: a step is a request, and an answer that is checked against the step's type (rule 6). */
    private Object step(Core.Call call, Map<String, Object> env) {
        Request request = switch (call) {
            case Core.Task t -> {
                Map<String, Object> input = new LinkedHashMap<>();
                t.input().forEach((k, v) -> input.put(k, value(v, env)));
                Object name = value(t.name(), env);
                answerForOwed();
                yield new Request("task", Ops.text(name), input, atOnce == 0);
            }
            case Core.Ask a -> {
                Map<String, Object> input = new LinkedHashMap<>();
                a.input().forEach((k, v) -> input.put(k, value(v, env)));
                answerForOwed();
                yield new Request(a.kind(), a.kind(), input, atOnce == 0);
            }
            case Core.Child ch -> {
                Object input = value(ch.input(), env);
                answerForOwed();
                yield new Request("child", ch.workflow(), input, atOnce == 0);
            }
            case Core.Start st -> {
                Object input = value(st.input(), env);
                answerForOwed();
                yield new Request("start", st.workflow(), input, atOnce == 0);
            }
            case Core.Sleep sl -> {
                answerForOwed();
                yield new Request("sleep", String.valueOf(sl.millis()), null, atOnce == 0);
            }
        };
        Answer answer = world.ask(request);
        if (answer.state() == Answer.State.NONE) {
            throw new Waiting();
        }
        now = Math.max(now, answer.at());
        if (answer.state() == Answer.State.FAILED) {
            throw failed(String.valueOf(answer.output()), "step");
        }
        if (!variant.keeps("an answer is checked against its type")) {
            Object unchecked = answer.output();
            for (String key : call instanceof Core.Task t && t.resultKey() != null ? List.of(t.resultKey())
                    : call instanceof Core.Child ch && ch.resultKey() != null ? List.of(ch.resultKey())
                    : call instanceof Core.Ask a ? a.resultPath() : List.<String>of()) {
                unchecked = unchecked instanceof Map<?, ?> m ? m.get(key) : null;
            }
            return call.result() == Core.NullT.NULL ? null : unchecked;
        }
        if (call.result() == Core.NullT.NULL) {
            return null;
        }
        List<String> path = call instanceof Core.Task t && t.resultKey() != null ? List.of(t.resultKey())
                : call instanceof Core.Child ch && ch.resultKey() != null ? List.of(ch.resultKey())
                : call instanceof Core.Ask a ? a.resultPath() : List.of();
        Object result = answer.output();
        for (String key : path) {
            result = result instanceof Map<?, ?> m ? m.get(key) : null;
        }
        fit(result, call.result(), request.name() + ".output" + (path.isEmpty() ? "" : "." + String.join(".", path)), call.site());
        return result;
    }

    // ------------------------------------------------------------------ the boundary

    /** Ends the run when a value from outside is not of its declared type. A check never changes the value. */
    private void fit(Object v, Type type, String where, String site) {
        if (where.startsWith("workflow.input") && !variant.keeps("the input is checked against its type")) {
            return;
        }
        String wrong = mismatch(v, type, where);
        if (wrong != null) {
            throw failed(wrong + " (" + site + ")", "mismatch");
        }
    }

    /** What is wrong with the value for the type, or null: the first part that does not fit, in the type's order. */
    String mismatch(Object v, Type type, String where) {
        if (type == Core.AnyT.ANY) {
            return null;
        }
        if (v == null) {
            return Core.nullable(type) ? null : bad(where, type, v);
        }
        Type t = Core.base(type);
        boolean ok = switch (t) {
            case Scalar sc -> switch (sc) {
                case TEXT -> v instanceof String;
                case INT -> whole(v, Integer.MIN_VALUE, Integer.MAX_VALUE)
                        && (variant.keeps("a number is its value, however it is written") || !(v instanceof Double) && !(v instanceof Float));
                case LONG -> v instanceof Integer || v instanceof Long || v instanceof Short || v instanceof Byte
                        || v instanceof java.math.BigInteger big && big.bitLength() < 64
                        || !(v instanceof java.math.BigInteger) && whole(v, -0x1p63, 0x1p63) && ((Number) v).doubleValue() != 0x1p63;
                case DOUBLE -> v instanceof Number || "NaN".equals(v) || "Infinity".equals(v) || "-Infinity".equals(v);
                case BOOL -> v instanceof Boolean;
                case CHAR -> v instanceof String s && s.length() == 1;
            };
            case EnumT e -> v instanceof String s && e.constants().contains(s);
            default -> true;
        };
        if (!ok) {
            return bad(where, type, v);
        }
        if (t instanceof ListT lt) {
            if (!(v instanceof List<?> list)) {
                return bad(where, type, v);
            }
            for (int n = 0; n < list.size(); n++) {
                String w = mismatch(list.get(n), lt.item(), where + "[" + n + "]");
                if (w != null) {
                    return w;
                }
            }
        } else if (t instanceof MapT mt) {
            if (!(v instanceof Map<?, ?> map)) {
                return bad(where, type, v);
            }
            for (Map.Entry<?, ?> e : map.entrySet()) {
                String w = mismatch(e.getValue(), mt.value(), where + "." + e.getKey());
                if (w != null) {
                    return w;
                }
            }
        } else if (t instanceof RecordT rt) {
            if (!(v instanceof Map<?, ?> map)) {
                return bad(where, type, v);
            }
            for (Map.Entry<String, Type> f : program.records().get(rt.name()).entrySet()) {
                String w = mismatch(map.get(f.getKey()), f.getValue(), where + "." + f.getKey());
                if (w != null) {
                    return w;
                }
            }
        }
        return null;
    }

    private static boolean whole(Object v, double lo, double hi) {
        if (!(v instanceof Number n)) {
            return false;
        }
        double d = n.doubleValue();
        return d == Math.rint(d) && !Double.isInfinite(d) && d >= lo && d <= hi;
    }

    private static String bad(String where, Type type, Object v) {
        String kind = v == null ? "null" : v instanceof List ? "a list" : v instanceof Map ? "an object" : v instanceof String ? "text"
                : v instanceof Boolean ? "a boolean" : "the number " + v;
        return where + ": expected " + Reasons.typeName(type) + ", got " + kind;
    }

    // ------------------------------------------------------------------ expressions

    /** Rule 5: an expression has one value, given the values it reads, or it is a fault. */
    private Object eval(E e, Map<String, Object> env) {
        return switch (e) {
            case Core.Const c -> c.value() instanceof Character ch ? String.valueOf(ch) : c.value();
            case Core.Var v -> {
                Object read = env.get(v.name());
                if (read == POISON) {
                    throw new Poisoned();
                }
                yield read;
            }
            case Core.Field f -> ((Map<?, ?>) eval(f.of(), env)).get(f.name());
            case Core.Op o -> {
                Object[] args = new Object[o.args().size()];
                boolean inOrder = variant.keeps("operands are evaluated in the order written");
                for (int n = 0; n < args.length; n++) {
                    int at = inOrder ? n : args.length - 1 - n;
                    args[at] = eval(o.args().get(at), env);
                }
                try {
                    Ops.Fn fn = variant.ops().get(o.op());
                    yield (fn != null ? fn : Ops.TABLE.get(o.op()).fn()).apply(args);
                } catch (Ops.Fault fault) {
                    throw failed(Reasons.of(fault, o.site()), "fault");
                }
            }
            case Core.If i -> {
                boolean test = (Boolean) eval(i.test(), env);
                if (!variant.keeps("the arm not chosen is not evaluated")) {
                    Object then = eval(i.then(), env);
                    Object otherwise = eval(i.otherwise(), env);
                    yield test ? then : otherwise;
                }
                yield test ? eval(i.then(), env) : eval(i.otherwise(), env);
            }
            case Core.MakeRecord r -> {
                // a field that is null is left out: null and absent are one thing
                Map<String, Object> m = new LinkedHashMap<>();
                r.fields().forEach((k, v) -> {
                    Object value = eval(v, env);
                    if (value != null) {
                        m.put(k, value);
                    }
                });
                yield m;
            }
            case Core.MakeList l -> {
                List<Object> items = new ArrayList<>();
                l.items().forEach(x -> items.add(eval(x, env)));
                yield items;
            }
            case Core.MakeMap m -> {
                Map<String, Object> out = new LinkedHashMap<>();
                m.entries().forEach((k, v) -> out.put(k, eval(v, env)));
                yield out;
            }
            case Core.Text t -> {
                StringBuilder sb = new StringBuilder();
                t.parts().forEach(p -> {
                    Object part = eval(p, env);
                    sb.append(part == null && !variant.keeps("a part that is null is written null") ? "" : Ops.text(part));
                });
                yield sb.toString();
            }
            case Core.Seq q -> {
                eval(q.first(), env);
                yield eval(q.then(), env);
            }
            case Core.RunId r -> runId;
        };
    }

    /**
     * The words of a failure, which belong to the language the program was written in: a fault of
     * the core language is told as the exception Java would have thrown, a type by its Java name.
     */
    public static final class Reasons {

        private Reasons() {}

        static String of(Ops.Fault f, String site) {
            return switch (f.kind) {
                case Ops.NULL -> f.detail != null ? "NullPointerException: " + f.detail : "NullPointerException (" + site + ")";
                case Ops.ZERO -> "ArithmeticException: / by zero (" + site + ")";
                case Ops.RANGE -> "IndexOutOfBoundsException: " + f.detail + " (" + site + ")";
                case Ops.NOT_TEXT -> "ClassCastException: not a String (" + site + ")";
                case Ops.NOT_BOOL -> "ClassCastException: not a Boolean (" + site + ")";
                default -> f.kind + " (" + site + ")";
            };
        }

        static String typeName(Type type) {
            boolean boxed = type instanceof Opt;
            return switch (Core.base(type)) {
                case Scalar sc -> switch (sc) {
                    case TEXT -> "String";
                    case INT -> boxed ? "Integer" : "int";
                    case LONG -> boxed ? "Long" : "long";
                    case DOUBLE -> boxed ? "Double" : "double";
                    case BOOL -> boxed ? "Boolean" : "boolean";
                    case CHAR -> boxed ? "Character" : "char";
                };
                case EnumT e -> e.name();
                case RecordT r -> r.name();
                case ListT l -> "a list";
                case MapT m -> "a map";
                default -> "a value";
            };
        }
    }
}
