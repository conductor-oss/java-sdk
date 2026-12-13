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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What the compiler writes for a workflow method, and what it refuses. The language is closed: a
 * definition has no task that runs the workflow's Java, so code only Java could run is refused.
 */
class CompilerTest {

    public static class Tasks {
        @WorkerTask("ct_greet")
        public String greet(@InputParam("name") String name) {
            return "Hello, " + name;
        }

        @WorkerTask("ct_shout")
        public String shout(@InputParam("text") String text) {
            return text.toUpperCase();
        }

        @WorkerTask("ct_take")
        public String take(@InputParam("v") Object v) {
            return String.valueOf(v);
        }

        @WorkerTask("ct_billing")
        public String billing() {
            return "billing";
        }

        @WorkerTask("ct_shipping")
        public String shipping() {
            return "shipping";
        }

        @WorkerTask("ct_mark")
        public String mark(@InputParam("mark") char mark) {
            return String.valueOf(mark);
        }

        @WorkerTask("ct_code")
        public int code(@InputParam("n") int n) {
            return n + 63;
        }

        @WorkerTask("ct_book")
        public String book(@InputParam("carrier") String carrier, @InputParam("orderId") String orderId) {
            return carrier + ":" + orderId;
        }
    }

    public enum Region { EU, US, APAC }

    public record Order(String id, Region region, int weightKg, boolean express) {}

    public record Shipment(String carrier, String label, String delivery) {}

    public record Marked(boolean paged, char grade, char mark) {}

    /** A boolean and a char that arms set to constants: the JVM keeps both as ints. */
    public static class Merged {
        private final Tasks tasks;

        public Merged(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_merged")
        public Marked merged(@InputParam("name") String name) {
            boolean paged = false;
            char grade = 'B';
            if (name.length() > 3) {
                tasks.greet(name);
                paged = true;
                grade = 'A';
            }
            tasks.shout("grade " + grade + ", paged " + paged);
            return new Marked(paged, grade, 'x');
        }
    }

    public record Count(int n, String s) {}

    /** A list and a map built here and changed by Java alone, in a loop and in a try block: each is refused. */
    public static class ChangedByJava {
        private final Tasks tasks;

        public ChangedByJava(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_loop_list")
        public String loopList(Count in) {
            List<Integer> xs = new java.util.ArrayList<>();
            for (int i = 0; i < in.n(); i++) {
                xs.add(i);
            }
            return tasks.take(xs);
        }

        @Workflow(name = "ct_loop_map")
        public String loopMap(Count in) {
            Map<String, String> m = new java.util.LinkedHashMap<>();
            m.put("k", "init");
            int i = 0;
            while (i < in.n()) {
                m.put("k", "v" + i);
                i++;
            }
            return tasks.take(m);
        }

        @Workflow(name = "ct_try_list")
        public String tryList(Count in) {
            List<String> out = new java.util.ArrayList<>();
            try {
                out.add(in.s().substring(1));
            } catch (RuntimeException e) {
                out.add("none");
            }
            return tasks.take(out);
        }
    }

    public record Box(List<String> names) {}

    /** Fills a list, as a helper method in the workflow's code does. */
    static void addTo(List<String> list, int i) {
        list.add("h" + i);
    }

    /** Fills the list a record holds, through the record. */
    static void addToBox(Box box) {
        box.names().add("b");
    }

    /** A list a record holds, changed after the record was made, however the change is made: each is refused. */
    public static class HeldByARecord {
        private final Tasks tasks;

        public HeldByARecord(Tasks tasks) {
            this.tasks = tasks;
        }

        /** The loop reads the held list and fills another. */
        @Workflow(name = "ct_held_read")
        public String readOnly(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            List<Integer> seen = new java.util.ArrayList<>();
            for (int i = 0; i < in.n(); i++) {
                if (!names.isEmpty()) {
                    seen.add(i);
                }
            }
            return tasks.take(box) + tasks.take(seen);
        }

        @Workflow(name = "ct_held_helper")
        public String helper(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            for (int i = 0; i < in.n(); i++) {
                addTo(names, i);
            }
            return tasks.take(box);
        }

        @Workflow(name = "ct_held_through_record")
        public String throughRecord(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            for (int i = 0; i < in.n(); i++) {
                addToBox(box);
            }
            return tasks.take(box);
        }

        @Workflow(name = "ct_held_accessor")
        public String accessor(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            for (int i = 0; i < in.n(); i++) {
                box.names().add("x");
            }
            return tasks.take(box);
        }

        @Workflow(name = "ct_held_lambda")
        public String lambda(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            for (int i = 0; i < in.n(); i++) {
                Runnable add = () -> names.add("l");
                add.run();
            }
            return tasks.take(box);
        }

        @Workflow(name = "ct_held_iterator_remove")
        public String iteratorRemove(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            for (java.util.Iterator<String> it = names.iterator(); it.hasNext() && in.n() > 0; ) {
                it.next();
                it.remove();
            }
            return tasks.take(box);
        }

        /** The first loop only reads the list; the second changes it. */
        @Workflow(name = "ct_held_second_loop")
        public String secondLoop(Count in) {
            List<String> names = new java.util.ArrayList<>();
            names.add("a");
            Box box = new Box(names);
            int size = 0;
            for (int i = 0; i < in.n(); i++) {
                size += names.size();
            }
            for (int i = 0; i < in.n(); i++) {
                names.add("x");
            }
            return tasks.take(box) + size;
        }
    }

    /** A char that both arms set to constants, passed to a task. */
    public static class CharToTask {
        private final Tasks tasks;

        public CharToTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_char_to_task")
        public String run(@InputParam("n") int n) {
            char c;
            if (n > 2) {
                c = 'A';
            } else {
                c = 'B';
            }
            return tasks.mark(c);
        }
    }

    /** A number narrowed to a char as the workflow runs. */
    public static class ComputedCharToTask {
        private final Tasks tasks;

        public ComputedCharToTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_computed_char_to_task")
        public String run(@InputParam("n") int n) {
            return tasks.mark((char) (n + 63));
        }

        /** javac folds (char) ('A' + 2) to the literal: no conversion is left to run. */
        @Workflow(name = "ct_constant_char_to_task")
        public String constant() {
            return tasks.mark((char) ('A' + 2));
        }
    }

    public static class Hello {
        private final Tasks tasks;

        public Hello(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_hello")
        public String hello(@InputParam("name") String name) {
            String greeting = tasks.greet(name);
            sleep(Duration.ofSeconds(1));
            return tasks.shout(greeting);
        }
    }

    public static class Ship {
        private final Tasks tasks;

        public Ship(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_ship")
        public Shipment ship(Order order) {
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

    /** Code outside the language, one kind in each method. */
    public static class Outside {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(Outside.class);
        private final Tasks tasks;
        private String prefix = "p"; // not final: javac would write a final one's text where it is read
        private int calls;

        public Outside(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_out_static")
        public String readsAStatic(@InputParam("text") String text) {
            Matcher m = CODE.matcher(tasks.greet(text));
            return m.find() ? tasks.shout(m.group(1)) : "none";
        }

        @Workflow(name = "ct_out_call")
        public String callsOtherCode(@InputParam("text") String text) {
            return tasks.shout(tasks.greet(text).trim());
        }

        @Workflow(name = "ct_out_helper")
        public String callsAHelper(@InputParam("text") String text) {
            return tasks.shout(decorate(text));
        }

        private static String decorate(String text) {
            return "[" + text + "]";
        }

        @Workflow(name = "ct_out_log")
        public String logs(@InputParam("text") String text) {
            LOG.info("got {}", text);
            return tasks.shout(text);
        }

        @Workflow(name = "ct_out_field_read")
        public String readsAField(@InputParam("text") String text) {
            return tasks.shout(prefix + text);
        }

        @Workflow(name = "ct_out_field_write")
        public String writesAField(@InputParam("text") String text) {
            calls = 1;
            return tasks.shout(text);
        }

        @Workflow(name = "ct_out_list")
        public String makesAList(@InputParam("text") String text) {
            List<String> parts = new ArrayList<>();
            parts.add(text);
            return tasks.take(parts);
        }

        @Workflow(name = "ct_out_array")
        public String makesAnArray(@InputParam("text") String text) {
            String[] parts = {text, "b"};
            return tasks.take(parts);
        }

        @Workflow(name = "ct_out_loop")
        public String loopsOnAValue(@InputParam("n") int n) {
            int sum = 0;
            for (int i = 0; i < n; i++) {
                sum += i;
            }
            return tasks.take(sum);
        }

        @Workflow(name = "ct_out_try")
        public String tries(@InputParam("text") String text) {
            try {
                return tasks.take(text.length());
            } catch (RuntimeException e) {
                return "none";
            }
        }

        @Workflow(name = "ct_out_instanceof")
        public String testsAClass(@InputParam("v") Object v) {
            return v instanceof String ? tasks.shout("text") : "other";
        }

        @Workflow(name = "ct_out_long")
        public String computesWithALong(@InputParam("n") long n) {
            return tasks.take(n + 1);
        }

        @Workflow(name = "ct_out_double_text")
        public String writesADoubleIntoText(@InputParam("d") double d) {
            return tasks.shout("d=" + d);
        }

        @Workflow(name = "ct_out_double_on")
        public String passesOnAComputedDouble(@InputParam("d") double d) {
            return tasks.take(d * 2);
        }

        @Workflow(name = "ct_out_double_variable")
        public String passesOnAComputedDoubleThroughAVariable(@InputParam("d") double d, @InputParam("up") boolean up) {
            double x = up ? d * 2 : d;
            return tasks.take(x);
        }

        @Workflow(name = "ct_out_list_index")
        public String readsAListAtAnIndexKnownLater(@InputParam("items") List<String> items, @InputParam("i") int i) {
            return tasks.shout(items.get(i));
        }

        @Workflow(name = "ct_out_identity")
        public String comparesTextByIdentity(@InputParam("text") String text) {
            return text == tasks.greet(text) ? "same" : "other";
        }

        @Workflow(name = "ct_out_exception")
        public String throwsItsOwnException(@InputParam("text") String text) {
            if (text.isEmpty()) {
                throw new notsdk.Unhappy("empty");
            }
            return tasks.shout(text);
        }

        @Workflow(name = "ct_out_annotated_record")
        public String readsARecordAnInterfaceAnnotates(Tagged in) {
            return tasks.shout(in.name());
        }
    }

    @com.fasterxml.jackson.annotation.JsonTypeInfo(use = com.fasterxml.jackson.annotation.JsonTypeInfo.Id.NAME, property = "kind")
    public interface Kinded {}

    public record Tagged(String name) implements Kinded {}

    public record Reading(double ratio, int count, String label) {}

    /** What the language has: each method compiles, to tasks the server or a worker runs. */
    public static class Inside {
        private final Tasks tasks;

        public Inside(Tasks tasks) {
            this.tasks = tasks;
        }

        /** A double is compared, and passed on as it arrived. */
        @Workflow(name = "ct_in_double")
        public String comparesADouble(Reading in) {
            if (in.ratio() * 2 > 1.5 && -in.ratio() < 0) {
                return tasks.take(Map.of("ratio", in.ratio()));
            }
            return tasks.take(List.of(in.count(), in.label()));
        }

        /** An int division: where Java throws on zero, the workflow fails with the compiler's reason. */
        @Workflow(name = "ct_in_divide")
        public String divides(@InputParam("a") int a, @InputParam("b") int b) {
            return tasks.take(a / b);
        }

        /** A division after a decision: three lines below the method's first. */
        @Workflow(name = "ct_in_divide_later")
        public String dividesAfterADecision(@InputParam("a") int a, @InputParam("b") int b, @InputParam("skip") boolean skip) {
            if (skip) {
                return tasks.take(0);
            }
            int ratio = a / b;
            return tasks.take(ratio);
        }

        /** A record with a component that may be null as the workflow runs. */
        @Workflow(name = "ct_in_nullable")
        public Shipment mayBeNull(@InputParam("name") String name, @InputParam("label") String label) {
            return new Shipment(tasks.greet(name), label, "today");
        }

        /** The author's own message is the reason, as a native run has it. */
        @Workflow(name = "ct_in_require")
        public String requires(@InputParam("name") String name) {
            return tasks.shout(java.util.Objects.requireNonNull(name, "a name is needed"));
        }

        /** A loop over constants is unrolled. */
        @Workflow(name = "ct_in_unrolled")
        public String loopsThreeTimes(@InputParam("name") String name) {
            int total = 0;
            for (int i = 0; i < 3; i++) {
                total += i;
            }
            return tasks.take(total);
        }
    }

    /** switchOn cases that are method references to tasks, and one lambda serving two cases. */
    public static class Cases {
        private final Tasks tasks;

        public Cases(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_cases")
        public String run(@InputParam("team") String team) {
            String routed = switchOn("route", team).when("billing", tasks::billing).when("shipping", tasks::shipping).get();
            org.conductoross.conductor.sdk.Functions.CaseBody<String> person = () -> tasks.greet(team);
            return routed + switchOn("assign", team).when("a", person).when("b", person).get();
        }
    }

    /** A record with a null field. */
    public static class Nulls {
        private final Tasks tasks;

        public Nulls(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_null_record")
        public Shipment record(@InputParam("name") String name) {
            return new Shipment(tasks.greet(name), null, "today");
        }
    }

    /** Constants: some are the same on every JVM, some are not. */
    public static class Constants {
        private final Tasks tasks;

        public Constants(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_constants")
        public String run() {
            tasks.greet(String.join(",", List.of("a", "b", "c")));
            tasks.greet(String.valueOf("abc".hashCode()));
            // whether a set holds a value does not depend on its order
            return tasks.shout(String.valueOf(Set.of("a", "b").contains("a")));
        }

        /** A Set.of iterates in an order each JVM picks. */
        @Workflow(name = "ct_constants_set_order")
        public String setOrder() {
            return tasks.greet(String.join(",", Set.of("a", "b", "c")));
        }

        /** An enum's hash is its identity. */
        @Workflow(name = "ct_constants_identity_hash")
        public String identityHash() {
            return tasks.greet(String.valueOf(java.util.Objects.hashCode(Region.EU)));
        }

        /** The last digit of a transcendental function is not fixed across hosts. */
        @Workflow(name = "ct_constants_math")
        public String math() {
            return tasks.take(Math.sin(1.0) > 0.5);
        }
    }

    /** A value that may throw, computed once and returned: the path checks it once. */
    public static class Checks {
        private final Tasks tasks;

        public Checks(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_checks")
        public Verdict run(@InputParam("name") String name) {
            String reply = tasks.greet(name);
            return new Verdict(reply.equals("Hello, Ana"), "said " + reply);
        }
    }

    public record Verdict(boolean ok, String note) {}

    /** Everything this round does not compile, one of each. */
    public static class NotYet {
        private final Tasks tasks;
        private String received;

        public NotYet(Tasks tasks) {
            this.tasks = tasks;
        }

        @Signal
        public void receive(String text) {
            received = text;
        }

        @Workflow(name = "ct_not_yet")
        public String run(@InputParam("names") List<String> names) {
            for (String n : names) {
                tasks.greet(n);
            }
            var lane = Conductor.async(() -> tasks.shout("x"));
            return helper() + System.currentTimeMillis();
        }

        private String helper() {
            return tasks.greet("from a helper");
        }
    }

    public static class HumanUnless {
        @Workflow(name = "ct_human_unless")
        public String run(@InputParam("item") String item) {
            return Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> false).toString();
        }
    }

    private static Compiler.Compiled compile(Class<?> type) {
        return Compiler.compile(WorkflowSpec.of(type).get(0));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tasks(Compiler.Compiled c) {
        return (List<Map<String, Object>>) c.definition.get("tasks");
    }

    private static Map<String, Object> task(List<Map<String, Object>> tasks, String ref) {
        return tasks.stream().filter(t -> ref.equals(t.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no task " + ref));
    }

    private static List<String> all(List<Map<String, Object>> tasks, String key) {
        List<String> out = new ArrayList<>();
        Entries.forEachEntry(tasks, e -> out.add(String.valueOf(e.get(key))));
        return out;
    }

    /** The reason a method is refused for. */
    private static String refusal(Class<?> type, String method) {
        CompileRefusal r = assertThrows(CompileRefusal.class, () -> compile(type, method), method + " compiled");
        assertEquals(1, r.refusals().size(), r.getMessage());
        assertTrue(r.refusals().get(0).site().startsWith("CompilerTest$" + type.getSimpleName() + "." + method + ":"), r.getMessage());
        return r.getMessage();
    }

    private static void assertRefused(Class<?> type, String method, String... reasonParts) {
        String message = refusal(type, method);
        for (String part : reasonParts) {
            assertTrue(message.contains(part), method + " is refused, but not for \"" + part + "\": " + message);
        }
    }

    /** Every task of a definition, those inside SWITCH arms too. */
    private static List<Map<String, Object>> everyTask(Compiler.Compiled c) {
        List<Map<String, Object>> out = new ArrayList<>();
        Entries.forEachEntry(tasks(c), out::add);
        return out;
    }

    /** No task of a compiled definition runs the workflow's Java: the server's own tasks, and the workers' by their names. */
    private static void assertNoHostTask(Compiler.Compiled c) {
        Set<String> workerTasks = Set.of("ct_greet", "ct_shout", "ct_take", "ct_billing", "ct_shipping", "ct_mark", "ct_code", "ct_book");
        Set<String> serverTasks = Set.of("SWITCH", "SET_VARIABLE", "TERMINATE", "INLINE", "JSON_JQ_TRANSFORM", "WAIT");
        for (Map<String, Object> e : everyTask(c)) {
            String type = String.valueOf(e.get("type"));
            assertTrue(serverTasks.contains(type) || "SIMPLE".equals(type) && workerTasks.contains(String.valueOf(e.get("name"))),
                    "a task neither the server nor a worker of the code's tasks runs: " + e);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> meta = (Map<String, Object>) ((Map<String, Object>) c.definition.get("metadata")).get("compiled");
        assertFalse(meta.containsKey("glueTask"), meta.toString());
    }

    @Test
    void aBooleanOrCharArmsSetToConstantsIsOutputAsJavaWritesIt() {
        Compiler.Compiled c = compile(Merged.class);
        String def = String.valueOf(c.definition);
        // the arms meet in variables holding 1 or 0 and a char's code: read as a boolean and a
        // character where Java passes them (the text is computed in each arm, from constants)
        assertTrue(def.contains("J.z($.b0)") && def.contains("J.cstr($.b0)"), def);
        Object output = c.definition.get("outputParameters");
        assertEquals("x", ((Map<?, ?>) output).get("mark"), String.valueOf(output));
        assertNoHostTask(c);
    }

    @Test
    void aCharArmsSetToConstantsReachesATaskAsTheCharacter() {
        Compiler.Compiled c = compile(CharToTask.class);
        List<Map<String, Object>> tasks = tasks(c);
        // the arms meet in the char's code: the task is passed the character, as Java passes it
        assertEquals(Map.of("mark", "${compute.output.result}"), task(tasks, "ct_mark").get("inputParameters"));
        String expression = String.valueOf(((Map<?, ?>) task(tasks, "compute").get("inputParameters")).get("expression"));
        assertTrue(expression.contains("J.cstr("), expression);
        assertNoHostTask(c);
    }

    @Test
    void aNumberNarrowedAsTheWorkflowRunsIsRefusedAndOneOfConstantsIsComputedNow() {
        assertRefused(ComputedCharToTask.class, "run", "converts between number types");
        Compiler.Compiled c = compile(ComputedCharToTask.class, "constant");
        assertEquals(Map.of("mark", "C"), task(tasks(c), "ct_mark").get("inputParameters"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void callsAndASleepAreTasksAndTheResultIsTheOutput() {
        Compiler.Compiled c = compile(Hello.class);
        List<Map<String, Object>> tasks = tasks(c);
        // each value from outside is checked on the server where it arrives: the input, each result
        assertEquals(List.of("check_input", "ct_greet", "check_ct_greet", "sleep", "ct_shout", "check_ct_shout"),
                tasks.stream().map(t -> t.get("taskReferenceName")).toList());
        assertEquals(List.of("SWITCH", "SIMPLE", "SWITCH", "WAIT", "SIMPLE", "SWITCH"), tasks.stream().map(t -> t.get("type")).toList());
        // and then read as it was sent, from where the server keeps it
        assertEquals(Map.of("name", "${workflow.input.name}"), tasks.get(1).get("inputParameters"));
        assertEquals(Map.of("duration", "1s"), tasks.get(3).get("inputParameters"));
        assertEquals(Map.of("text", "${ct_greet.output.result}"), tasks.get(4).get("inputParameters"));
        assertEquals(Map.of("result", "${ct_shout.output.result}"), c.definition.get("outputParameters"));
        // a regular definition: no native metadata, and a failed task fails the workflow
        Map<String, Object> meta = (Map<String, Object>) c.definition.get("metadata");
        assertTrue(meta.containsKey("compiled") && !meta.containsKey("native"), meta.toString());
        Entries.forEachEntry(tasks, e -> assertFalse(e.containsKey("optional"), e.toString()));
        assertNoHostTask(c);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aValueFromOutsideIsCheckedOnTheServerAgainstItsJavaType() {
        Compiler.Compiled c = compile(Ship.class);
        Map<String, Object> check = tasks(c).get(0);
        assertEquals("check_input", check.get("taskReferenceName"));
        assertEquals("SWITCH", check.get("type"));
        // the whole input is the Order: its components by name and type, the enum by its constants
        assertEquals(Map.of("b0", "${workflow.input}"), check.get("inputParameters"));
        String script = String.valueOf(check.get("expression"));
        assertTrue(script.contains("'id': 'String'") && script.contains("'weightKg': 'int'") && script.contains("'express': 'boolean'"),
                script);
        assertTrue(script.contains("'e': ['EU', 'US', 'APAC']"), script);
        // a value that passes goes on; any other answer is the reason the workflow fails with. The
        // first task of a SWITCH's branch cannot read the SWITCH's result (the server works out its
        // input too early), so a step that reads nothing comes before the TERMINATE that does
        assertEquals(Set.of("ok"), ((Map<String, Object>) check.get("decisionCases")).keySet());
        List<Map<String, Object>> branch = (List<Map<String, Object>>) check.get("defaultCase");
        assertEquals(List.of("SET_VARIABLE", "TERMINATE"), branch.stream().map(e -> e.get("type")).toList());
        assertEquals(Map.of(), branch.get(0).get("inputParameters"));
        Map<String, Object> failed = branch.get(1);
        assertEquals(Map.of("terminationStatus", "FAILED", "terminationReason", "${check_input.output.evaluationResult[0]}"),
                failed.get("inputParameters"));
        // a task's result too, a worker of this code's or not: the check is of what arrived
        Map<String, Object> result = everyTask(c).stream().filter(e -> "check_ct_book".equals(e.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no check of the first booking's result: " + c.definition));
        assertEquals(Map.of("b0", "${ct_book.output.result}"), result.get("inputParameters"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void decisionsAreSwitchesWithAnArmPerCaseAndValuesMeetThroughVariables() {
        Compiler.Compiled c = compile(Ship.class);
        List<Map<String, Object>> tasks = tasks(c);
        Map<String, Map<String, Object>> byRef = new java.util.LinkedHashMap<>();
        Entries.forEachEntry(tasks, e -> byRef.put(String.valueOf(e.get("taskReferenceName")), e));
        Map<String, Object> region = byRef.get("switch_region");
        assertEquals(Set.of("EU", "US", "default"), ((Map<String, Object>) region.get("decisionCases")).keySet());
        // the region may be null, where Java's switch throws: the script answers the reason, no case
        // has that key, and the default ends the workflow with it
        List<Map<String, Object>> onNull = (List<Map<String, Object>>) region.get("defaultCase");
        assertEquals("${switch_region.output.evaluationResult[0]}",
                ((Map<String, Object>) onNull.get(1).get("inputParameters")).get("terminationReason"));
        assertTrue(String.valueOf(region.get("expression")).contains("NullPointerException"), String.valueOf(region.get("expression")));
        Map<String, Object> weight = byRef.get("if_weightKg");
        // a primitive is never null: nothing to check before deciding on it, and nothing to fail with
        assertEquals(Set.of("true", "false"), ((Map<String, Object>) weight.get("decisionCases")).keySet());
        assertEquals(List.of(), weight.get("defaultCase"));
        Map<String, Object> speed = byRef.get("delivery_speed");
        assertEquals(Set.of("express"), ((Map<String, Object>) speed.get("decisionCases")).keySet());
        // the if's true arm is the source's: freight
        List<Map<String, Object>> heavy = ((Map<String, List<Map<String, Object>>>) weight.get("decisionCases")).get("true");
        assertEquals("freight", ((Map<String, Object>) heavy.get(0).get("inputParameters")).get("carrier"));
        // every arm says where its value is; the returned record reads it through the variable
        Map<String, Object> out = (Map<String, Object>) ((Map<String, Object>) byRef.get("record").get("inputParameters")).get("v");
        assertEquals("${${workflow.variables.phi_1}}", out.get("carrier"));
        // no JavaScript holds a value: all are bound (a check holds the names of types, and no value)
        Entries.forEachEntry(tasks, e -> {
            if ("SWITCH".equals(e.get("type")) && !String.valueOf(e.get("taskReferenceName")).startsWith("check_")) {
                String js = String.valueOf(e.get("expression"));
                assertFalse(js.contains("dhl") || js.contains("express"), js);
            }
        });
        List<String> refs = all(tasks, "taskReferenceName");
        assertEquals(new HashSet<>(refs).size(), refs.size(), "references are unique: " + refs);
        assertNoHostTask(c);
    }

    private static Compiler.Compiled compile(Class<?> type, String method) {
        return Compiler.compile(WorkflowSpec.of(type).stream()
                .filter(w -> w.method.getName().equals(method)).findFirst().orElseThrow());
    }

    /**
     * A list or map the code builds and then changes was compiled with the contents it had when
     * the compiler last saw it, wherever Java changed it out of the compiler's sight. It is not
     * compiled at all now: the method is refused where the list or map is made.
     */
    @Test
    void aListOrMapThatCanChangeIsRefusedWhereItIsMade() {
        for (String method : List.of("loopList", "loopMap", "tryList")) {
            assertRefused(ChangedByJava.class, method, "a list or map that can change after it is made", "List.of");
        }
        for (String method : List.of("readOnly", "helper", "throughRecord", "accessor", "lambda", "iteratorRemove", "secondLoop")) {
            assertRefused(HeldByARecord.class, method, "makes a new ArrayList, a list or map that can change after it is made");
        }
    }

    @Test
    void codeOutsideTheLanguageIsRefusedAtItsLineWithWhatToDoInstead() {
        assertRefused(Outside.class, "readsAStatic", "reads static field CODE", "the compiling host's");
        assertRefused(Outside.class, "callsOtherCode", "calls String.trim", "move it into a task");
        assertRefused(Outside.class, "callsAHelper", "calls CompilerTest$Outside.decorate", "a method of the workflow's own class");
        assertRefused(Outside.class, "logs", "reads static field LOG");
        assertRefused(Outside.class, "readsAField", "reads field prefix of the workflow object");
        assertRefused(Outside.class, "writesAField", "sets field calls");
        assertRefused(Outside.class, "makesAList", "makes a new ArrayList", "List.of");
        assertRefused(Outside.class, "makesAnArray", "uses an array");
        assertRefused(Outside.class, "loopsOnAValue", "a loop that ends on a value known only when the workflow runs");
        assertRefused(Outside.class, "tries", "a try block");
        assertRefused(Outside.class, "testsAClass", "instanceof");
        assertRefused(Outside.class, "computesWithALong", "computes with a long");
        assertRefused(Outside.class, "writesADoubleIntoText", "writes a double into text");
        assertRefused(Outside.class, "passesOnAComputedDouble", "a double the workflow computed");
        assertRefused(Outside.class, "passesOnAComputedDoubleThroughAVariable", "a double the workflow computed");
        // a method the language has, in a form it does not: the refusal says which form it has
        assertRefused(Outside.class, "readsAListAtAnIndexKnownLater", "calls List.get in a form a compiled workflow does not have",
                "an index written in the code");
        assertRefused(Outside.class, "comparesTextByIdentity", "compares two objects with ==", "use equals");
        assertRefused(Outside.class, "throwsItsOwnException", "makes a new Unhappy, an exception class of your own");
        assertRefused(Outside.class, "readsARecordAnInterfaceAnnotates", "Tagged", "Jackson annotation");
    }

    @Test
    @SuppressWarnings("unchecked")
    void whereJavaWouldThrowTheWorkflowFailsWithAReasonTheCompilerWrote() {
        Compiler.Compiled c = compile(Inside.class, "divides");
        Map<String, Object> guard = everyTask(c).stream().filter(e -> String.valueOf(e.get("expression")).contains("J.idiv(")
                && "SWITCH".equals(e.get("type"))).findFirst().orElseThrow(() -> new AssertionError("no check of the divisor: " + c.definition));
        String script = String.valueOf(guard.get("expression"));
        // the exception Java throws, and the line: written here, since no host runs the code to ask the JVM
        assertTrue(script.contains("ArithmeticException: / by zero"), script);
        assertTrue(script.matches("(?s).*AT = 'CompilerTest\\$Inside\\.divides:\\d+'.*"), script);
        assertEquals(Set.of("ok"), ((Map<String, Object>) guard.get("decisionCases")).keySet());
        Map<String, Object> failed = ((List<Map<String, Object>>) guard.get("defaultCase")).get(1);
        assertEquals(Map.of("terminationStatus", "FAILED", "terminationReason",
                "${" + guard.get("taskReferenceName") + ".output.evaluationResult[0]}"), failed.get("inputParameters"));
        assertNoHostTask(c);

        // the line is the division's own, also where the check is made inside the decision before it
        Compiler.Compiled later = compile(Inside.class, "dividesAfterADecision");
        java.util.regex.Matcher first = java.util.regex.Pattern.compile("dividesAfterADecision:(\\d+)")
                .matcher(String.valueOf(tasks(later).get(0).get("expression")));
        assertTrue(first.find(), "the input check names the method's first line: " + tasks(later).get(0));
        int division = Integer.parseInt(first.group(1)) + 3;
        String all = String.valueOf(later.definition);
        assertTrue(all.contains("(AT = 'CompilerTest$Inside.dividesAfterADecision:" + division + "', J.idiv("), all);

        // Objects.requireNonNull(x, text): the author's text is the reason, as a native run has it
        String require = String.valueOf(compile(Inside.class, "requires").definition);
        assertTrue(require.contains("J.req(") && require.contains("a name is needed"), require);
    }

    @Test
    void aDoubleIsComparedAndPassedOnAsItArrived() {
        Compiler.Compiled c = compile(Inside.class, "comparesADouble");
        String def = String.valueOf(c.definition);
        // the negation is -x: 0 - x would turn -0.0 into 0.0
        assertTrue(def.contains("(-1 * "), def);
        // the double itself goes on by reference, never through a script that would write 3.0 as 3
        Map<String, Object> take = everyTask(c).stream().filter(e -> "ct_take".equals(e.get("name"))).findFirst().orElseThrow();
        assertEquals(Map.of("v", Map.of("ratio", "${workflow.input.ratio}")), take.get("inputParameters"));
        assertNoHostTask(c);
    }

    @Test
    void aLoopOverConstantsIsUnrolled() {
        Compiler.Compiled c = compile(Inside.class, "loopsThreeTimes");
        assertEquals(Map.of("v", 3), task(tasks(c), "ct_take").get("inputParameters"));
    }

    @Test
    void whatIsNotCompiledYetIsRefusedLineByLine() {
        CompileRefusal r = assertThrows(CompileRefusal.class, () -> compile(NotYet.class));
        String all = r.getMessage();
        assertTrue(all.contains("signal, update and query handlers"), all);
        assertTrue(all.contains("a loop that calls a task"), all);
        assertTrue(all.contains("async is not compiled yet"), all);
        assertTrue(all.contains("a helper method that calls a task"), all);
        assertTrue(all.contains("System.currentTimeMillis"), all);
        assertTrue(r.refusals().stream().allMatch(x -> x.site() != null && x.site().startsWith("CompilerTest$NotYet.")),
                r.refusals().toString());
    }

    @Test
    void aHumanWaitAConditionCanEndIsRefused() {
        CompileRefusal r = assertThrows(CompileRefusal.class, () -> compile(HumanUnless.class));
        assertTrue(r.getMessage().contains("awaitUnless is not compiled yet"), r.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachCaseOfASwitchOnIsItsOwnArm() {
        Compiler.Compiled c = compile(Cases.class);
        Map<String, Object> route = tasks(c).stream().filter(t -> "route".equals(t.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no SWITCH for the method reference cases: " + tasks(c)));
        Map<String, List<Map<String, Object>>> arms = (Map<String, List<Map<String, Object>>>) route.get("decisionCases");
        assertEquals("ct_billing", arms.get("billing").get(0).get("name"));
        assertEquals("ct_shipping", arms.get("shipping").get(0).get("name"));
        assertNoHostTask(c);
    }

    @Test
    @SuppressWarnings("unchecked")
    void aRecordLeavesItsNullComponentsOutAsNativeEncodingDoes() {
        // a component that is the constant null is never written. One that may be null as the
        // workflow runs (a task's result) is dropped by the server when it is, in a step that hands
        // every other value on as it is
        Compiler.Compiled constant = compile(Nulls.class);
        Map<String, Object> in = (Map<String, Object>) task(tasks(constant), "record").get("inputParameters");
        assertEquals(".v | with_entries(select(.value != null))", in.get("queryExpression"));
        assertEquals(Map.of("carrier", "${ct_greet.output.result}", "delivery", "today"), in.get("v"));
        // the record is the output
        Map<String, Object> end = tasks(constant).get(tasks(constant).size() - 1);
        assertEquals("TERMINATE", end.get("type"));
        assertEquals(Map.of("terminationStatus", "COMPLETED", "workflowOutput", "${record.output.result}"), end.get("inputParameters"));

        Compiler.Compiled c = compile(Inside.class, "mayBeNull");
        in = (Map<String, Object>) task(tasks(c), "record").get("inputParameters");
        assertEquals(Map.of("carrier", "${ct_greet.output.result}", "label", "${workflow.input.label}", "delivery", "today"), in.get("v"));
        assertNoHostTask(c);
    }

    @Test
    void onlyConstantsTheSameOnEveryJvmAreWrittenIntoTheDefinition() {
        List<Object> names = new ArrayList<>();
        Entries.forEachEntry(tasks(compile(Constants.class, "run")), e -> {
            if ("ct_greet".equals(e.get("name")) || "ct_shout".equals(e.get("name"))) {
                Map<?, ?> in = (Map<?, ?>) e.get("inputParameters");
                names.add(in.containsKey("name") ? in.get("name") : in.get("text"));
            }
        });
        assertEquals(List.of("a,b,c", String.valueOf("abc".hashCode()), "true"), names);
        // what a JVM, a release or a host may answer differently is not computed here, and no host
        // would compute it later: refused
        assertRefused(Constants.class, "setOrder", "calls String.join");
        assertRefused(Constants.class, "identityHash", "calls Objects.hashCode");
        assertRefused(Constants.class, "math", "calls Math.sin");
    }

    @Test
    void aValueCheckedWhereItIsComputedIsNotCheckedAgainAtTheReturn() {
        // reply.equals(..) throws in Java when the reply is null: one SWITCH fails the workflow there
        List<String> checks = new ArrayList<>();
        for (Map<String, Object> e : everyTask(compile(Checks.class))) {
            if ("SWITCH".equals(e.get("type")) && String.valueOf(e.get("expression")).contains("J.seq(")) {
                checks.add(e.get("taskReferenceName") + ": " + e.get("expression"));
            }
        }
        assertEquals(1, checks.size(), String.join("\n", checks));
    }

    @Test
    void everyMethodThatCompilesHasOnlyTasksTheServerOrAWorkerRuns() {
        for (Class<?> type : List.of(Merged.class, CharToTask.class, Hello.class, Ship.class, Cases.class, Nulls.class, Checks.class,
                Inside.class)) {
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                assertNoHostTask(Compiler.compile(spec));
            }
        }
    }
}
