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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import com.fasterxml.jackson.annotation.JsonAlias;
import tools.jackson.databind.ObjectMapper;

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

        @WorkerTask("cf_count")
        public int count(@InputParam("text") String text) {
            return text == null ? -1 : text.length();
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

        @WorkerTask("cf_tagged")
        public String tagged(@InputParam("tagged") Tagged tagged) {
            return String.valueOf(tagged);
        }

        @WorkerTask("cf_names")
        public String names(@InputParam("names") List<String> names) {
            return String.valueOf(names);
        }

        @WorkerTask(value = "cf_fail", retryCount = 0)
        public String fail(@InputParam("why") String why) {
            throw new IllegalStateException(why);
        }
    }

    public enum Region { EU, US, APAC }

    public record Order(String id, Region region, int weightKg, boolean express) {}

    public record Shipment(String carrier, String label, String delivery) {}

    public record Customer(String name, String tier) {}

    public record Badge(char mark, String text) {}

    public record Tagged(String id, List<String> tags) {}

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

    // ------------------------------------------------------------------ a regex: glue decides

    public static class Glue {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final Tasks tasks;

        public Glue(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_glue_native")
        public String nativeRun(@InputParam("text") String text) {
            String reply = tasks.echo(text);
            Matcher m = CODE.matcher(reply);
            if (m.find()) {
                return tasks.shout(m.group(1));
            }
            return tasks.greet("no code in " + reply);
        }

        @Workflow(name = "cf_glue", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String reply = tasks.echo(text);
            Matcher m = CODE.matcher(reply);
            if (m.find()) {
                return tasks.shout(m.group(1));
            }
            return tasks.greet("no code in " + reply);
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
            String same = text == "literal" ? "same" : "different";
            if (big < 0) {
                return tasks.echo("overflow " + big + " " + same);
            }
            if (times == 0) {
                return tasks.fail("zero times for " + text);
            }
            return tasks.echo("n=" + n + " big=" + big + " ratio=" + (n / times) + " " + same);
        }

        @Workflow(name = "cf_values", compiled = true)
        public String compiledRun(@InputParam("text") String text, @InputParam("times") int times) {
            int n = tasks.count(text);
            int big = n * times * 1_000_000;
            String same = text == "literal" ? "same" : "different";
            if (big < 0) {
                return tasks.echo("overflow " + big + " " + same);
            }
            if (times == 0) {
                return tasks.fail("zero times for " + text);
            }
            return tasks.echo("n=" + n + " big=" + big + " ratio=" + (n / times) + " " + same);
        }
    }

    // ------------------------------------------------------------------ results from outside the code

    public record Flag(boolean on, int n, Region region, String label) {}

    public record Norm(String v) {
        public Norm {
            v = v == null ? null : v.trim();
        }
    }

    public record Aliased(@JsonAlias("nm") String name) {}

    public static class Outside {
        private final Tasks tasks;

        public Outside(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_outside_native")
        public String nativeRun(@InputParam("json") String json) {
            Flag f = task("cf_raw").input("json", json).as(Flag.class);
            Norm norm = task("cf_raw").ref("norm").input("json", "{\"v\": \"  padded  \"}").as(Norm.class);
            Aliased a = task("cf_raw").ref("alias").input("json", "{\"nm\": \"aka\"}").as(Aliased.class);
            if (f.on()) {
                return tasks.echo("on n=" + f.n() + " region=" + f.region() + " label=" + f.label() + " v=[" + norm.v() + "] a=" + a.name());
            }
            return tasks.echo("off n=" + f.n() + " " + f + " v=" + norm.v().length());
        }

        @Workflow(name = "cf_outside", compiled = true)
        public String compiledRun(@InputParam("json") String json) {
            Flag f = task("cf_raw").input("json", json).as(Flag.class);
            Norm norm = task("cf_raw").ref("norm").input("json", "{\"v\": \"  padded  \"}").as(Norm.class);
            Aliased a = task("cf_raw").ref("alias").input("json", "{\"nm\": \"aka\"}").as(Aliased.class);
            if (f.on()) {
                return tasks.echo("on n=" + f.n() + " region=" + f.region() + " label=" + f.label() + " v=[" + norm.v() + "] a=" + a.name());
            }
            return tasks.echo("off n=" + f.n() + " " + f + " v=" + norm.v().length());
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
     * Cases that are method references to tasks; one lambda serving several cases, then a step only
     * Java computes (a glue task, which counts the calls the code made to get there).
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
            return tasks.echo(routed + " / " + assigned.toUpperCase(Locale.ROOT).replaceAll("[AEIOU]", ""));
        }

        @Workflow(name = "cf_switch_on", compiled = true)
        public String compiledRun(@InputParam("team") String team) {
            String routed = switchOn("route", team).when("billing", tasks::billing).when("shipping", tasks::shipping)
                    .otherwise(() -> "nobody").get();
            Functions.CaseBody<String> person = () -> tasks.echo("person for " + team);
            String assigned = switchOn("assign", team).when("billing", person).when("shipping", person)
                    .otherwise(() -> "none").get();
            return tasks.echo(routed + " / " + assigned.toUpperCase(Locale.ROOT).replaceAll("[AEIOU]", ""));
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
            // chars Java computes: the task is passed the character all the same
            tasks.mark((char) (n + 63));
            tasks.mark(n > 3 ? (char) (n + 63) : 'Z');
            int code = tasks.count(text);
            tasks.mark((char) code);
            tasks.mark((char) (code * 20));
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
            // chars Java computes: the task is passed the character all the same
            tasks.mark((char) (n + 63));
            tasks.mark(n > 3 ? (char) (n + 63) : 'Z');
            int code = tasks.count(text);
            tasks.mark((char) code);
            tasks.mark((char) (code * 20));
            tasks.mark((char) ('A' + 2)); // javac folds it to the literal
            return boxed;
        }
    }

    /**
     * A char Java computes, in an object, in a list and as the workflow's output: each is the
     * character, as the native run has it.
     */
    public static class ComputedChars {
        private final Tasks tasks;

        public ComputedChars(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_computed_chars_native")
        public char nativeRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            tasks.badge(new Badge((char) (n + 63), text));
            tasks.marks(List.of((char) (n + 63), 'A'));
            return (char) (n + 63);
        }

        @Workflow(name = "cf_computed_chars", compiled = true)
        public char compiledRun(@InputParam("text") String text) {
            int n = tasks.count(text);
            tasks.badge(new Badge((char) (n + 63), text));
            tasks.marks(List.of((char) (n + 63), 'A'));
            return (char) (n + 63);
        }
    }

    /** A negative index: Java throws, where the server's JSONPath reads [-1] as the last element. */
    public static class Indexes {
        private final Tasks tasks;

        public Indexes(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cf_indexes_native")
        public String nativeRun(@InputParam("items") List<String> items) {
            String first = tasks.echo(items.get(0));
            return tasks.echo(first + " " + items.get(-1));
        }

        @Workflow(name = "cf_indexes", compiled = true)
        public String compiledRun(@InputParam("items") List<String> items) {
            String first = tasks.echo(items.get(0));
            return tasks.echo(first + " " + items.get(-1));
        }
    }

    // ------------------------------------------------------------------ names and text computed in code

    public static class Computed {
        @Workflow(name = "cf_computed_native")
        public String nativeRun(@InputParam("kind") String kind, @InputParam("text") String text, @InputParam("rate") double rate) {
            String out = task("cf_" + kind).input("text", text).as(String.class);
            Order o = new Order(text, Region.EU, 3, false);
            return task("cf_echo").input("text", out + " rate=" + (rate * 2) + " order=" + o).as(String.class);
        }

        @Workflow(name = "cf_computed", compiled = true)
        public String compiledRun(@InputParam("kind") String kind, @InputParam("text") String text, @InputParam("rate") double rate) {
            String out = task("cf_" + kind).input("text", text).as(String.class);
            Order o = new Order(text, Region.EU, 3, false);
            return task("cf_echo").input("text", out + " rate=" + (rate * 2) + " order=" + o).as(String.class);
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

    // ------------------------------------------------------------------ a try block or a loop only Java runs

    public static class Skipped {
        private final Tasks tasks;

        public Skipped(Tasks tasks) {
            this.tasks = tasks;
        }

        static void atMostTwo(int i) {
            if (i > 1) {
                throw new IllegalStateException("too many");
            }
        }

        @Workflow(name = "cf_skipped_catch_native")
        public String nativeCatch(@InputParam("s") String s) {
            boolean ok = true;
            try {
                Integer.parseInt(s);
            } catch (NumberFormatException e) {
                ok = false;
            }
            if (ok) {
                return tasks.echo("number");
            }
            return tasks.shout("text");
        }

        @Workflow(name = "cf_skipped_catch", compiled = true)
        public String compiledCatch(@InputParam("s") String s) {
            boolean ok = true;
            try {
                Integer.parseInt(s);
            } catch (NumberFormatException e) {
                ok = false;
            }
            if (ok) {
                return tasks.echo("number");
            }
            return tasks.shout("text");
        }

        @Workflow(name = "cf_skipped_other_catch_native")
        public String nativeOtherCatch(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } catch (IllegalStateException e) {
                s = "caught";
            }
            return tasks.echo("after " + s);
        }

        @Workflow(name = "cf_skipped_other_catch", compiled = true)
        public String compiledOtherCatch(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } catch (IllegalStateException e) {
                s = "caught";
            }
            return tasks.echo("after " + s);
        }

        @Workflow(name = "cf_skipped_finally_native")
        public String nativeFinally(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
            } finally {
                v++;
            }
            return tasks.echo("v" + v);
        }

        @Workflow(name = "cf_skipped_finally", compiled = true)
        public String compiledFinally(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
            } finally {
                v++;
            }
            return tasks.echo("v" + v);
        }

        @Workflow(name = "cf_skipped_list_native")
        public String nativeList(@InputParam("n") int n) {
            List<String> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                items.add("x");
            }
            return tasks.names(items);
        }

        @Workflow(name = "cf_skipped_list", compiled = true)
        public String compiledList(@InputParam("n") int n) {
            List<String> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                items.add("x");
            }
            return tasks.names(items);
        }

        @Workflow(name = "cf_skipped_map_native")
        public String nativeMap(@InputParam("n") int n) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("k0", "v");
            int i = 0;
            while (i < n) {
                i++;
                m.put("k" + i, "v");
            }
            return tasks.echo("size " + m.size());
        }

        @Workflow(name = "cf_skipped_map", compiled = true)
        public String compiledMap(@InputParam("n") int n) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("k0", "v");
            int i = 0;
            while (i < n) {
                i++;
                m.put("k" + i, "v");
            }
            return tasks.echo("size " + m.size());
        }

        @Workflow(name = "cf_skipped_empty_native")
        public String nativeEmpty(@InputParam("n") int n) {
            List<String> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                items.add("x");
            }
            if (items.isEmpty()) {
                return tasks.echo("none");
            }
            return tasks.shout("some");
        }

        @Workflow(name = "cf_skipped_empty", compiled = true)
        public String compiledEmpty(@InputParam("n") int n) {
            List<String> items = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                items.add("x");
            }
            if (items.isEmpty()) {
                return tasks.echo("none");
            }
            return tasks.shout("some");
        }

        @Workflow(name = "cf_skipped_helper_native")
        public String nativeHelper(@InputParam("n") int n) {
            for (int i = 0; i < n; i++) {
                atMostTwo(i);
            }
            return tasks.echo("after");
        }

        @Workflow(name = "cf_skipped_helper", compiled = true)
        public String compiledHelper(@InputParam("n") int n) {
            for (int i = 0; i < n; i++) {
                atMostTwo(i);
            }
            return tasks.echo("after");
        }

        @Workflow(name = "cf_skipped_counter_native")
        public String nativeCounter(@InputParam("n") int n) {
            int count = 0;
            for (int i = 0; i < n; i++) {
                count++;
            }
            if (count > 2) {
                return tasks.shout("big");
            }
            return tasks.echo("small");
        }

        @Workflow(name = "cf_skipped_counter", compiled = true)
        public String compiledCounter(@InputParam("n") int n) {
            int count = 0;
            for (int i = 0; i < n; i++) {
                count++;
            }
            if (count > 2) {
                return tasks.shout("big");
            }
            return tasks.echo("small");
        }

        @Workflow(name = "cf_skipped_held_untouched_native")
        public String nativeHeldUntouched(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Tagged tagged = new Tagged("x1", tags);
            int sum = 0;
            for (int i = 0; i < n; i++) {
                sum += i;
            }
            tasks.echo("sum " + sum);
            return tasks.tagged(tagged);
        }

        @Workflow(name = "cf_skipped_held_untouched", compiled = true)
        public String compiledHeldUntouched(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Tagged tagged = new Tagged("x1", tags);
            int sum = 0;
            for (int i = 0; i < n; i++) {
                sum += i;
            }
            tasks.echo("sum " + sum);
            return tasks.tagged(tagged);
        }

        @Workflow(name = "cf_skipped_resource_native")
        public String nativeResource(@InputParam("s") String s) {
            String t;
            try (java.io.StringReader r = new java.io.StringReader(s)) {
                if (s.startsWith("c")) {
                    r.close();
                }
                t = "" + (char) r.read() + Integer.parseInt(s.substring(1));
            } catch (java.io.IOException e) {
                t = "io";
            }
            return tasks.echo(t);
        }

        @Workflow(name = "cf_skipped_resource", compiled = true)
        public String compiledResource(@InputParam("s") String s) {
            String t;
            try (java.io.StringReader r = new java.io.StringReader(s)) {
                if (s.startsWith("c")) {
                    r.close();
                }
                t = "" + (char) r.read() + Integer.parseInt(s.substring(1));
            } catch (java.io.IOException e) {
                t = "io";
            }
            return tasks.echo(t);
        }

        @Workflow(name = "cf_skipped_rethrow_native")
        public String nativeRethrow(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
                throw e;
            }
            return tasks.echo("v" + v);
        }

        @Workflow(name = "cf_skipped_rethrow", compiled = true)
        public String compiledRethrow(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
                throw e;
            }
            return tasks.echo("v" + v);
        }
    }
}
