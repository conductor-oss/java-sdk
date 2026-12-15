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
package compiled;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import tools.jackson.databind.ObjectMapper;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.conductoross.conductor.sdk.Conductor.task;

/**
 * Workflows run twice, as native and as compiled, which must end alike: the same result, or the
 * same failure. Each has two methods with the same body: {@code nativeRun} and {@code compiledRun}.
 */
public final class Fixtures {

    private Fixtures() {}

    public static class Tasks {
        @WorkerTask("cf_greet")
        public String greet(@InputParam("name") String name) {
            return "Hello, " + name;
        }

        @WorkerTask("cf_shout")
        public String shout(@InputParam("text") String text) {
            return text.toUpperCase() + "!";
        }

        @WorkerTask("cf_book")
        public String book(@InputParam("carrier") String carrier, @InputParam("orderId") String orderId) {
            return carrier + ":" + orderId;
        }

        @WorkerTask("cf_echo")
        public String echo(@InputParam("text") String text) {
            return text;
        }

        /** Whatever it is given, as text: a list, a map, or a record as its fields. */
        @WorkerTask("cf_show")
        public String show(@InputParam("value") Object value) {
            return String.valueOf(value);
        }

        @WorkerTask("cf_count")
        public int count(@InputParam("text") String text) {
            return text == null ? -1 : text.length();
        }

        @WorkerTask("cf_total")
        public long total(@InputParam("count") long count) {
            return count * 2;
        }

        /** A JSON value as text, an object's keys in order: the order they arrive in is not part of the value. */
        @WorkerTask("cf_sorted")
        public String sorted(@InputParam("value") Object value) {
            return String.valueOf(sort(value));
        }

        private static Object sort(Object value) {
            if (value instanceof Map<?, ?> map) {
                Map<String, Object> byKey = new java.util.TreeMap<>();
                map.forEach((k, v) -> byKey.put(String.valueOf(k), sort(v)));
                return byKey;
            }
            if (value instanceof List<?> list) {
                return list.stream().map(Tasks::sort).toList();
            }
            return value;
        }

        /** Whatever JSON it is given: a worker of another team, whose output the code decodes. */
        @WorkerTask("cf_raw")
        @SuppressWarnings("unchecked")
        public Map<String, Object> raw(@InputParam("json") String json) throws Exception {
            return new ObjectMapper().readValue(json, Map.class);
        }

        @WorkerTask("cf_billing")
        public String billing() {
            return "billing";
        }

        @WorkerTask("cf_shipping")
        public String shipping() {
            return "shipping";
        }

        @WorkerTask("cf_mark")
        public String mark(@InputParam("mark") char mark) {
            return String.valueOf(mark);
        }

        @WorkerTask("cf_mark_boxed")
        public String markBoxed(@InputParam("mark") Character mark) {
            return String.valueOf(mark);
        }

        @WorkerTask("cf_grade")
        public char grade(@InputParam("text") String text) {
            return text.length() > 3 ? 'A' : 'B';
        }

        @WorkerTask("cf_badge")
        public String badge(@InputParam("badge") Badge badge) {
            return badge.mark() + badge.text();
        }

        @WorkerTask("cf_marks")
        public String marks(@InputParam("marks") List<Character> marks) {
            return String.valueOf(marks);
        }

        @WorkerTask(value = "cf_fail", retryCount = 0)
        public String fail(@InputParam("why") String why) {
            throw new IllegalStateException(why);
        }

        @WorkerTask("cf_price")
        public Priced price(@InputParam("line") Line line) {
            return new Priced(line.sku(), line.quantity() * line.price(), line.quantity() > 10);
        }

        /** The priced lines as text, read as the records they are (the order of a JSON object's keys is not part of it). */
        @WorkerTask("cf_summary")
        public String summary(@InputParam("priced") List<Priced> priced) {
            StringBuilder out = new StringBuilder();
            for (Priced p : priced) {
                out.append(p.sku()).append('=').append(p.total()).append(p.bulk() ? "* " : " ");
            }
            return out.toString().trim();
        }

        /** Fails on the text "bad", and says what it was given otherwise. */
        @WorkerTask(value = "cf_strict", retryCount = 0)
        public String strict(@InputParam("text") String text) {
            if ("bad".equals(text)) {
                throw new IllegalStateException("cannot take " + text);
            }
            return "took " + text;
        }
    }

    public record Line(String sku, int quantity, double price) {}

    public record Priced(String sku, double total, boolean bulk) {}

    public enum Region { EU, US, APAC }

    public record Order(String id, Region region, int weightKg, boolean express) {}

    public record Shipment(String carrier, String label, String delivery) {}

    public record Customer(String name, String tier) {}

    public record Badge(char mark, String text) {}

    public record Account(String id, Customer customer) {}

    // ------------------------------------------------------------------ calls, a sleep, a result

    public static class Hello {
        private final Tasks tasks;

        public Hello(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_hello_native")
        public String nativeRun(@InputParam("name") String name) {
            String greeting = tasks.greet(name);
            sleep(Duration.ofSeconds(1));
            return tasks.shout(greeting);
        }

        @Workflow(name = "cf_hello", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            String greeting = tasks.greet(name);
            sleep(Duration.ofSeconds(1));
            return tasks.shout(greeting);
        }
    }

    // ------------------------------------------------------------------ switch, if, switchOn, a record

    public static class Ship {
        private final Tasks tasks;

        public Ship(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_ship_native")
        public Shipment nativeRun(Order order) {
            String carrier = switch (order.region()) {
                case EU -> tasks.book("dhl", order.id());
                case US -> tasks.book("ups", order.id());
                default -> tasks.book("local post", order.id());
            };
            String label;
            if (order.weightKg() > 30) {
                label = tasks.book("freight", order.id());
            } else {
                label = tasks.book("parcel", order.id());
            }
            String delivery = switchOn("delivery_speed", order.express() ? "express" : "standard")
                    .when("express", () -> tasks.book("next day", order.id()))
                    .otherwise(() -> tasks.book("3 to 5 days", order.id()))
                    .get();
            return new Shipment(carrier, label, delivery);
        }

        @Workflow(name = "cf_ship", compiled = true)
        public Shipment compiledRun(Order order) {
            String carrier = switch (order.region()) {
                case EU -> tasks.book("dhl", order.id());
                case US -> tasks.book("ups", order.id());
                default -> tasks.book("local post", order.id());
            };
            String label;
            if (order.weightKg() > 30) {
                label = tasks.book("freight", order.id());
            } else {
                label = tasks.book("parcel", order.id());
            }
            String delivery = switchOn("delivery_speed", order.express() ? "express" : "standard")
                    .when("express", () -> tasks.book("next day", order.id()))
                    .otherwise(() -> tasks.book("3 to 5 days", order.id()))
                    .get();
            return new Shipment(carrier, label, delivery);
        }
    }

    // ------------------------------------------------------------------ doubles

    public record Rated(double rate, Double boxed, String label) {}

    /** A double is compared in the workflow, and passed on as it arrived: in a record, a list and the output. */
    public static class Doubles {
        private final Tasks tasks;

        public Doubles(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_doubles_native")
        public Rated nativeRun(@InputParam("rate") double rate) {
            String band = rate > 1.5 ? "high" : -rate < 0 ? "low" : "none";
            tasks.show(List.of(rate, band));
            tasks.show(Map.of("rate", rate));
            return new Rated(rate, rate, tasks.echo(band));
        }

        @Workflow(name = "cf_doubles", compiled = true)
        public Rated compiledRun(@InputParam("rate") double rate) {
            String band = rate > 1.5 ? "high" : -rate < 0 ? "low" : "none";
            tasks.show(List.of(rate, band));
            tasks.show(Map.of("rate", rate));
            return new Rated(rate, rate, tasks.echo(band));
        }
    }

    // ------------------------------------------------------------------ nulls, throws, early returns

    public static class Nulls {
        private final Tasks tasks;

        public Nulls(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_nulls_native")
        public String nativeRun(Account account) {
            String name = account.customer().name();
            if (account.id().equals("vip")) {
                return tasks.greet("dear " + name);
            }
            if (name.isEmpty()) {
                throw new IllegalArgumentException("no name for " + account.id());
            }
            return tasks.greet(name);
        }

        @Workflow(name = "cf_nulls", compiled = true)
        public String compiledRun(Account account) {
            String name = account.customer().name();
            if (account.id().equals("vip")) {
                return tasks.greet("dear " + name);
            }
            if (name.isEmpty()) {
                throw new IllegalArgumentException("no name for " + account.id());
            }
            return tasks.greet(name);
        }
    }

    // ------------------------------------------------------------------ arithmetic, ==, a failing task

    public static class Values {
        private final Tasks tasks;

        public Values(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_values_native")
        public String nativeRun(@InputParam("text") String text, @InputParam("times") int times) {
            int n = tasks.count(text);
            int big = n * times * 1_000_000;
            if (big < 0) {
                return tasks.echo("overflow " + big);
            }
            if (times == 0) {
                return tasks.fail("zero times for " + text);
            }
            return tasks.echo("n=" + n + " big=" + big + " ratio=" + (n / times));
        }

        @Workflow(name = "cf_values", compiled = true)
        public String compiledRun(@InputParam("text") String text, @InputParam("times") int times) {
            int n = tasks.count(text);
            int big = n * times * 1_000_000;
            if (big < 0) {
                return tasks.echo("overflow " + big);
            }
            if (times == 0) {
                return tasks.fail("zero times for " + text);
            }
            return tasks.echo("n=" + n + " big=" + big + " ratio=" + (n / times));
        }
    }

    // ------------------------------------------------------------------ results from outside the code

    public record Flag(boolean on, int n, Region region, String label) {}

    public static class Outside {
        private final Tasks tasks;

        public Outside(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_outside_native")
        public String nativeRun(@InputParam("json") String json) {
            Flag f = task("cf_raw").input("json", json).as(Flag.class);
            if (f.on()) {
                return tasks.echo("on n=" + f.n() + " region=" + f.region() + " label=" + f.label());
            }
            return tasks.echo("off n=" + f.n());
        }

        @Workflow(name = "cf_outside", compiled = true)
        public String compiledRun(@InputParam("json") String json) {
            Flag f = task("cf_raw").input("json", json).as(Flag.class);
            if (f.on()) {
                return tasks.echo("on n=" + f.n() + " region=" + f.region() + " label=" + f.label());
            }
            return tasks.echo("off n=" + f.n());
        }
    }

    // ------------------------------------------------------------------ switches Java writes oddly

    public static class Switches {
        private final Tasks tasks;

        public Switches(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_switches_native")
        public String nativeRun(@InputParam("key") String key, @InputParam("level") int level, @InputParam("divisor") int divisor) {
            String first = switch (key) {
                case "Aa" -> tasks.echo("Aa");
                case "BB" -> tasks.echo("BB");
                case "é世" -> tasks.echo("unicode ${not} an expression");
                default -> "other";
            };
            String trail = "";
            switch (level) {
                case 1:
                    trail = trail + tasks.echo("one");
                case 2:
                    trail = trail + tasks.echo("two");
                    break;
                default:
                    trail = "none";
            }
            if (level > 0 && tasks.count(key) > 1) {
                if (divisor == 7) {
                    return tasks.echo("early " + first);
                }
                trail = trail + "/" + (100 / divisor);
            }
            return tasks.echo(first + " " + trail);
        }

        @Workflow(name = "cf_switches", compiled = true)
        public String compiledRun(@InputParam("key") String key, @InputParam("level") int level, @InputParam("divisor") int divisor) {
            String first = switch (key) {
                case "Aa" -> tasks.echo("Aa");
                case "BB" -> tasks.echo("BB");
                case "é世" -> tasks.echo("unicode ${not} an expression");
                default -> "other";
            };
            String trail = "";
            switch (level) {
                case 1:
                    trail = trail + tasks.echo("one");
                case 2:
                    trail = trail + tasks.echo("two");
                    break;
                default:
                    trail = "none";
            }
            if (level > 0 && tasks.count(key) > 1) {
                if (divisor == 7) {
                    return tasks.echo("early " + first);
                }
                trail = trail + "/" + (100 / divisor);
            }
            return tasks.echo(first + " " + trail);
        }
    }

    // ------------------------------------------------------------------ switchOn cases, and list indexes

    /**
     * Cases that are method references to tasks, and one lambda serving several cases.
     */
    public static class SwitchOnCases {
        private final Tasks tasks;

        public SwitchOnCases(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_switch_on_native")
        public String nativeRun(@InputParam("team") String team) {
            String routed = switchOn("route", team).when("billing", tasks::billing).when("shipping", tasks::shipping)
                    .otherwise(() -> "nobody").get();
            Functions.CaseBody<String> person = () -> tasks.echo("person for " + team);
            String assigned = switchOn("assign", team).when("billing", person).when("shipping", person)
                    .otherwise(() -> "none").get();
            return tasks.echo(routed + " / " + assigned);
        }

        @Workflow(name = "cf_switch_on", compiled = true)
        public String compiledRun(@InputParam("team") String team) {
            String routed = switchOn("route", team).when("billing", tasks::billing).when("shipping", tasks::shipping)
                    .otherwise(() -> "nobody").get();
            Functions.CaseBody<String> person = () -> tasks.echo("person for " + team);
            String assigned = switchOn("assign", team).when("billing", person).when("shipping", person)
                    .otherwise(() -> "none").get();
            return tasks.echo(routed + " / " + assigned);
        }
    }

    // ------------------------------------------------------------------ booleans set in branches

    public record Paged(String text, boolean paged, boolean long_) {}

    /**
     * A boolean that two arms set to constants: the JVM keeps it as 1 or 0, and the arms meet in a
     * workflow variable, which is read where Java passes it as a boolean: an output true or false,
     * as the native run gives, not 1 or 0.
     */
    public static class Flags {
        private final Tasks tasks;

        public Flags(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_flags_native")
        public Paged nativeRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            boolean paged = false;
            if (n > 3) {
                tasks.echo("page " + text);
                paged = true;
            }
            return new Paged(text, paged, n > 5);
        }

        @Workflow(name = "cf_flags", compiled = true)
        public Paged compiledRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            boolean paged = false;
            if (n > 3) {
                tasks.echo("page " + text);
                paged = true;
            }
            return new Paged(text, paged, n > 5);
        }

        @Workflow(name = "cf_flag_native")
        public boolean nativeIs(@InputParam("text") String text) {
            boolean big = false;
            if (tasks.count(text) > 3) {
                tasks.echo("big " + text);
                big = true;
            }
            return big;
        }

        @Workflow(name = "cf_flag", compiled = true)
        public boolean compiledIs(@InputParam("text") String text) {
            boolean big = false;
            if (tasks.count(text) > 3) {
                tasks.echo("big " + text);
                big = true;
            }
            return big;
        }

        @Workflow(name = "cf_flag_const_native")
        public boolean nativeTrue(@InputParam("text") String text) {
            tasks.echo(text);
            return true;
        }

        @Workflow(name = "cf_flag_const", compiled = true)
        public boolean compiledTrue(@InputParam("text") String text) {
            tasks.echo(text);
            return true;
        }
    }

    // ------------------------------------------------------------------ chars set in branches

    public record Graded(String text, char grade, char mark) {}

    /** A char is an int to the JVM too: the output is the character, as the native run gives. */
    public static class Chars {
        private final Tasks tasks;

        public Chars(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_chars_native")
        public Graded nativeRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            char grade = 'B';
            if (n > 3) {
                tasks.echo("top " + text);
                grade = 'A';
            }
            return new Graded(text, grade, 'x');
        }

        @Workflow(name = "cf_chars", compiled = true)
        public Graded compiledRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            char grade = 'B';
            if (n > 3) {
                tasks.echo("top " + text);
                grade = 'A';
            }
            return new Graded(text, grade, 'x');
        }

        @Workflow(name = "cf_chartext_native")
        public String nativeText(@InputParam("text") String text) {
            char grade = 'B';
            boolean big = false;
            if (tasks.count(text) > 3) {
                tasks.echo("top " + text);
                grade = 'A';
                big = true;
            }
            return tasks.echo("grade " + grade + ", big " + big);
        }

        @Workflow(name = "cf_chartext", compiled = true)
        public String compiledText(@InputParam("text") String text) {
            char grade = 'B';
            boolean big = false;
            if (tasks.count(text) > 3) {
                tasks.echo("top " + text);
                grade = 'A';
                big = true;
            }
            return tasks.echo("grade " + grade + ", big " + big);
        }

        @Workflow(name = "cf_char_native")
        public char nativeGrade(@InputParam("text") String text) {
            char grade = 'B';
            if (tasks.count(text) > 3) {
                tasks.echo("top " + text);
                grade = 'A';
            }
            return grade;
        }

        @Workflow(name = "cf_char", compiled = true)
        public char compiledGrade(@InputParam("text") String text) {
            char grade = 'B';
            if (tasks.count(text) > 3) {
                tasks.echo("top " + text);
                grade = 'A';
            }
            return grade;
        }
    }

    /**
     * Chars passed to tasks: the JVM holds a char as its code, and each task is passed the
     * character, as the native run passes it.
     */
    public static class CharInputs {
        private final Tasks tasks;

        public CharInputs(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_char_inputs_native")
        public Character nativeRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            char set;
            if (n > 3) {
                set = 'A';
            } else {
                set = 'B';
            }
            tasks.mark(set);
            Character boxed;
            if (n > 3) {
                boxed = 'A';
            } else {
                boxed = 'B';
            }
            tasks.markBoxed(boxed);
            Character maybe = n > 3 ? null : 'A';
            tasks.markBoxed(maybe);
            tasks.mark('A');
            char graded = tasks.grade(text);
            tasks.mark(graded);
            char either = n > 2 ? graded : 'C';
            tasks.mark(either);
            tasks.mark((char) ('A' + 2)); // javac folds it to the literal
            return boxed;
        }

        @Workflow(name = "cf_char_inputs", compiled = true)
        public Character compiledRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            char set;
            if (n > 3) {
                set = 'A';
            } else {
                set = 'B';
            }
            tasks.mark(set);
            Character boxed;
            if (n > 3) {
                boxed = 'A';
            } else {
                boxed = 'B';
            }
            tasks.markBoxed(boxed);
            Character maybe = n > 3 ? null : 'A';
            tasks.markBoxed(maybe);
            tasks.mark('A');
            char graded = tasks.grade(text);
            tasks.mark(graded);
            char either = n > 2 ? graded : 'C';
            tasks.mark(either);
            tasks.mark((char) ('A' + 2)); // javac folds it to the literal
            return boxed;
        }
    }

    /**
     * A char a task returned, in an object, in a list and as the workflow's output: each is the
     * character, as the native run has it.
     */
    public static class ComputedChars {
        private final Tasks tasks;

        public ComputedChars(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_computed_chars_native")
        public char nativeRun(@InputParam("text") String text) {
            char grade = tasks.grade(text);
            tasks.badge(new Badge(grade, text));
            tasks.marks(List.of(grade, 'A'));
            return grade;
        }

        @Workflow(name = "cf_computed_chars", compiled = true)
        public char compiledRun(@InputParam("text") String text) {
            char grade = tasks.grade(text);
            tasks.badge(new Badge(grade, text));
            tasks.marks(List.of(grade, 'A'));
            return grade;
        }
    }

    /** An index the list may not have: Java throws, and so the compiled run fails, before the server reads it. */
    public static class Indexes {
        private final Tasks tasks;

        public Indexes(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_indexes_native")
        public String nativeRun(@InputParam("items") List<String> items) {
            String first = tasks.echo(items.get(0));
            return tasks.echo(first + " " + items.get(2));
        }

        @Workflow(name = "cf_indexes", compiled = true)
        public String compiledRun(@InputParam("items") List<String> items) {
            String first = tasks.echo(items.get(0));
            return tasks.echo(first + " " + items.get(2));
        }
    }

    // ------------------------------------------------------------------ names and text computed in code

    public static class Computed {
        @Workflow(name = "cf_computed_native")
        public String nativeRun(@InputParam("kind") String kind, @InputParam("text") String text, @InputParam("rate") double rate) {
            String out = task("cf_" + kind).input("text", text).as(String.class);
            String band = rate * 2 > 10 ? "high" : "low";
            return task("cf_echo").input("text", out + " rate " + band + " kind=" + kind).as(String.class);
        }

        @Workflow(name = "cf_computed", compiled = true)
        public String compiledRun(@InputParam("kind") String kind, @InputParam("text") String text, @InputParam("rate") double rate) {
            String out = task("cf_" + kind).input("text", text).as(String.class);
            String band = rate * 2 > 10 ? "high" : "low";
            return task("cf_echo").input("text", out + " rate " + band + " kind=" + kind).as(String.class);
        }
    }

    // ------------------------------------------------------------------ a failure where Java computes it

    public static class Ordering {
        private final Tasks tasks;

        public Ordering(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_order_native")
        public String nativeRun(@InputParam("total") int total, @InputParam("count") int count, @InputParam("text") String text) {
            int ratio = total / count;
            boolean empty = text.isEmpty();
            String before = tasks.echo("before");
            return tasks.echo(before + " " + ratio + " " + empty);
        }

        @Workflow(name = "cf_order", compiled = true)
        public String compiledRun(@InputParam("total") int total, @InputParam("count") int count, @InputParam("text") String text) {
            int ratio = total / count;
            boolean empty = text.isEmpty();
            String before = tasks.echo("before");
            return tasks.echo(before + " " + ratio + " " + empty);
        }
    }

    // ------------------------------------------------------------------ a loop, a fork, a dynamic fork

    /** forEach: one task per item, one after another (a DO_WHILE over the list). */
    public static class EachItem {
        private final Tasks tasks;

        public EachItem(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_for_each_native")
        public String nativeRun(@InputParam("words") List<String> words, @InputParam("lines") List<Line> lines) {
            List<String> taken = forEach("take_each", words, tasks::strict);
            List<Priced> priced = forEach(lines, tasks::price);
            return tasks.show(taken) + " " + taken.size() + " " + tasks.summary(priced);
        }

        @Workflow(name = "cf_for_each", compiled = true)
        public String compiledRun(@InputParam("words") List<String> words, @InputParam("lines") List<Line> lines) {
            List<String> taken = forEach("take_each", words, tasks::strict);
            List<Priced> priced = forEach(lines, tasks::price);
            return tasks.show(taken) + " " + taken.size() + " " + tasks.summary(priced);
        }
    }

    /** async and join: branches that run at once (a FORK_JOIN), one of them deciding, one calling nothing. */
    public static class Branches {
        private final Tasks tasks;

        public Branches(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_fork_native")
        public String nativeRun(@InputParam("name") String name, @InputParam("loud") boolean loud) {
            Future<String> greeting = async(() -> tasks.greet(name));
            Future<Integer> length = async(() -> {
                String text = loud ? tasks.shout(name) : tasks.echo(name);
                return tasks.count(text);
            });
            Future<String> fixed = async(() -> "no task");
            join(greeting, length, fixed);
            return tasks.echo(greeting.resultNow() + " / " + length.resultNow() + " / " + fixed.resultNow());
        }

        @Workflow(name = "cf_fork", compiled = true)
        public String compiledRun(@InputParam("name") String name, @InputParam("loud") boolean loud) {
            Future<String> greeting = async(() -> tasks.greet(name));
            Future<Integer> length = async(() -> {
                String text = loud ? tasks.shout(name) : tasks.echo(name);
                return tasks.count(text);
            });
            Future<String> fixed = async(() -> "no task");
            join(greeting, length, fixed);
            return tasks.echo(greeting.resultNow() + " / " + length.resultNow() + " / " + fixed.resultNow());
        }
    }

    /** fanOut: one task per item, all at once (a FORK_JOIN_DYNAMIC), by a lambda and by a method reference. */
    public static class FanOut {
        private final Tasks tasks;

        public FanOut(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_fan_out_native")
        public String nativeRun(@InputParam("ids") List<String> ids, @InputParam("carrier") String carrier,
                @InputParam("lines") List<Line> lines) {
            List<String> booked = fanOut("book_each", ids, id -> tasks.book(carrier, id));
            List<Priced> priced = fanOut(lines, tasks::price);
            return tasks.show(booked) + " " + booked.size() + " " + tasks.summary(priced);
        }

        @Workflow(name = "cf_fan_out", compiled = true)
        public String compiledRun(@InputParam("ids") List<String> ids, @InputParam("carrier") String carrier,
                @InputParam("lines") List<Line> lines) {
            List<String> booked = fanOut("book_each", ids, id -> tasks.book(carrier, id));
            List<Priced> priced = fanOut(lines, tasks::price);
            return tasks.show(booked) + " " + booked.size() + " " + tasks.summary(priced);
        }
    }

    /** A branch whose task fails, and a branch that reads a value that is null. */
    /**
     * Branches that fail, where the one written first fails last: a compiled run fails with the
     * failure of the branch written first, and every branch runs to its own end (the
     * specification's fork). A native run fails with the failure the server sees first.
     */
    public static class ForkOrder {
        private final Tasks tasks;

        public ForkOrder(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_fork_order_tasks_native")
        public String nativeTasks(@InputParam("word") String word) {
            Future<String> first = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.fail("first " + word);
            });
            Future<String> second = async(() -> tasks.fail("second " + word));
            join(first, second);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_tasks", compiled = true)
        public String tasks(@InputParam("word") String word) {
            Future<String> first = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.fail("first " + word);
            });
            Future<String> second = async(() -> tasks.fail("second " + word));
            join(first, second);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_join_native")
        public String nativeJoinOrder(@InputParam("word") String word) {
            Future<String> first = async(() -> tasks.fail("first " + word));
            Future<String> second = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.fail("second " + word);
            });
            join(second, first);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_join", compiled = true)
        public String joinOrder(@InputParam("word") String word) {
            Future<String> first = async(() -> tasks.fail("first " + word));
            Future<String> second = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.fail("second " + word);
            });
            join(second, first);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_code_native")
        public String nativeCode(@InputParam("word") String word, @InputParam("customer") Customer customer) {
            Future<String> first = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.echo(customer.tier());
            });
            Future<String> second = async(() -> tasks.fail("second " + word));
            join(first, second);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_code", compiled = true)
        public String code(@InputParam("word") String word, @InputParam("customer") Customer customer) {
            Future<String> first = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.echo(customer.tier());
            });
            Future<String> second = async(() -> tasks.fail("second " + word));
            join(first, second);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_to_the_end_native")
        public String nativeToTheEnd(@InputParam("word") String word) {
            Future<String> first = async(() -> {
                String failed = tasks.fail("first " + word);
                return tasks.shout(failed);
            });
            Future<String> second = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.echo(word);
            });
            join(first, second);
            return first.resultNow() + second.resultNow();
        }

        @Workflow(name = "cf_fork_order_to_the_end", compiled = true)
        public String toTheEnd(@InputParam("word") String word) {
            Future<String> first = async(() -> {
                String failed = tasks.fail("first " + word);
                return tasks.shout(failed);
            });
            Future<String> second = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.echo(word);
            });
            join(first, second);
            return first.resultNow() + second.resultNow();
        }
    }

    public static class BranchFails {
        private final Tasks tasks;

        public BranchFails(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_fork_fails_native")
        public String nativeRun(@InputParam("word") String word, @InputParam("customer") Customer customer) {
            Future<String> greeting = async(() -> tasks.greet(word));
            Future<String> strict = async(() -> tasks.strict(word));
            Future<String> tier = async(() -> tasks.echo(customer.tier()));
            join(greeting, strict, tier);
            return greeting.resultNow() + " / " + strict.resultNow() + " / " + tier.resultNow();
        }

        @Workflow(name = "cf_fork_fails", compiled = true)
        public String compiledRun(@InputParam("word") String word, @InputParam("customer") Customer customer) {
            Future<String> greeting = async(() -> tasks.greet(word));
            Future<String> strict = async(() -> tasks.strict(word));
            Future<String> tier = async(() -> tasks.echo(customer.tier()));
            join(greeting, strict, tier);
            return greeting.resultNow() + " / " + strict.resultNow() + " / " + tier.resultNow();
        }
    }

    /** A dynamic fork one of whose tasks fails. */
    public static class FanOutFails {
        private final Tasks tasks;

        public FanOutFails(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_fan_out_fails_native")
        public String nativeRun(@InputParam("words") List<String> words) {
            return tasks.show(fanOut("take_all", words, tasks::strict));
        }

        @Workflow(name = "cf_fan_out_fails", compiled = true)
        public String compiledRun(@InputParam("words") List<String> words) {
            return tasks.show(fanOut("take_all", words, tasks::strict));
        }
    }

    /** Branches that hold a fork of their own, a loop, a dynamic fork and a timer. */
    public static class Nested {
        private final Tasks tasks;

        public Nested(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_nested_native")
        public String nativeRun(@InputParam("name") String name, @InputParam("words") List<String> words) {
            Future<String> both = async(() -> {
                Future<String> greeting = async(() -> tasks.greet(name));
                Future<String> loud = async(() -> tasks.shout(name));
                join(greeting, loud);
                return tasks.echo(greeting.resultNow() + " " + loud.resultNow());
            });
            Future<List<String>> inTurn = async(() -> forEach(words, tasks::strict));
            Future<List<String>> atOnce = async(() -> fanOut(words, word -> tasks.book(name, word)));
            Future<String> later = async(() -> {
                sleep(Duration.ofSeconds(1));
                return tasks.echo("later");
            });
            join(both, inTurn, atOnce, later);
            return tasks.show(inTurn.resultNow()) + " " + tasks.show(atOnce.resultNow()) + " " + both.resultNow() + " "
                    + later.resultNow();
        }

        @Workflow(name = "cf_nested", compiled = true)
        public String compiledRun(@InputParam("name") String name, @InputParam("words") List<String> words) {
            Future<String> both = async(() -> {
                Future<String> greeting = async(() -> tasks.greet(name));
                Future<String> loud = async(() -> tasks.shout(name));
                join(greeting, loud);
                return tasks.echo(greeting.resultNow() + " " + loud.resultNow());
            });
            Future<List<String>> inTurn = async(() -> forEach(words, tasks::strict));
            Future<List<String>> atOnce = async(() -> fanOut(words, word -> tasks.book(name, word)));
            Future<String> later = async(() -> {
                sleep(Duration.ofSeconds(1));
                return tasks.echo("later");
            });
            join(both, inTurn, atOnce, later);
            return tasks.show(inTurn.resultNow()) + " " + tasks.show(atOnce.resultNow()) + " " + both.resultNow() + " "
                    + later.resultNow();
        }
    }
}
