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
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import com.netflix.conductor.client.http.ConductorClientRequest;

import compiled.Fixtures.Account;
import compiled.Fixtures.Customer;
import compiled.Fixtures.Order;
import compiled.Fixtures.Region;
import servertest.LiveServer;
import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Each fixture runs as a native workflow and as a compiled one, with the same inputs: the two must
 * end alike, with the same result or the same failure reason.
 */
@Tag("server")
@Isolated("the shared server is at capacity while the other suites register: this one runs on its own")
@Execution(ExecutionMode.CONCURRENT)
class CompiledFidelityTest {

    private static final Duration WAIT = Duration.ofMinutes(1);
    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    /**
     * The workflows this suite runs as native and as compiled, and compares. {@code SpecCoverageTest}
     * counts the entries of the language's specification they use: each entry is used by one of these.
     */
    static final Class<?>[] WORKFLOWS = {Fixtures.Hello.class, Fixtures.Ship.class, Fixtures.Nulls.class,
        Fixtures.Values.class, Fixtures.Outside.class, Fixtures.Switches.class, Fixtures.Computed.class,
        Fixtures.Ordering.class, Fixtures.SwitchOnCases.class, Fixtures.Indexes.class, Fixtures.Flags.class, Fixtures.Chars.class,
        Fixtures.CharInputs.class, Fixtures.ComputedChars.class, Fixtures.Doubles.class, Fixtures.EachItem.class,
        Fixtures.Branches.class, Fixtures.FanOut.class, Fixtures.BranchFails.class, Fixtures.ForkOrder.class, Fixtures.FanOutFails.class, Fixtures.Nested.class,
        Conformance.Ints.class, Conformance.DoubleMath.class, Conformance.Longs.class, Conformance.Types.class,
        Conformance.TextForms.class, Conformance.Texts.class, Conformance.Checks.class, Conformance.Constants.class, Conformance.Throws.class, Conformance.Leaf.class,
        Conformance.Steps.class, Conformance.Http.class, Conformance.Llm.class};

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        Class<?>[] workflows = WORKFLOWS;
        // a few threads per code: this suite's runs are few, and the server is shared
        conductor.workflows(workflows)
                .settings(key -> key.endsWith(".threadCount") ? "4" : System.getProperty(key))
                .tasks(new Fixtures.Tasks())
                .start();
        hosted.awaitDefinitions(workflows);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    /** How a run ended: its result, or its failure. */
    private static String outcome(WorkflowHandle<?> run) {
        try {
            return "result " + run.result(WAIT);
        } catch (RuntimeException e) {
            return "failed " + e.getMessage();
        }
    }

    /** The output of an ended run as the server holds it. */
    private static Object rawOutput(WorkflowHandle<?> run) {
        return new com.netflix.conductor.client.http.WorkflowClient(hosted.client())
                .getWorkflow(run.workflowId(), false).getOutput();
    }

    /**
     * Runs started in pairs, native and compiled, all before any is awaited; then compared. A pair
     * ends alike (see {@link Outcomes}); a compiled run given a value its Java type does not admit
     * fails where the value arrives, with the reason given here.
     */
    private static final class Pairs {
        final List<WorkflowHandle<?>[]> runs = new ArrayList<>();
        final Map<WorkflowHandle<?>, String> refusedValue = new java.util.IdentityHashMap<>();

        void same(Supplier<WorkflowHandle<?>> nativeRun, Supplier<WorkflowHandle<?>> compiledRun) {
            runs.add(new WorkflowHandle<?>[] {nativeRun.get(), compiledRun.get()});
        }

        /** A value from outside that the compiled run's type does not admit: it fails there, with this reason. */
        void notAdmitted(Supplier<WorkflowHandle<?>> nativeRun, Supplier<WorkflowHandle<?>> compiledRun, String reason) {
            same(nativeRun, compiledRun);
            refusedValue.put(runs.get(runs.size() - 1)[1], reason);
        }

        void check() {
            List<String> report = new ArrayList<>();
            for (WorkflowHandle<?>[] pair : runs) {
                String n = outcome(pair[0]);
                String c = outcome(pair[1]);
                report.add("native:   " + n + "\ncompiled: " + c);
                System.out.println("native:   " + n + "\ncompiled: " + c);
                String reason = refusedValue.get(pair[1]);
                if (reason != null) {
                    assertTrue(c.startsWith(Outcomes.FAILED + reason + " (Fixtures$"), "expected to fail with \"" + reason + "\":\n"
                            + String.join("\n\n", report));
                    continue;
                }
                assertTrue(Outcomes.alike(n, c), String.join("\n\n", report));
                if (n.startsWith("result ")) {
                    // and the output as the server holds it, which other clients read: Java reads a
                    // number 1 as true, another client does not
                    Object no = rawOutput(pair[0]);
                    Object co = rawOutput(pair[1]);
                    report.add("native output:   " + no + "\ncompiled output: " + co);
                    assertEquals(no, co, String.join("\n\n", report));
                }
            }
        }
    }

    @Test
    void booleansSetInBranches() {
        Pairs report = new Pairs();
        for (String text : new String[] {"ab", "abcd", "abcdefg"}) {
            report.same(() -> conductor.start(Fixtures.Flags::nativeRun, text), () -> conductor.start(Fixtures.Flags::compiledRun, text));
            report.same(() -> conductor.start(Fixtures.Flags::nativeIs, text), () -> conductor.start(Fixtures.Flags::compiledIs, text));
            report.same(() -> conductor.start(Fixtures.Flags::nativeTrue, text),
                    () -> conductor.start(Fixtures.Flags::compiledTrue, text));
        }
        report.check();
    }

    @Test
    void charsSetInBranches() {
        Pairs report = new Pairs();
        for (String text : new String[] {"ab", "abcd"}) {
            report.same(() -> conductor.start(Fixtures.Chars::nativeRun, text), () -> conductor.start(Fixtures.Chars::compiledRun, text));
            report.same(() -> conductor.start(Fixtures.Chars::nativeGrade, text),
                    () -> conductor.start(Fixtures.Chars::compiledGrade, text));
            report.same(() -> conductor.start(Fixtures.Chars::nativeText, text),
                    () -> conductor.start(Fixtures.Chars::compiledText, text));
        }
        report.check();
    }

    @Test
    void charsPassedToTasks() {
        Pairs report = new Pairs();
        for (String text : new String[] {"ab", "abc", "abcd"}) {
            report.same(() -> conductor.start(Fixtures.CharInputs::nativeRun, text),
                    () -> conductor.start(Fixtures.CharInputs::compiledRun, text));
            report.same(() -> conductor.start(Fixtures.ComputedChars::nativeRun, text),
                    () -> conductor.start(Fixtures.ComputedChars::compiledRun, text));
        }
        // the input each worker was given, as the server holds it: a worker in another language
        // reads it as it is
        for (WorkflowHandle<?>[] pair : report.runs) {
            outcome(pair[0]);
            outcome(pair[1]);
            assertEquals(workerInputs(pair[0].workflowId()), workerInputs(pair[1].workflowId()),
                    "native " + pair[0].workflowId() + ", compiled " + pair[1].workflowId());
        }
        report.check();
    }

    @Test
    void hello() {
        Pairs report = new Pairs();
        report.same(() -> conductor.start(Fixtures.Hello::nativeRun, "Ana"), () -> conductor.start(Fixtures.Hello::compiledRun, "Ana"));
        report.check();
    }

    @Test
    void ship() {
        Pairs report = new Pairs();
        for (Order o : List.of(new Order("o1", Region.EU, 40, true), new Order("o2", Region.US, 10, false),
                new Order("o3", Region.APAC, 31, false), new Order("o4", null, 1, true))) {
            report.same(() -> conductor.start(Fixtures.Ship::nativeRun, o), () -> conductor.start(Fixtures.Ship::compiledRun, o));
        }
        report.check();
    }

    @Test
    void nulls() {
        Pairs report = new Pairs();
        for (Account a : List.of(new Account("vip", new Customer("Ana", "gold")), new Account("a2", new Customer("Bo", null)),
                new Account("a3", new Customer("", null)), new Account("a4", null), new Account("a5", new Customer(null, null)))) {
            report.same(() -> conductor.start(Fixtures.Nulls::nativeRun, a), () -> conductor.start(Fixtures.Nulls::compiledRun, a));
        }
        report.check();
    }

    @Test
    void resultsFromOutside() {
        Pairs report = new Pairs();
        // what the SDK's own encoder writes for a Flag (a null component left out): the runs end alike
        for (String json : List.of("{\"on\": true, \"n\": 2, \"region\": \"EU\", \"label\": \"x\"}",
                "{\"on\": false, \"n\": 7, \"region\": null}", "{\"on\": true, \"n\": 0}")) {
            report.same(() -> conductor.start(Fixtures.Outside::nativeRun, json), () -> conductor.start(Fixtures.Outside::compiledRun, json));
        }
        // what a Flag does not admit: the compiled run fails where the result arrives, and says which value
        String at = "cf_raw.output"; // the task returns a map, which is its whole output
        for (String[] row : new String[][] {
            {"{\"on\": \"true\", \"n\": 1, \"region\": \"US\", \"label\": \"x\"}", at + ".on: expected boolean, got text"},
            {"{\"on\": 0, \"n\": 7}", at + ".on: expected boolean, got the number 0"},
            {"{\"on\": true, \"n\": 1.9}", at + ".n: expected int, got the number 1.9"},
            {"{\"on\": true, \"n\": \"7\"}", at + ".n: expected int, got text"},
            {"{\"on\": true}", at + ".n: expected int, got null"},
            {"{\"on\": true, \"n\": 1, \"region\": \"MARS\"}", at + ".region: expected Region, got text"},
            {"{\"on\": false, \"n\": 1, \"label\": {\"a\": 1}}", at + ".label: expected String, got an object"},
            {"{\"on\": false, \"n\": 1, \"label\": 5}", at + ".label: expected String, got the number 5"}}) {
            report.notAdmitted(() -> conductor.start(Fixtures.Outside::nativeRun, row[0]),
                    () -> conductor.start(Fixtures.Outside::compiledRun, row[0]), row[1]);
        }
        report.check();
    }

    @Test
    void switches() {
        Pairs report = new Pairs();
        for (Object[] in : List.of(new Object[] {"Aa", 1, 4}, new Object[] {"BB", 2, 7}, new Object[] {"é世", 3, 0},
                new Object[] {"zz", 1, 0}, new Object[] {"Aa", 0, 1})) {
            report.same(() -> conductor.start(Fixtures.Switches::nativeRun, (String) in[0], (Integer) in[1], (Integer) in[2]),
                    () -> conductor.start(Fixtures.Switches::compiledRun, (String) in[0], (Integer) in[1], (Integer) in[2]));
        }
        report.check();
    }

    @Test
    void switchOnCases() {
        Pairs report = new Pairs();
        for (String team : List.of("billing", "shipping", "sales")) {
            report.same(() -> conductor.start(Fixtures.SwitchOnCases::nativeRun, team),
                    () -> conductor.start(Fixtures.SwitchOnCases::compiledRun, team));
        }
        report.check();
    }

    @Test
    void indexes() {
        Pairs report = new Pairs();
        // three items, and one: the index 2 is out of bounds, and both runs fail there
        for (List<String> items : List.of(List.of("a", "b", "c"), List.of("a"))) {
            report.same(() -> conductor.start(Fixtures.Indexes::nativeRun, items), () -> conductor.start(Fixtures.Indexes::compiledRun, items));
        }
        report.check();
        assertTrue(outcome(report.runs.get(1)[1]).startsWith(Outcomes.FAILED + "IndexOutOfBoundsException: index 2, size 1 (Fixtures$Indexes.compiledRun:"),
                outcome(report.runs.get(1)[1]));
    }

    @Test
    void computed() {
        Pairs report = new Pairs();
        for (Object[] in : List.of(new Object[] {"echo", "a ${b} é", 1.25}, new Object[] {"shout", "hi", 30.0})) {
            report.same(() -> conductor.start(Fixtures.Computed::nativeRun, (String) in[0], (String) in[1], (Double) in[2]),
                    () -> conductor.start(Fixtures.Computed::compiledRun, (String) in[0], (String) in[1], (Double) in[2]));
        }
        report.check();
    }

    /** The tasks an execution ran, by task name. */
    private static List<String> ranTasks(String workflowId) {
        Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + workflowId).addQueryParam("includeTasks", "true").build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) wf.get("tasks");
        return tasks.stream().map(t -> String.valueOf(t.get("taskDefName"))).toList();
    }

    /**
     * The name and input of each task a worker of the fixtures ran, in order, as the server holds
     * it. The input is compared as a map: the order of its keys is not part of the value.
     */
    private static List<WorkerInput> workerInputs(String workflowId) {
        Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + workflowId).addQueryParam("includeTasks", "true").build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) wf.get("tasks");
        assertNotNull(tasks, "no tasks in " + workflowId);
        return tasks.stream().map(t -> new WorkerInput(String.valueOf(t.get("taskDefName")), t.get("inputData")))
                .filter(t -> t.name().startsWith("cf_"))
                .toList();
    }

    private record WorkerInput(String name, Object input) {}

    /** The inputs in an order of their own, each with its keys in order: the order of a JSON object's keys is not part of it. */
    private static List<String> sorted(List<WorkerInput> inputs) {
        return inputs.stream().map(i -> i.name() + " " + keysInOrder(i.input())).sorted().toList();
    }

    private static Object keysInOrder(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new java.util.TreeMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), keysInOrder(v)));
            return out;
        }
        return value instanceof List<?> list ? list.stream().map(CompiledFidelityTest::keysInOrder).toList() : value;
    }

    @Test
    void aFailureComesWhereJavaComputesItBeforeAnyLaterTask() {
        Pairs report = new Pairs();
        for (Object[] in : List.of(new Object[] {10, 0, "x"}, new Object[] {10, 2, null}, new Object[] {10, 2, ""})) {
            report.same(() -> conductor.start(Fixtures.Ordering::nativeRun, (Integer) in[0], (Integer) in[1], (String) in[2]),
                    () -> conductor.start(Fixtures.Ordering::compiledRun, (Integer) in[0], (Integer) in[1], (String) in[2]));
        }
        report.check();
        // the task after the throw never ran, in either
        for (WorkflowHandle<?>[] pair : report.runs.subList(0, 2)) {
            assertEquals(false, ranTasks(pair[1].workflowId()).contains("cf_echo"), ranTasks(pair[1].workflowId()).toString());
            assertEquals(false, ranTasks(pair[0].workflowId()).contains("cf_echo"));
        }
    }

    /** Starts a workflow by name with any input, as another client or the UI would. */
    private static String startRaw(String name, Map<String, Object> input) {
        return hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.POST)
                .path("/workflow/" + name).body(input).build(), new TypeReference<String>() {}).getData();
    }

    @Test
    void inputFromAnotherClient() {
        Pairs report = new Pairs();
        // an input another client could send for (String text, int times). What the types admit is
        // used as sent: a missing text is a null one
        Map<String, Object> admitted = Map.of("times", 2);
        report.same(() -> conductor.attach(Fixtures.Values::nativeRun, startRaw("cf_values_native", admitted)),
                () -> conductor.attach(Fixtures.Values::compiledRun, startRaw("cf_values", admitted)));
        // what they do not admit fails the compiled run before its first task, and says which value
        record Row(Map<String, Object> in, String reason) {}
        for (Row row : List.of(new Row(Map.of("text", "abc"), "workflow.input.times: expected int, got null"),
                new Row(Map.of("text", "abc", "times", "3"), "workflow.input.times: expected int, got text"),
                new Row(Map.of("text", 5, "times", 2), "workflow.input.text: expected String, got the number 5"),
                new Row(Map.of("text", Map.of("a", 1), "times", 1), "workflow.input.text: expected String, got an object"),
                new Row(Map.of("times", 2.9), "workflow.input.times: expected int, got the number 2.9"),
                new Row(Map.of("text", "abc", "times", 3_000_000_000L), "workflow.input.times: expected int, got the number 3000000000"))) {
            report.notAdmitted(() -> conductor.attach(Fixtures.Values::nativeRun, startRaw("cf_values_native", row.in())),
                    () -> conductor.attach(Fixtures.Values::compiledRun, startRaw("cf_values", row.in())), row.reason());
        }
        report.check();
        // and no task of a run that failed its input check ran
        for (WorkflowHandle<?>[] pair : report.runs.subList(1, report.runs.size())) {
            assertEquals(List.of(), workerInputs(pair[1].workflowId()), pair[1].workflowId());
        }
    }

    /** Every task a compiled run made is the server's own or a worker's: none runs the workflow's Java. */
    @Test
    void aCompiledRunHasNoTaskThatRunsTheWorkflowsJava() {
        WorkflowHandle<String> run = conductor.start(Fixtures.Values::compiledRun, "abc", 2);
        assertEquals("result n=3 big=6000000 ratio=1", outcome(run));
        Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + run.workflowId()).addQueryParam("includeTasks", "true").build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) wf.get("tasks");
        for (Map<String, Object> task : tasks) {
            String type = String.valueOf(task.get("taskType"));
            assertTrue(List.of("SWITCH", "INLINE", "SET_VARIABLE", "JSON_JQ_TRANSFORM", "TERMINATE").contains(type)
                    || List.of("cf_count", "cf_echo").contains(type), "a task neither the server nor a worker of the fixtures runs: " + task);
        }
    }

    /** forEach is a DO_WHILE over the list: the same results in the same order, for any list. */
    @Test
    void forEachItem() {
        Pairs report = new Pairs();
        List<Fixtures.Line> lines = List.of(new Fixtures.Line("a", 2, 1.5), new Fixtures.Line("b", 20, 0.1));
        for (List<String> words : List.of(List.of("one", "two", "three"), List.of("only"), List.<String>of())) {
            report.same(() -> conductor.start(Fixtures.EachItem::nativeRun, words, lines),
                    () -> conductor.start(Fixtures.EachItem::compiledRun, words, lines));
        }
        report.same(() -> conductor.start(Fixtures.EachItem::nativeRun, List.of("x"), List.<Fixtures.Line>of()),
                () -> conductor.start(Fixtures.EachItem::compiledRun, List.of("x"), List.<Fixtures.Line>of()));
        // a list that is null, as Java fails on it; and an item whose task fails
        report.same(() -> conductor.start(Fixtures.EachItem::nativeRun, null, lines),
                () -> conductor.start(Fixtures.EachItem::compiledRun, null, lines));
        report.same(() -> conductor.start(Fixtures.EachItem::nativeRun, List.of("ok", "bad", "after"), lines),
                () -> conductor.start(Fixtures.EachItem::compiledRun, List.of("ok", "bad", "after"), lines));
        report.check();
        // and each worker was given the same inputs, in the same order
        for (WorkflowHandle<?>[] pair : report.runs.subList(0, 4)) {
            assertEquals(workerInputs(pair[0].workflowId()), workerInputs(pair[1].workflowId()),
                    "native " + pair[0].workflowId() + ", compiled " + pair[1].workflowId());
        }
    }

    /**
     * A task that fails in a loop fails a compiled run there: the items after it do not run. A
     * native run goes through the whole list first. Both fail for the same reason
     * (docs/compiled-workflows.md, the third difference).
     */
    @Test
    void aFailedItemEndsACompiledLoopThere() {
        List<String> words = List.of("ok", "bad", "after");
        WorkflowHandle<String> nativeRun = conductor.start(Fixtures.EachItem::nativeRun, words, List.<Fixtures.Line>of());
        WorkflowHandle<String> compiledRun = conductor.start(Fixtures.EachItem::compiledRun, words, List.<Fixtures.Line>of());
        assertEquals("failed FAILED: task take_each_task FAILED: cannot take bad", outcome(nativeRun));
        assertEquals(outcome(nativeRun), outcome(compiledRun));
        assertEquals(List.of(Map.of("text", "ok"), Map.of("text", "bad"), Map.of("text", "after")),
                workerInputs(nativeRun.workflowId()).stream().map(WorkerInput::input).toList());
        assertEquals(List.of(Map.of("text", "ok"), Map.of("text", "bad")),
                workerInputs(compiledRun.workflowId()).stream().map(WorkerInput::input).toList());
    }

    /** async and join are a FORK_JOIN: each branch's value is read after the join. */
    @Test
    void branches() {
        Pairs report = new Pairs();
        for (boolean loud : new boolean[] {true, false}) {
            report.same(() -> conductor.start(Fixtures.Branches::nativeRun, "Ada", loud),
                    () -> conductor.start(Fixtures.Branches::compiledRun, "Ada", loud));
        }
        // every branch ends well; a branch's task fails; a branch reads a value that is null
        Fixtures.Customer gold = new Fixtures.Customer("Ada", "gold");
        report.same(() -> conductor.start(Fixtures.BranchFails::nativeRun, "fine", gold),
                () -> conductor.start(Fixtures.BranchFails::compiledRun, "fine", gold));
        report.same(() -> conductor.start(Fixtures.BranchFails::nativeRun, "bad", gold),
                () -> conductor.start(Fixtures.BranchFails::compiledRun, "bad", gold));
        report.same(() -> conductor.start(Fixtures.BranchFails::nativeRun, "fine", null),
                () -> conductor.start(Fixtures.BranchFails::compiledRun, "fine", null));
        report.check();
    }

    /**
     * Branches that fail at once: the run fails with the failure of the branch written first,
     * whichever the server saw first, and each branch runs to its own end: the steps after a
     * branch's failure are not asked, those of the other branches are.
     */
    @Test
    void theBranchWrittenFirstFailsTheRun() {
        Pairs report = new Pairs();
        report.same(() -> conductor.start(Fixtures.ForkOrder::nativeTasks, "w"), () -> conductor.start(Fixtures.ForkOrder::tasks, "w"));
        report.same(() -> conductor.start(Fixtures.ForkOrder::nativeCode, "w", null), () -> conductor.start(Fixtures.ForkOrder::code, "w", null));
        report.same(() -> conductor.start(Fixtures.ForkOrder::nativeToTheEnd, "w"), () -> conductor.start(Fixtures.ForkOrder::toTheEnd, "w"));
        report.same(() -> conductor.start(Fixtures.ForkOrder::nativeJoinOrder, "w"), () -> conductor.start(Fixtures.ForkOrder::joinOrder, "w"));
        report.check();
        String joinOutcome = outcome(report.runs.get(3)[1]);
        assertTrue(joinOutcome.contains("second w") && !joinOutcome.contains("first"), joinOutcome);
        WorkflowHandle<?> tasksRun = report.runs.get(0)[1];
        WorkflowHandle<?> codeRun = report.runs.get(1)[1];
        WorkflowHandle<?> endRun = report.runs.get(2)[1];
        String tasksOutcome = outcome(tasksRun);
        assertTrue(tasksOutcome.startsWith(Outcomes.FAILED + "task ") && tasksOutcome.contains(" FAILED: ")
                && tasksOutcome.contains("first w") && !tasksOutcome.contains("second"), tasksOutcome);
        String codeOutcome = outcome(codeRun);
        assertTrue(codeOutcome.startsWith(Outcomes.FAILED + "NullPointerException") && !codeOutcome.contains("second"),
                codeOutcome);
        String endOutcome = outcome(endRun);
        assertTrue(endOutcome.startsWith(Outcomes.FAILED + "task ") && endOutcome.contains("first w"), endOutcome);
        List<String> asked = new com.netflix.conductor.client.http.WorkflowClient(hosted.client()).getWorkflow(endRun.workflowId(), true)
                .getTasks().stream().map(t -> t.getTaskDefName() + " " + t.getStatus()).toList();
        assertTrue(asked.contains("cf_echo COMPLETED") && asked.stream().noneMatch(t -> t.startsWith("cf_shout")), String.valueOf(asked));
    }

    /** A branch can hold a fork of its own, a loop, a dynamic fork and a timer. */
    @Test
    void nestedBranches() {
        Pairs report = new Pairs();
        for (List<String> words : List.of(List.of("a", "b", "c"), List.<String>of(), List.of("a", "bad"))) {
            report.same(() -> conductor.start(Fixtures.Nested::nativeRun, "Ada", words),
                    () -> conductor.start(Fixtures.Nested::compiledRun, "Ada", words));
        }
        report.check();
    }

    /** fanOut is a FORK_JOIN_DYNAMIC: one task per item, the results in item order. */
    @Test
    void fanOutItems() {
        Pairs report = new Pairs();
        List<Fixtures.Line> lines = List.of(new Fixtures.Line("a", 2, 1.5), new Fixtures.Line("b", 20, 0.1));
        for (List<String> ids : List.of(List.of("o-1", "o-2", "o-3", "o-4"), List.of("o-9"), List.<String>of())) {
            report.same(() -> conductor.start(Fixtures.FanOut::nativeRun, ids, "ups", lines),
                    () -> conductor.start(Fixtures.FanOut::compiledRun, ids, "ups", lines));
        }
        report.same(() -> conductor.start(Fixtures.FanOut::nativeRun, null, "ups", lines),
                () -> conductor.start(Fixtures.FanOut::compiledRun, null, "ups", lines));
        report.same(() -> conductor.start(Fixtures.FanOut::nativeRun, List.of("o-1"), null, lines),
                () -> conductor.start(Fixtures.FanOut::compiledRun, List.of("o-1"), null, lines));
        // one item's task fails
        report.same(() -> conductor.start(Fixtures.FanOutFails::nativeRun, List.of("a", "b")),
                () -> conductor.start(Fixtures.FanOutFails::compiledRun, List.of("a", "b")));
        report.same(() -> conductor.start(Fixtures.FanOutFails::nativeRun, List.of("a", "bad", "c")),
                () -> conductor.start(Fixtures.FanOutFails::compiledRun, List.of("a", "bad", "c")));
        report.check();
        // and the workers were given the same inputs: the tasks of a fork start in any order
        for (WorkflowHandle<?>[] pair : report.runs.subList(0, 3)) {
            assertEquals(sorted(workerInputs(pair[0].workflowId())), sorted(workerInputs(pair[1].workflowId())),
                    "native " + pair[0].workflowId() + ", compiled " + pair[1].workflowId());
        }
    }

    /** A double is compared, and passed on as it arrived: 3.0 stays 3.0, -0.0 stays -0.0. */
    @Test
    void doubles() {
        Pairs report = new Pairs();
        for (double rate : new double[] {3.0, 0.5, -0.0, 1e21, 0.1 + 0.2, Double.MIN_VALUE}) {
            report.same(() -> conductor.start(Fixtures.Doubles::nativeRun, rate), () -> conductor.start(Fixtures.Doubles::compiledRun, rate));
        }
        for (WorkflowHandle<?>[] pair : report.runs) {
            outcome(pair[0]);
            outcome(pair[1]);
            assertEquals(workerInputs(pair[0].workflowId()), workerInputs(pair[1].workflowId()),
                    "native " + pair[0].workflowId() + ", compiled " + pair[1].workflowId());
        }
        report.check();
    }

    @Test
    void values() {
        Pairs report = new Pairs();
        for (Object[] in : List.of(new Object[] {"abc", 2}, new Object[] {"abcdefghij", 300}, new Object[] {"x", 0})) {
            String text = (String) in[0];
            int times = (Integer) in[1];
            report.same(() -> conductor.start(Fixtures.Values::nativeRun, text, times),
                    () -> conductor.start(Fixtures.Values::compiledRun, text, times));
        }
        report.check();
    }

    // ------------------------------------------------------------------ the specification's conformance pairs

    @Test
    void specInts() {
        Pairs report = new Pairs();
        for (int[] in : new int[][] {{5, 3}, {3, 5}, {4, 4}, {-7, 2}, {0, 0}, {1000, 31}, {Integer.MAX_VALUE, 1}, {Integer.MIN_VALUE, -1}}) {
            report.same(() -> conductor.start(Conformance.Ints::nativeRun, in[0], in[1]),
                    () -> conductor.start(Conformance.Ints::compiledRun, in[0], in[1]));
        }
        report.check();
    }

    @Test
    void specDoubles() {
        Pairs report = new Pairs();
        Object[][] inputs = {{7.5, 2.5, 3}, {9.0, 3.0, 100}, {1.0, 0.0, 0}, {0.0, 0.0, 1}, {-3.0, 1.5, -2}, {1e300, 1e300, 2}};
        for (Object[] in : inputs) {
            double x = (Double) in[0];
            double y = (Double) in[1];
            int n = (Integer) in[2];
            report.same(() -> conductor.start(Conformance.DoubleMath::nativeRun, x, y, n),
                    () -> conductor.start(Conformance.DoubleMath::compiledRun, x, y, n));
        }
        report.check();
    }

    @Test
    void specConstants() {
        Pairs report = new Pairs();
        report.same(() -> conductor.start(Conformance.Longs::nativeRun, "t"), () -> conductor.start(Conformance.Longs::compiledRun, "t"));
        report.same(() -> conductor.start(Conformance.Constants::nativeRun, "c"),
                () -> conductor.start(Conformance.Constants::compiledRun, "c"));
        report.check();
    }

    @Test
    void specTypes() {
        Pairs report = new Pairs();
        List<Conformance.Wide> inputs = new ArrayList<>();
        inputs.add(new Conformance.Wide(41L, 42L, 0.75, 7, true, 'x', Map.of("kind", "k1"), "extra"));
        inputs.add(new Conformance.Wide(-1L, 9_007_199_254_740_991L, 0.25, -3, false, 'y', Map.of("kind", "k2", "other", "o"), Map.of("a", 1)));
        inputs.add(new Conformance.Wide(1L, 2L, 0.5, 1, true, 'c', Map.of("other", "o"), "no kind"));
        inputs.add(new Conformance.Wide(1L, 2L, 0.5, 1, null, 'c', Map.of("kind", "k"), "no flag"));
        inputs.add(new Conformance.Wide(1L, 2L, 0.5, 1, true, 'c', Map.of("kind", "k"), null));
        // longs past what a JavaScript number holds exactly
        inputs.add(new Conformance.Wide(9_007_199_254_740_993L, Long.MAX_VALUE, 0.5, 1, true, 'c', Map.of("kind", "k"), "big"));
        inputs.add(new Conformance.Wide(Long.MIN_VALUE, -9_007_199_254_740_993L, 0.5, 1, false, 'c', Map.of("kind", "k"), "small"));
        for (Conformance.Wide in : inputs) {
            report.same(() -> conductor.start(Conformance.Types::nativeRun, in), () -> conductor.start(Conformance.Types::compiledRun, in));
            report.same(() -> conductor.start(Conformance.Types::nativeCount, in), () -> conductor.start(Conformance.Types::compiledCount, in));
            report.same(() -> conductor.start(Conformance.Types::nativeRatio, in), () -> conductor.start(Conformance.Types::compiledRatio, in));
        }
        report.check();
    }

    @Test
    void specTextForms() {
        Pairs report = new Pairs();
        List<Conformance.Mixed> inputs = new ArrayList<>();
        inputs.add(new Conformance.Mixed("first", 41L, 42L, 7, 'x', true, Region.EU, List.of("a", "b"), List.of(1, 2), Map.of("kind", "k1")));
        // longs past what a JavaScript number holds exactly
        inputs.add(new Conformance.Mixed("$", 9_007_199_254_740_993L, Long.MAX_VALUE, Integer.MAX_VALUE, '$', false, Region.US, List.of(),
                List.of(), Map.of()));
        inputs.add(new Conformance.Mixed("${count}", Long.MIN_VALUE, -9_007_199_254_740_993L, -1, ' ', true, Region.APAC, List.of("a, b", "", "${x}"),
                List.of(-3), Map.of("a", "x", "b", "y", "c", "z")));
        inputs.add(new Conformance.Mixed(null, 0L, null, 0, '0', false, null, null, null, null));
        for (Conformance.Mixed in : inputs) {
            report.same(() -> conductor.start(Conformance.TextForms::nativeLong, in), () -> conductor.start(Conformance.TextForms::compiledLong, in));
            report.same(() -> conductor.start(Conformance.TextForms::nativeBeside, in),
                    () -> conductor.start(Conformance.TextForms::compiledBeside, in));
            report.same(() -> conductor.start(Conformance.TextForms::nativeLongBesideText, in),
                    () -> conductor.start(Conformance.TextForms::compiledLongBesideText, in));
            report.same(() -> conductor.start(Conformance.TextForms::nativeNested, in),
                    () -> conductor.start(Conformance.TextForms::compiledNested, in));
            report.same(() -> conductor.start(Conformance.TextForms::nativeChoice, in),
                    () -> conductor.start(Conformance.TextForms::compiledChoice, in));
            report.same(() -> conductor.start(Conformance.TextForms::nativeKept, in),
                    () -> conductor.start(Conformance.TextForms::compiledKept, in));
        }
        report.check();
    }

    @Test
    void specTexts() {
        Pairs report = new Pairs();
        List<Conformance.TextIn> inputs = List.of(
                new Conformance.TextIn("hello world", "hello", true, 'x', Region.EU, List.of("a", "b")),
                new Conformance.TextIn("hello world", "world", false, 'y', Region.US, List.of()),
                new Conformance.TextIn("hello world", "lo w", true, 'z', Region.APAC, List.of("only")),
                new Conformance.TextIn("abc", "zzz", false, '9', Region.EU, List.of()),
                new Conformance.TextIn("", "", true, ' ', Region.US, List.of("")));
        for (Conformance.TextIn in : inputs) {
            report.same(() -> conductor.start(Conformance.Texts::nativeRun, in), () -> conductor.start(Conformance.Texts::compiledRun, in));
        }
        report.check();
    }

    @Test
    void specChecks() {
        Pairs report = new Pairs();
        List<Conformance.Loose> inputs = new ArrayList<>();
        inputs.add(new Conformance.Loose("anna", Region.EU, "anna"));
        inputs.add(new Conformance.Loose("bo", Region.US, "other"));
        inputs.add(new Conformance.Loose(null, Region.APAC, null));
        inputs.add(new Conformance.Loose("no region", null, "x"));
        inputs.add(new Conformance.Loose("not text", Region.EU, 7));
        for (Conformance.Loose in : inputs) {
            report.same(() -> conductor.start(Conformance.Checks::nativeRun, in), () -> conductor.start(Conformance.Checks::compiledRun, in));
        }
        report.check();
    }

    @Test
    void specThrows() {
        Pairs report = new Pairs();
        for (String kind : List.of("runtime", "unsupported", "failed", "state", "none")) {
            report.same(() -> conductor.start(Conformance.Throws::nativeRun, kind), () -> conductor.start(Conformance.Throws::compiledRun, kind));
        }
        report.check();
    }

    @Test
    void specSteps() {
        Pairs report = new Pairs();
        report.same(() -> conductor.start(Conformance.Steps::nativeRun, "s"), () -> conductor.start(Conformance.Steps::compiledRun, "s"));
        report.check();
    }

    /** HTTP and LLM steps, against the stub the server tests start. */
    @Test
    void specHttpAndLlm() {
        Pairs report = new Pairs();
        String api = LiveServer.get().aiUrl();
        report.same(() -> conductor.start(Conformance.Http::nativeRun, api, "1042"), () -> conductor.start(Conformance.Http::compiledRun, api, "1042"));
        for (String message : List.of("I was charged twice for my order, refund please", "The app crashes at login, URGENT")) {
            report.same(() -> conductor.start(Conformance.Llm::nativeRun, message), () -> conductor.start(Conformance.Llm::compiledRun, message));
        }
        report.check();
    }
}
