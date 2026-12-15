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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import servertest.LiveServer;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.task;

/**
 * Workflows that between them apply every row of the core language's operations table to values
 * read when the workflow runs, and meet every case of its meaning: a value that is not of its
 * type, two operands that both fail, a failure in turn, and branches that fail at once. Each is
 * written twice, native and compiled, with one body. {@link #record} runs them on the server,
 * where {@link Evidence} reads the runs.
 */
public final class CoreRows {

    private CoreRows() {}

    public record Mixed(boolean a, boolean b, Boolean boxA, Boolean boxB, char c, char d, Character boxC, Character boxD, double x, double y,
            String s, Object any) {}

    public static class Tasks {
        @WorkerTask("core_echo")
        public String echo(@InputParam("text") String text) {
            return text;
        }

        @WorkerTask(value = "core_fail", retryCount = 0)
        public String fail(@InputParam("why") String why) {
            throw new IllegalStateException(why);
        }

        /** Whatever JSON it is given: an answer the workflow reads as a type of its own. */
        @WorkerTask("core_raw")
        @SuppressWarnings("unchecked")
        public Map<String, Object> raw(@InputParam("json") String json) throws Exception {
            return Json.MAPPER.readValue(json, Map.class);
        }

        /** Fails on the text "bad", and says what it was given otherwise. */
        @WorkerTask(value = "core_pick", retryCount = 0)
        public String pick(@InputParam("text") String text) {
            if ("bad".equals(text)) {
                throw new IllegalStateException("cannot pick " + text);
            }
            return "picked " + text;
        }
    }

    public record Reading(int n, String label) {}

    /** An answer read as a record: a value that is not of its type ends the run where it arrives. */
    public static class Answers {
        private final Tasks tasks;

        public Answers(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_answer_native")
        public String nativeRun(@InputParam("json") String json) {
            Reading r = task("core_raw").input("json", json).as(Reading.class);
            return tasks.echo("n " + r.n() + " label " + r.label());
        }

        @Workflow(name = "core_answer", compiled = true)
        public String compiledRun(@InputParam("json") String json) {
            Reading r = task("core_raw").input("json", json).as(Reading.class);
            return tasks.echo("n " + r.n() + " label " + r.label());
        }
    }

    /** A task for each item, in turn: one that fails ends the run there. */
    public static class Each {
        private final Tasks tasks;

        public Each(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_each_native")
        public String nativeRun(@InputParam("items") List<String> items) {
            List<String> picked = forEach(items, tasks::pick);
            return tasks.echo("picked " + picked.size());
        }

        @Workflow(name = "core_each", compiled = true)
        public String compiledRun(@InputParam("items") List<String> items) {
            List<String> picked = forEach(items, tasks::pick);
            return tasks.echo("picked " + picked.size());
        }
    }

    /** Operations on booleans, chars, doubles and text the workflow reads when it runs. */
    public static class Rows {
        private final Tasks tasks;

        public Rows(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_rows_native")
        public String nativeRun(Mixed in) {
            String and = in.a() & in.b() ? "and" : "-";
            String or = in.a() | in.b() ? "or" : "-";
            String xor = in.a() ^ in.b() ? "xor" : "-";
            String flags = in.a() == in.b() ? "same flag" : "other flag";
            String boxes = Objects.equals(in.boxA(), in.boxB()) ? "same box" : "other box";
            String chars = in.c() == in.d() ? "same char" : "other char";
            String marks = Objects.equals(in.boxC(), in.boxD()) ? "same mark" : "other mark";
            String q = Objects.equals(in.boxC(), 'q') ? "q" : "not q";
            int next = in.c() + 1;
            String atMost = in.x() <= in.y() ? "at most" : "over";
            String hash = switch (in.s()) {
                case "Aa" -> "Aa";
                case "BB" -> "BB";
                default -> "neither";
            };
            Boolean flag = (Boolean) in.any();
            return tasks.echo(and + " " + or + " " + xor + " " + flags + " " + boxes + " " + chars + " " + marks + " " + q + " " + next + " " + atMost
                    + " " + hash + " " + flag);
        }

        @Workflow(name = "core_rows", compiled = true)
        public String compiledRun(Mixed in) {
            String and = in.a() & in.b() ? "and" : "-";
            String or = in.a() | in.b() ? "or" : "-";
            String xor = in.a() ^ in.b() ? "xor" : "-";
            String flags = in.a() == in.b() ? "same flag" : "other flag";
            String boxes = Objects.equals(in.boxA(), in.boxB()) ? "same box" : "other box";
            String chars = in.c() == in.d() ? "same char" : "other char";
            String marks = Objects.equals(in.boxC(), in.boxD()) ? "same mark" : "other mark";
            String q = Objects.equals(in.boxC(), 'q') ? "q" : "not q";
            int next = in.c() + 1;
            String atMost = in.x() <= in.y() ? "at most" : "over";
            String hash = switch (in.s()) {
                case "Aa" -> "Aa";
                case "BB" -> "BB";
                default -> "neither";
            };
            Boolean flag = (Boolean) in.any();
            return tasks.echo(and + " " + or + " " + xor + " " + flags + " " + boxes + " " + chars + " " + marks + " " + q + " " + next + " " + atMost
                    + " " + hash + " " + flag);
        }
    }

    /** Two operands that can both fail: the one written first is evaluated first. */
    public static class Order {
        private final Tasks tasks;

        public Order(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_order_native")
        public String nativeRun(@InputParam("i") int i, @InputParam("name") String name, @InputParam("flip") boolean flip) {
            int n = flip ? name.length() + (10 / i) : (10 / i) + name.length();
            return tasks.echo("n " + n);
        }

        @Workflow(name = "core_order", compiled = true)
        public String compiledRun(@InputParam("i") int i, @InputParam("name") String name, @InputParam("flip") boolean flip) {
            int n = flip ? name.length() + (10 / i) : (10 / i) + name.length();
            return tasks.echo("n " + n);
        }
    }

    /** Two branches that both fail when they start. */
    public static class TwoFaults {
        private final Tasks tasks;

        public TwoFaults(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_two_faults_native")
        public String nativeRun(@InputParam("zero") int zero, @InputParam("name") String name) {
            Future<String> a = async(() -> "a" + (10 / zero));
            Future<String> b = async(() -> "b" + name.length());
            join(a, b);
            return tasks.echo(a.resultNow() + " " + b.resultNow());
        }

        @Workflow(name = "core_two_faults", compiled = true)
        public String compiledRun(@InputParam("zero") int zero, @InputParam("name") String name) {
            Future<String> a = async(() -> "a" + (10 / zero));
            Future<String> b = async(() -> "b" + name.length());
            join(a, b);
            return tasks.echo(a.resultNow() + " " + b.resultNow());
        }
    }

    /** A branch whose task fails, beside one that fails by itself when it starts; and two whose tasks fail. */
    public static class BothFail {
        private final Tasks tasks;

        public BothFail(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_fault_and_failure_native")
        public String nativeRun(@InputParam("zero") int zero) {
            Future<String> a = async(() -> tasks.fail("the task failed"));
            Future<String> b = async(() -> "b" + (10 / zero));
            join(a, b);
            return tasks.echo(a.resultNow() + " " + b.resultNow());
        }

        @Workflow(name = "core_fault_and_failure", compiled = true)
        public String compiledRun(@InputParam("zero") int zero) {
            Future<String> a = async(() -> tasks.fail("the task failed"));
            Future<String> b = async(() -> "b" + (10 / zero));
            join(a, b);
            return tasks.echo(a.resultNow() + " " + b.resultNow());
        }

        @Workflow(name = "core_both_fail_native")
        public String nativeLater(@InputParam("text") String text) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> fast = async(() -> tasks.fail("fast " + text));
            join(slow, fast);
            return tasks.echo(slow.resultNow() + " " + fast.resultNow());
        }

        @Workflow(name = "core_both_fail", compiled = true)
        public String compiledLater(@InputParam("text") String text) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> fast = async(() -> tasks.fail("fast " + text));
            join(slow, fast);
            return tasks.echo(slow.resultNow() + " " + fast.resultNow());
        }
    }

    /**
     * Where a failure in a branch stands among its siblings': a branch that throws by itself, one
     * that computes a value that fails before a step of its own, and one that computes it after
     * its last step. The other branch's task fails after one that succeeds, or after a wait.
     */
    public static class BranchEnds {
        private final Tasks tasks;

        public BranchEnds(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_branch_throws_native")
        public String nativeThrows(@InputParam("text") String text, @InputParam("stop") boolean stop) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> quick = async(() -> {
                if (stop) {
                    throw new IllegalStateException("stopped");
                }
                return "went on";
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }

        @Workflow(name = "core_branch_throws", compiled = true)
        public String compiledThrows(@InputParam("text") String text, @InputParam("stop") boolean stop) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> quick = async(() -> {
                if (stop) {
                    throw new IllegalStateException("stopped");
                }
                return "went on";
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }

        @Workflow(name = "core_branch_fault_before_step_native")
        public String nativeFaultBeforeStep(@InputParam("text") String text, @InputParam("zero") int zero) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> quick = async(() -> {
                int x = 10 / zero;
                return tasks.echo("x " + x);
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }

        @Workflow(name = "core_branch_fault_before_step", compiled = true)
        public String compiledFaultBeforeStep(@InputParam("text") String text, @InputParam("zero") int zero) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> quick = async(() -> {
                int x = 10 / zero;
                return tasks.echo("x " + x);
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }

        @Workflow(name = "core_branch_fault_after_step_native")
        public String nativeFaultAfterStep(@InputParam("text") String text, @InputParam("zero") int zero) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> quick = async(() -> {
                String r = tasks.echo("quick " + text);
                return r + (10 / zero);
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }

        @Workflow(name = "core_branch_fault_after_step", compiled = true)
        public String compiledFaultAfterStep(@InputParam("text") String text, @InputParam("zero") int zero) {
            Future<String> slow = async(() -> {
                String first = tasks.echo(text);
                return tasks.fail("slow " + first);
            });
            Future<String> quick = async(() -> {
                String r = tasks.echo("quick " + text);
                return r + (10 / zero);
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }
        @Workflow(name = "core_branch_fault_at_join_native")
        public String nativeFaultAtJoin(@InputParam("text") String text, @InputParam("zero") int zero) {
            Future<String> slow = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.fail("slow " + text);
            });
            Future<String> quick = async(() -> {
                String r = tasks.echo("quick " + text);
                return r + (10 / zero);
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }

        @Workflow(name = "core_branch_fault_at_join", compiled = true)
        public String compiledFaultAtJoin(@InputParam("text") String text, @InputParam("zero") int zero) {
            Future<String> slow = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.fail("slow " + text);
            });
            Future<String> quick = async(() -> {
                String r = tasks.echo("quick " + text);
                return r + (10 / zero);
            });
            join(slow, quick);
            return tasks.echo(slow.resultNow() + " " + quick.resultNow());
        }
    }

    /** Int operations at the edges of 32 bits: shift counts of 0, 32 and more, the least int, a product that wraps. */
    public static class Edges {
        private final Tasks tasks;

        public Edges(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_edges_native")
        public String nativeRun(@InputParam("a") int a, @InputParam("b") int b) {
            int left = a << b;
            int right = a >> b;
            int open = a >>> b;
            int quotient = b == 0 ? 0 : a / b;
            int rest = b == 0 ? 0 : a % b;
            int product = a * b;
            int less = -a;
            return tasks.echo(left + " " + right + " " + open + " " + quotient + " " + rest + " " + product + " " + less);
        }

        @Workflow(name = "core_edges", compiled = true)
        public String compiledRun(@InputParam("a") int a, @InputParam("b") int b) {
            int left = a << b;
            int right = a >> b;
            int open = a >>> b;
            int quotient = b == 0 ? 0 : a / b;
            int rest = b == 0 ? 0 : a % b;
            int product = a * b;
            int less = -a;
            return tasks.echo(left + " " + right + " " + open + " " + quotient + " " + rest + " " + product + " " + less);
        }
    }

    /** A division by a zero known when the code is compiled: it fails when the workflow reaches it, after the step before it. */
    public static class ConstantZero {
        private final Tasks tasks;

        public ConstantZero(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_constant_zero_native")
        public String nativeRun(@InputParam("text") String text, @InputParam("divide") boolean divide) {
            int none = 0;
            String first = tasks.echo(text);
            int n = divide ? 5 / none : 5;
            return tasks.echo(first + " " + n);
        }

        @Workflow(name = "core_constant_zero", compiled = true)
        public String compiledRun(@InputParam("text") String text, @InputParam("divide") boolean divide) {
            int none = 0;
            String first = tasks.echo(text);
            int n = divide ? 5 / none : 5;
            return tasks.echo(first + " " + n);
        }
    }

    /** {@code Objects.equals} of two boxed doubles: Java's equals of a Double is not its {@code ==}. */
    public static class DoubleBoxes {
        private final Tasks tasks;

        public DoubleBoxes(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_double_boxes_native")
        public String nativeRun(@InputParam("x") Double x, @InputParam("y") Double y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }

        @Workflow(name = "core_double_boxes", compiled = true)
        public String compiledRun(@InputParam("x") Double x, @InputParam("y") Double y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }
    }

    /** {@code Objects.equals} of two boxed longs. */
    public static class LongBoxes {
        private final Tasks tasks;

        public LongBoxes(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_long_boxes_native")
        public String nativeRun(@InputParam("x") Long x, @InputParam("y") Long y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }

        @Workflow(name = "core_long_boxes", compiled = true)
        public String compiledRun(@InputParam("x") Long x, @InputParam("y") Long y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }
    }

    /** {@code Objects.equals} of two boxed floats. */
    public static class FloatBoxes {
        private final Tasks tasks;

        public FloatBoxes(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_float_boxes_native")
        public String nativeRun(@InputParam("x") Float x, @InputParam("y") Float y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }

        @Workflow(name = "core_float_boxes", compiled = true)
        public String compiledRun(@InputParam("x") Float x, @InputParam("y") Float y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }
    }

    /** {@code Objects.equals} of two boxed ints. */
    public static class IntBoxes {
        private final Tasks tasks;

        public IntBoxes(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_int_boxes_native")
        public String nativeRun(@InputParam("x") Integer x, @InputParam("y") Integer y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }

        @Workflow(name = "core_int_boxes", compiled = true)
        public String compiledRun(@InputParam("x") Integer x, @InputParam("y") Integer y) {
            return tasks.echo(Objects.equals(x, y) ? "same" : "other");
        }
    }

    public enum Level { LOW, HIGH }

    public record Table(int a, int b, double x, double y, String s, String t, Level level, List<String> list, Map<String, String> tags,
            Object any, boolean on) {}

    /** The rows of the operations table the other pairs do not apply, each where its result shows in the output. */
    public static class TableRows {
        private final Tasks tasks;

        public TableRows(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "core_table_native")
        public String nativeRun(Table in) {
            String nul = in.t() == null ? "none" : "some";
            int diff = in.a() - in.b();
            int and = in.a() & in.b();
            int or = in.a() | in.b();
            int xor = in.a() ^ in.b();
            String lt = in.a() < in.b() ? "lt" : "-";
            String le = in.a() <= in.b() ? "le" : "-";
            String gt = in.a() > in.b() ? "gt" : "-";
            String ge = in.a() >= in.b() ? "ge" : "-";
            String wide = in.a() <= in.x() * 2.0 ? "wide" : "-";
            String sum = in.x() + in.y() > 5.0 ? "sum" : "-";
            String less = in.x() - in.y() > 2.0 ? "less" : "-";
            String times = in.x() * in.y() >= 5.0 ? "times" : "-";
            String half = in.x() / in.y() == 2.0 ? "half" : "-";
            String rest = in.x() % in.y() > 0.5 ? "rest" : "-";
            String minus = -in.x() < -2.5 ? "minus" : "-";
            String off = !in.on() ? "off" : "on";
            String same = Objects.equals(in.s(), in.t()) ? "same" : "other";
            String high = in.level() == Level.HIGH ? "high" : "low";
            String empty = in.s().isEmpty() ? "empty" : "full";
            String starts = in.s().startsWith("ab") ? "starts" : "-";
            String ends = in.s().endsWith("yz") ? "ends" : "-";
            String has = in.s().contains("mm") ? "has" : "-";
            String name = in.level().name();
            String place = switch (in.level()) {
                case HIGH -> "first";
                default -> "later";
            };
            String none = in.list().isEmpty() ? "no items" : "items";
            int left = in.a() % in.b();
            String first = in.list().get(0);
            String tag = in.tags().get("kind");
            String text = (String) in.any();
            return tasks.echo(nul + " " + diff + " " + and + " " + or + " " + xor + " " + lt + le + gt + ge + " " + wide + " " + sum + " " + less + " "
                    + times + " " + half + " " + rest + " " + minus + " " + off + " " + same + " " + high + " " + empty + " " + starts + " " + ends + " "
                    + has + " " + name + " " + place + " " + none + " " + left + " " + first + " " + tag + " " + text);
        }

        @Workflow(name = "core_table", compiled = true)
        public String compiledRun(Table in) {
            String nul = in.t() == null ? "none" : "some";
            int diff = in.a() - in.b();
            int and = in.a() & in.b();
            int or = in.a() | in.b();
            int xor = in.a() ^ in.b();
            String lt = in.a() < in.b() ? "lt" : "-";
            String le = in.a() <= in.b() ? "le" : "-";
            String gt = in.a() > in.b() ? "gt" : "-";
            String ge = in.a() >= in.b() ? "ge" : "-";
            String wide = in.a() <= in.x() * 2.0 ? "wide" : "-";
            String sum = in.x() + in.y() > 5.0 ? "sum" : "-";
            String less = in.x() - in.y() > 2.0 ? "less" : "-";
            String times = in.x() * in.y() >= 5.0 ? "times" : "-";
            String half = in.x() / in.y() == 2.0 ? "half" : "-";
            String rest = in.x() % in.y() > 0.5 ? "rest" : "-";
            String minus = -in.x() < -2.5 ? "minus" : "-";
            String off = !in.on() ? "off" : "on";
            String same = Objects.equals(in.s(), in.t()) ? "same" : "other";
            String high = in.level() == Level.HIGH ? "high" : "low";
            String empty = in.s().isEmpty() ? "empty" : "full";
            String starts = in.s().startsWith("ab") ? "starts" : "-";
            String ends = in.s().endsWith("yz") ? "ends" : "-";
            String has = in.s().contains("mm") ? "has" : "-";
            String name = in.level().name();
            String place = switch (in.level()) {
                case HIGH -> "first";
                default -> "later";
            };
            String none = in.list().isEmpty() ? "no items" : "items";
            int left = in.a() % in.b();
            String first = in.list().get(0);
            String tag = in.tags().get("kind");
            String text = (String) in.any();
            return tasks.echo(nul + " " + diff + " " + and + " " + or + " " + xor + " " + lt + le + gt + ge + " " + wide + " " + sum + " " + less + " "
                    + times + " " + half + " " + rest + " " + minus + " " + off + " " + same + " " + high + " " + empty + " " + starts + " " + ends + " "
                    + has + " " + name + " " + place + " " + none + " " + left + " " + first + " " + tag + " " + text);
        }
    }

    static final Class<?>[] WORKFLOWS = {Rows.class, Edges.class, ConstantZero.class, Order.class, TwoFaults.class, BothFail.class, BranchEnds.class, DoubleBoxes.class, LongBoxes.class,
        FloatBoxes.class, IntBoxes.class, Answers.class, Each.class, TableRows.class};

    /** The inputs each pair is run with, as the JSON sent. */
    private static final Map<String, List<String>> INPUTS = new java.util.LinkedHashMap<>();

    static {
        INPUTS.put("core_rows", List.of(
                    "{\"a\":true,\"b\":false,\"boxA\":true,\"boxB\":true,\"c\":\"k\",\"d\":\"k\",\"boxC\":\"q\",\"boxD\":\"q\",\"x\":1.5,\"y\":1.5,\"s\":\"hash me\",\"any\":true}",
                    "{\"a\":true,\"b\":true,\"boxA\":null,\"boxB\":false,\"c\":\"k\",\"d\":\"z\",\"boxC\":null,\"boxD\":\"q\",\"x\":2.5,\"y\":1.5,\"s\":\"\",\"any\":null}",
                    "{\"a\":false,\"b\":false,\"boxA\":null,\"boxB\":null,\"c\":\"é\",\"d\":\"e\",\"x\":-1,\"y\":0,\"s\":\"é世\",\"any\":false}",
                    "{\"a\":false,\"b\":true,\"boxA\":false,\"boxB\":true,\"c\":\"A\",\"d\":\"A\",\"boxC\":\"q\",\"boxD\":\"r\",\"x\":0,\"y\":0,\"s\":\"x\",\"any\":\"yes\"}",
                    "{\"a\":false,\"b\":true,\"boxA\":false,\"boxB\":true,\"c\":\"A\",\"d\":\"A\",\"boxC\":\"q\",\"boxD\":\"r\",\"x\":0,\"y\":0,\"s\":\"x\",\"any\":1}"));
        INPUTS.put("core_order", List.of("{\"i\":\"seven\",\"name\":\"abc\",\"flip\":false}", "{\"i\":0,\"name\":null,\"flip\":false}",
                "{\"i\":0,\"name\":null,\"flip\":true}",
                    "{\"i\":0,\"name\":\"abc\",\"flip\":true}", "{\"i\":5,\"name\":null,\"flip\":false}", "{\"i\":5,\"name\":\"abc\",\"flip\":false}"));
        INPUTS.put("core_two_faults", List.of("{\"zero\":0,\"name\":null}", "{\"zero\":0,\"name\":\"abc\"}", "{\"zero\":2,\"name\":null}",
                    "{\"zero\":2,\"name\":\"abc\"}"));
        INPUTS.put("core_fault_and_failure", List.of("{\"zero\":0}", "{\"zero\":5}"));
        INPUTS.put("core_branch_throws", List.of("{\"text\":\"one\",\"stop\":true}", "{\"text\":\"one\",\"stop\":false}"));
        INPUTS.put("core_branch_fault_before_step", List.of("{\"text\":\"one\",\"zero\":0}", "{\"text\":\"one\",\"zero\":5}"));
        INPUTS.put("core_branch_fault_after_step", List.of("{\"text\":\"one\",\"zero\":0}", "{\"text\":\"one\",\"zero\":5}"));
        INPUTS.put("core_branch_fault_at_join", List.of("{\"text\":\"one\",\"zero\":0}"));
        INPUTS.put("core_edges", List.of("{\"a\":-1,\"b\":0}", "{\"a\":-8,\"b\":33}", "{\"a\":1,\"b\":31}", "{\"a\":1,\"b\":32}",
                "{\"a\":-2147483648,\"b\":-1}", "{\"a\":65536,\"b\":65536}", "{\"a\":-7,\"b\":2}", "{\"a\":2147483647,\"b\":2147483647}",
                "{\"a\":-1,\"b\":-1}"));
        INPUTS.put("core_constant_zero", List.of("{\"text\":\"a\",\"divide\":true}", "{\"text\":\"a\",\"divide\":false}"));
        INPUTS.put("core_both_fail", List.of("{\"text\":\"one\"}", "{\"text\":\"two\"}"));
        INPUTS.put("core_double_boxes", List.of("{\"x\":1.5,\"y\":1.5}", "{\"x\":0.0,\"y\":-0.0}", "{\"x\":\"NaN\",\"y\":\"NaN\"}", "{\"x\":null,\"y\":null}",
                    "{\"x\":2,\"y\":2.0}", "{\"x\":1.0,\"y\":null}"));
        INPUTS.put("core_long_boxes", List.of("{\"x\":9007199254740993,\"y\":9007199254740992}", "{\"x\":5,\"y\":5}", "{\"x\":null,\"y\":null}",
                "{\"x\":9223372036854775807,\"y\":9223372036854775806}"));
        INPUTS.put("core_float_boxes", List.of("{\"x\":16777217,\"y\":16777216}", "{\"x\":0.1,\"y\":0.1}", "{\"x\":0.0,\"y\":-0.0}",
                "{\"x\":\"NaN\",\"y\":\"NaN\"}"));
        // an answer of its type; a number spelled otherwise and a null; a value that is not of its type
        INPUTS.put("core_answer", List.of("{\"json\":\"{\\\"n\\\":7,\\\"label\\\":\\\"x\\\"}\"}",
                "{\"json\":\"{\\\"n\\\":7.0,\\\"label\\\":null}\"}", "{\"json\":\"{\\\"n\\\":\\\"seven\\\",\\\"label\\\":\\\"x\\\"}\"}"));
        String table = "\"x\":3.0,\"y\":1.5,\"s\":\"abmmyz\",\"level\":\"HIGH\",\"on\":true,\"tags\":{\"kind\":\"blue\"},";
        INPUTS.put("core_table", List.of(
                "{\"a\":6,\"b\":4," + table + "\"t\":\"abmmyz\",\"list\":[\"one\"],\"any\":\"plain\"}",
                "{\"a\":6,\"b\":4,\"x\":3.0,\"y\":1.5,\"s\":\"abmmyz\",\"level\":\"LOW\",\"on\":false,\"tags\":{},\"t\":null,\"list\":[\"one\"],\"any\":null}",
                // a remainder by zero; a list with no first item; a value that is not text
                "{\"a\":6,\"b\":0," + table + "\"t\":null,\"list\":[\"one\"],\"any\":\"plain\"}",
                "{\"a\":6,\"b\":4," + table + "\"t\":null,\"list\":[],\"any\":\"plain\"}",
                "{\"a\":6,\"b\":4," + table + "\"t\":null,\"list\":[\"one\"],\"any\":5}"));
        INPUTS.put("core_each", List.of("{\"items\":[\"a\",\"b\"]}", "{\"items\":[\"a\",\"bad\",\"c\"]}", "{\"items\":[]}"));
        INPUTS.put("core_int_boxes", List.of("{\"x\":3,\"y\":3.0}", "{\"x\":3,\"y\":4}", "{\"x\":null,\"y\":3}", "{\"x\":null,\"y\":null}"));
    }

    /** The runs made of each workflow, by name, and what was not run and why. */
    record Recorded(Map<String, List<String>> runs, List<String> notes) {}

    /**
     * Runs every pair with its inputs on the server and waits for the runs to end. A workflow the
     * compiler refuses is not run: the notes say which, and why.
     */
    static Recorded record(String base) {
        List<String> notes = new ArrayList<>();
        Map<String, List<String>> runs = new java.util.LinkedHashMap<>();
        List<Class<?>> hostable = new ArrayList<>();
        for (Class<?> type : WORKFLOWS) {
            try {
                for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                    if (spec.compiled(key -> null)) {
                        Compiler.compile(spec);
                    }
                }
                hostable.add(type);
            } catch (CompileRefusal refusal) {
                notes.add("the compiler refuses " + type.getSimpleName() + ": " + refusal.refusals().get(0));
            }
        }
        Class<?>[] workflows = hostable.toArray(new Class<?>[0]);
        HttpClient http = HttpClient.newHttpClient();
        try (LiveServer.Hosted hosted = LiveServer.get().conductor()) {
            Conductor conductor = hosted.conductor();
            conductor.workflows(workflows).settings(key -> key.endsWith(".threadCount") ? "4" : System.getProperty(key)).tasks(new Tasks())
                    .start();
            hosted.awaitDefinitions(workflows);
            List<String> ids = new ArrayList<>();
            for (Class<?> type : workflows) {
                for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                    String pair = spec.name.replace("_native", "");
                    for (String input : INPUTS.getOrDefault(pair, List.of())) {
                        String id = send(http, "POST", base + "/workflow/" + spec.name, input);
                        ids.add(id);
                        runs.computeIfAbsent(spec.name, name -> new ArrayList<>()).add(id);
                    }
                }
            }
            long deadline = System.nanoTime() + Duration.ofMinutes(5).toNanos();
            for (String id : ids) {
                while (true) {
                    Object status = Json.MAPPER.readValue(send(http, "GET", base + "/workflow/" + id + "?includeTasks=false", null), Map.class)
                            .get("status");
                    if (!"RUNNING".equals(status)) {
                        break;
                    }
                    if (System.nanoTime() > deadline) {
                        notes.add("a run of the rows did not end within 5 minutes: " + id);
                        break;
                    }
                    Thread.sleep(100);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
        return new Recorded(runs, notes);
    }

    private static String send(HttpClient http, String method, String url, String body) {
        try {
            HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url)).header("Content-Type", "application/json");
            HttpResponse<String> response = http.send(body == null ? request.GET().build()
                    : request.method(method, HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() >= 300) {
                throw new IllegalStateException(url + ": " + response.statusCode() + " " + response.body());
            }
            return response.body();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
