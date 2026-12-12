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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the compiler writes for a workflow method, and what it refuses. */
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

    /** A list and a map built here and changed by Java alone: in a loop, and in a try block. */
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

    /**
     * A list a record holds: the record took its contents as they were, so a loop or try block may
     * read the list but not change it, however the change is made.
     */
    public static class HeldByARecord {
        private final Tasks tasks;

        public HeldByARecord(Tasks tasks) {
            this.tasks = tasks;
        }

        /** The loop reads the held list and fills another: compiled, the record as it was. */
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

    /** Chars Java computes, passed to a task. */
    public static class ComputedCharToTask {
        private final Tasks tasks;

        public ComputedCharToTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_computed_char_to_task")
        public String run(@InputParam("n") int n) {
            tasks.mark((char) (n + 63));
            tasks.mark(n > 3 ? (char) (n + 63) : 'Z');
            tasks.mark((char) tasks.code(n));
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

    public static class Glue {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final Tasks tasks;

        public Glue(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_glue")
        public String run(@InputParam("text") String text) {
            String reply = tasks.greet(text);
            Matcher m = CODE.matcher(reply);
            if (m.find()) {
                return tasks.shout(m.group(1));
            }
            return tasks.greet("no code in " + reply);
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

    /** A map returned with a null value, and a record with a null field. */
    public static class Nulls {
        private final Tasks tasks;

        public Nulls(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_null_map")
        public Map<String, Object> map(@InputParam("name") String name) {
            Map<String, Object> m = new java.util.HashMap<>();
            m.put("name", tasks.greet(name));
            m.put("note", null);
            return m;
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
            // a Set.of iterates in an order each JVM picks; an enum's hash is its identity
            tasks.greet(String.join(",", Set.of("a", "b", "c")));
            tasks.greet(String.valueOf(java.util.Objects.hashCode(Region.EU)));
            return tasks.shout(String.valueOf(Set.of("a", "b").contains("a")));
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

    @Test
    void aBooleanOrCharArmsSetToConstantsIsOutputAsJavaWritesIt() {
        Compiler.Compiled c = compile(Merged.class);
        String def = String.valueOf(c.definition);
        // the arms meet in variables holding 1 or 0 and a char's code: read as a boolean and a
        // character where Java passes them (the text is computed in each arm, from constants)
        assertTrue(def.contains("J.z($.b0)") && def.contains("J.cstr($.b0)"), def);
        Object output = c.definition.get("outputParameters");
        assertEquals("x", ((Map<?, ?>) output).get("mark"), String.valueOf(output));
    }

    @Test
    void aCharArmsSetToConstantsReachesATaskAsTheCharacter() {
        Compiler.Compiled c = compile(CharToTask.class);
        List<Map<String, Object>> tasks = tasks(c);
        // the arms meet in the char's code: the task is passed the character, as Java passes it
        assertEquals(Map.of("mark", "${compute.output.result}"), task(tasks, "ct_mark").get("inputParameters"));
        String expression = String.valueOf(((Map<?, ?>) task(tasks, "compute").get("inputParameters")).get("expression"));
        assertTrue(expression.contains("J.cstr("), expression);
    }

    @Test
    void aCharJavaComputesReachesATaskThroughJava() {
        Compiler.Compiled c = compile(ComputedCharToTask.class);
        List<Map<String, Object>> tasks = tasks(c);
        // each cast is computed by a glue task, which passes the character as Java does
        for (String ref : List.of("ct_mark", "ct_mark_2", "ct_mark_3")) {
            Object mark = ((Map<?, ?>) task(tasks, ref).get("inputParameters")).get("mark");
            assertTrue(String.valueOf(mark).matches("\\$\\{glue_\\d+\\.output\\.input\\.mark}"), ref + ": " + mark);
        }
        // javac folds (char) ('A' + 2) to the literal
        assertEquals(Map.of("mark", "C"), task(tasks, "ct_mark_4").get("inputParameters"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void callsAndASleepAreTasksAndTheResultIsTheOutput() {
        Compiler.Compiled c = compile(Hello.class);
        List<Map<String, Object>> tasks = tasks(c);
        assertEquals(List.of("check_input", "ct_greet", "sleep", "ct_shout"),
                tasks.stream().map(t -> t.get("taskReferenceName")).toList());
        assertEquals(List.of("SIMPLE", "SIMPLE", "WAIT", "SIMPLE"), tasks.stream().map(t -> t.get("type")).toList());
        // the input reaches the code as decoded: through the check
        assertEquals(Map.of("name", "${check_input.output.value.name}"), tasks.get(1).get("inputParameters"));
        assertEquals(Map.of("duration", "1s"), tasks.get(2).get("inputParameters"));
        assertEquals(Map.of("text", "${ct_greet.output.result}"), tasks.get(3).get("inputParameters"));
        assertEquals(Map.of("result", "${ct_shout.output.result}"), c.definition.get("outputParameters"));
        // a regular definition: no native metadata, and a failed task fails the workflow
        Map<String, Object> meta = (Map<String, Object>) c.definition.get("metadata");
        assertTrue(meta.containsKey("compiled") && !meta.containsKey("native"), meta.toString());
        Entries.forEachEntry(tasks, e -> assertFalse(e.containsKey("optional"), e.toString()));
        assertEquals(c.glueType, tasks.get(0).get("name"));
        assertTrue(c.glueType.startsWith("ct_hello.v1.glue."), c.glueType);
    }

    @Test
    @SuppressWarnings("unchecked")
    void decisionsAreSwitchesWithAnArmPerCaseAndValuesMeetThroughVariables() {
        Compiler.Compiled c = compile(Ship.class);
        List<Map<String, Object>> tasks = tasks(c);
        Map<String, Map<String, Object>> byRef = new java.util.LinkedHashMap<>();
        Entries.forEachEntry(tasks, e -> byRef.put(String.valueOf(e.get("taskReferenceName")), e));
        Map<String, Object> region = byRef.get("switch_region");
        assertEquals(Set.of("EU", "US", "default", "fail"), ((Map<String, Object>) region.get("decisionCases")).keySet());
        Map<String, Object> weight = byRef.get("if_weightKg");
        // a primitive is never null: nothing to check before deciding on it
        assertEquals(Set.of("true", "false"), ((Map<String, Object>) weight.get("decisionCases")).keySet());
        Map<String, Object> speed = byRef.get("delivery_speed");
        assertEquals(Set.of("express"), ((Map<String, Object>) speed.get("decisionCases")).keySet());
        // the if's true arm is the source's: freight
        List<Map<String, Object>> heavy = ((Map<String, List<Map<String, Object>>>) weight.get("decisionCases")).get("true");
        assertEquals("freight", ((Map<String, Object>) heavy.get(0).get("inputParameters")).get("carrier"));
        // every arm says where its value is; the output reads it through the variable
        Map<String, Object> out = (Map<String, Object>) c.definition.get("outputParameters");
        assertEquals("${${workflow.variables.phi_1}}", out.get("carrier"));
        // no JavaScript holds a value: all are bound
        Entries.forEachEntry(tasks, e -> {
            if ("SWITCH".equals(e.get("type"))) {
                String js = String.valueOf(e.get("expression"));
                assertFalse(js.contains("dhl") || js.contains("express"), js);
            }
        });
        List<String> refs = all(tasks, "taskReferenceName");
        assertEquals(new HashSet<>(refs).size(), refs.size(), "references are unique: " + refs);
    }

    @Test
    void aListOrMapJavaChangesInALoopOrATryBlockIsReadFromJava() {
        for (String method : List.of("loopList", "loopMap", "tryList")) {
            Compiler.Compiled c = Compiler.compile(WorkflowSpec.of(ChangedByJava.class).stream()
                    .filter(w -> w.method.getName().equals(method)).findFirst().orElseThrow());
            List<Map<String, Object>> take = new java.util.ArrayList<>();
            Entries.forEachEntry(tasks(c), e -> {
                if ("ct_take".equals(e.get("name"))) {
                    take.add(e);
                }
            });
            assertFalse(take.isEmpty(), method + ": " + c.definition);
            for (Map<String, Object> t : take) {
                Object v = ((Map<?, ?>) t.get("inputParameters")).get("v");
                // what Java computed, never the collection as it was before the loop or the try
                assertTrue(v instanceof String text && text.contains("${"), method + ": v = " + v);
            }
        }
    }

    private static Compiler.Compiled compile(Class<?> type, String method) {
        return Compiler.compile(WorkflowSpec.of(type).stream()
                .filter(w -> w.method.getName().equals(method)).findFirst().orElseThrow());
    }

    /** The {@code v} input of each ct_take call, in order. */
    private static List<Object> takeInputs(Compiler.Compiled c) {
        List<Object> out = new ArrayList<>();
        Entries.forEachEntry(tasks(c), e -> {
            if ("ct_take".equals(e.get("name"))) {
                out.add(((Map<?, ?>) e.get("inputParameters")).get("v"));
            }
        });
        return out;
    }

    @Test
    void aListARecordHoldsThatALoopOnlyReadsIsCompiledAsItWas() {
        List<Object> v = takeInputs(compile(HeldByARecord.class, "readOnly"));
        assertEquals(Map.of("names", List.of("a")), v.get(0), "the record, as Java has it");
        assertTrue(v.get(1) instanceof String text && text.contains("${"), "the filled list, from Java: " + v.get(1));
    }

    @Test
    void aListARecordHoldsThatALoopMayChangeIsRefusedHoweverItIsChanged() {
        for (String method : List.of("helper", "throughRecord", "accessor", "lambda", "iteratorRemove", "secondLoop")) {
            CompileRefusal r = assertThrows(CompileRefusal.class, () -> compile(HeldByARecord.class, method), method);
            assertTrue(r.getMessage().contains("changes a list or map after putting it in a record"),
                    method + ": " + r.getMessage());
        }
    }

    @Test
    void javaTheServerCannotComputeRunsInAGlueTaskThatDecidesTheNextCall() {
        Compiler.Compiled c = compile(Glue.class);
        assertTrue(c.hasGlue());
        Evaluator.GluePoint g = c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElseThrow();
        assertEquals(List.of("ct_shout", "ct_greet_2"), List.copyOf(g.frontiers.values()));
        // the first Java that may throw is the matcher: Java decides from there
        assertTrue(c.notes.stream().anyMatch(n -> n.contains("Pattern.matcher") && n.contains("a glue task decides it")),
                c.notes.toString());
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
    void eachCaseOfASwitchOnIsItsOwnArmAndCountsItsCallsFromBeforeTheSwitch() {
        Compiler.Compiled c = compile(Cases.class);
        Map<String, Object> route = tasks(c).stream().filter(t -> "route".equals(t.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no SWITCH for the method reference cases: " + tasks(c)));
        Map<String, List<Map<String, Object>>> arms = (Map<String, List<Map<String, Object>>>) route.get("decisionCases");
        assertEquals("ct_billing", arms.get("billing").get(0).get("name"));
        assertEquals("ct_shipping", arms.get("shipping").get(0).get("name"));
        // only one case runs: a glue task rerunning the code finds either case's call as the first
        assertTrue(c.siteRefs.values().stream().anyMatch(refs -> refs.size() == 2 && refs.stream().allMatch(r -> r.startsWith("ct_greet"))),
                c.siteRefs.toString());
        assertTrue(c.siteRefs.keySet().stream().noneMatch(k -> k.endsWith("#2")), c.siteRefs.toString());
    }

    @Test
    void aMapKeepsItsNullValuesAndARecordLeavesItsNullFieldsOutAsNativeEncodingDoes() {
        List<WorkflowSpec> specs = WorkflowSpec.of(Nulls.class);
        WorkflowSpec map = specs.stream().filter(s -> s.name.equals("ct_null_map")).findFirst().orElseThrow();
        WorkflowSpec record = specs.stream().filter(s -> s.name.equals("ct_null_record")).findFirst().orElseThrow();
        Map<?, ?> mapOut = (Map<?, ?>) Compiler.compile(map).definition.get("outputParameters");
        assertTrue(mapOut.containsKey("note") && mapOut.get("note") == null, mapOut.toString());
        Map<?, ?> recordOut = (Map<?, ?>) Compiler.compile(record).definition.get("outputParameters");
        assertFalse(recordOut.containsKey("label"), recordOut.toString());
        assertEquals("today", recordOut.get("delivery"));
    }

    @Test
    void onlyConstantsTheSameOnEveryJvmAreWrittenIntoTheDefinition() {
        List<Object> names = new ArrayList<>();
        Entries.forEachEntry(tasks(compile(Constants.class)), e -> {
            if ("ct_greet".equals(e.get("name")) || "ct_shout".equals(e.get("name"))) {
                Map<?, ?> in = (Map<?, ?>) e.get("inputParameters");
                names.add(in.containsKey("name") ? in.get("name") : in.get("text"));
            }
        });
        assertEquals(5, names.size(), names.toString());
        assertEquals("a,b,c", names.get(0));
        assertEquals(String.valueOf("abc".hashCode()), names.get(1));
        // Java computes these, on the host that runs the code: they are not written in
        assertTrue(String.valueOf(names.get(2)).contains("${"), names.toString());
        assertTrue(String.valueOf(names.get(3)).contains("${"), names.toString());
        // whether a set holds a value does not depend on its order
        assertEquals("true", names.get(4));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aValueCheckedWhereItIsComputedIsNotCheckedAgainAtTheReturn() {
        // reply.equals(..) throws in Java when the reply is null: one SWITCH sends that to a glue task
        List<String> checks = new ArrayList<>();
        Entries.forEachEntry(tasks(compile(Checks.class)), e -> {
            if ("SWITCH".equals(e.get("type")) && ((Map<String, Object>) e.get("decisionCases")).containsKey("fail")) {
                checks.add(e.get("taskReferenceName") + ": " + e.get("expression"));
            }
        });
        assertEquals(1, checks.size(), String.join("\n", checks));
    }

    @Test
    void aMethodWithNoTaskTheServerCannotRunStillHasNoGlue() {
        assertNull(compile(Hello.class).gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElse(null));
    }
}
