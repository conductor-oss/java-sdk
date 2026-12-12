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
import org.conductoross.conductor.sdk.Functions;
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

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        Class<?>[] workflows = {Fixtures.Hello.class, Fixtures.Ship.class, Fixtures.Glue.class, Fixtures.Nulls.class,
            Fixtures.Values.class, Fixtures.Outside.class, Fixtures.Switches.class, Fixtures.Computed.class,
            Fixtures.Ordering.class, Fixtures.SwitchOnCases.class, Fixtures.Indexes.class, Fixtures.Flags.class, Fixtures.Chars.class,
            Fixtures.CharInputs.class, Fixtures.ComputedChars.class, Fixtures.CollectionsJavaChanges.class};
        // a few threads per code and glue type: this suite's runs are few, and the server is shared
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

    /** Runs started in pairs, native and compiled, all before any is awaited; then compared. */
    private static final class Pairs {
        final List<WorkflowHandle<?>[]> runs = new ArrayList<>();

        void same(Supplier<WorkflowHandle<?>> nativeRun, Supplier<WorkflowHandle<?>> compiledRun) {
            runs.add(new WorkflowHandle<?>[] {nativeRun.get(), compiledRun.get()});
        }

        void check() {
            List<String> report = new ArrayList<>();
            for (WorkflowHandle<?>[] pair : runs) {
                String n = outcome(pair[0]);
                String c = outcome(pair[1]);
                report.add("native:   " + n + "\ncompiled: " + c);
                System.out.println("native:   " + n + "\ncompiled: " + c);
                assertEquals(n, c, String.join("\n\n", report));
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

    /**
     * A list or map Java changes in a loop or a try block reaches the next task as Java left it, and
     * a list a record holds that the loop only reads keeps what it had. Each row: the workflow, its
     * input, and the result both the native and the compiled run must give.
     */
    @Test
    void collectionsJavaChangesInALoopOrATryBlock() {
        record Row(String what, Functions.Fn1<Fixtures.CollectionsJavaChanges, String, String> nativeRun,
                Functions.Fn1<Fixtures.CollectionsJavaChanges, String, String> compiledRun, String text, String expected) {}
        List<Row> rows = List.of(
                new Row("list filled in a loop", Fixtures.CollectionsJavaChanges::nativeLoopList,
                        Fixtures.CollectionsJavaChanges::compiledLoopList, "abc", "[0, 1, 2]"),
                new Row("list filled in a loop, no turns", Fixtures.CollectionsJavaChanges::nativeLoopList,
                        Fixtures.CollectionsJavaChanges::compiledLoopList, "", "[]"),
                new Row("map changed in a loop", Fixtures.CollectionsJavaChanges::nativeLoopMap,
                        Fixtures.CollectionsJavaChanges::compiledLoopMap, "abc", "{k=v2}"),
                new Row("map changed in a loop, no turns", Fixtures.CollectionsJavaChanges::nativeLoopMap,
                        Fixtures.CollectionsJavaChanges::compiledLoopMap, "", "{k=init}"),
                new Row("list changed in a try block", Fixtures.CollectionsJavaChanges::nativeTryList,
                        Fixtures.CollectionsJavaChanges::compiledTryList, "abc", "[bc]"),
                new Row("list changed in a catch block", Fixtures.CollectionsJavaChanges::nativeTryList,
                        Fixtures.CollectionsJavaChanges::compiledTryList, "", "[none]"),
                new Row("list a helper fills in a loop", Fixtures.CollectionsJavaChanges::nativeHelperList,
                        Fixtures.CollectionsJavaChanges::compiledHelperList, "abc", "[a, h0, h1, h2]"),
                new Row("list a record holds, only read in the loop", Fixtures.CollectionsJavaChanges::nativeHeldRead,
                        Fixtures.CollectionsJavaChanges::compiledHeldRead, "abc", "{names=[a]} [0, 1, 2]"));
        List<WorkflowHandle<String>[]> runs = new ArrayList<>();
        for (Row row : rows) {
            @SuppressWarnings("unchecked")
            WorkflowHandle<String>[] pair = new WorkflowHandle[] {
                conductor.start(row.nativeRun(), row.text()), conductor.start(row.compiledRun(), row.text())};
            runs.add(pair);
        }
        List<String> report = new ArrayList<>();
        boolean allMatch = true;
        for (int i = 0; i < rows.size(); i++) {
            Row row = rows.get(i);
            String n = outcome(runs.get(i)[0]);
            String c = outcome(runs.get(i)[1]);
            boolean ok = n.equals("result " + row.expected()) && c.equals("result " + row.expected());
            allMatch &= ok;
            report.add(String.format("%s %-45s \"%s\"  expected %s%n      native:   %s%n      compiled: %s",
                    ok ? "ok  " : "FAIL", row.what(), row.text(), row.expected(), n, c));
        }
        System.out.println(String.join("\n", report));
        assertTrue(allMatch, String.join("\n", report));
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
    void glue() {
        Pairs report = new Pairs();
        for (String text : List.of("here is [code] for you", "nothing here")) {
            report.same(() -> conductor.start(Fixtures.Glue::nativeRun, text), () -> conductor.start(Fixtures.Glue::compiledRun, text));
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
        for (String json : List.of("{\"on\": true, \"n\": 2, \"region\": \"EU\", \"label\": \"x\"}",
                "{\"on\": \"true\", \"n\": 1.9, \"region\": \"US\", \"label\": 5}",
                "{\"on\": 0, \"n\": \"7\"}", "{\"on\": \"1\"}", "{\"on\": true, \"region\": \"MARS\"}",
                "{\"on\": false, \"label\": {\"a\": 1}}")) {
            report.same(() -> conductor.start(Fixtures.Outside::nativeRun, json), () -> conductor.start(Fixtures.Outside::compiledRun, json));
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
        report.same(() -> conductor.start(Fixtures.Indexes::nativeRun, List.of("a", "b", "c")),
                () -> conductor.start(Fixtures.Indexes::compiledRun, List.of("a", "b", "c")));
        report.check();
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

    /** In the name of a compiled run's own tasks, which Java runs: {@code <workflow>.v<n>.glue.<hash>}. */
    private static final String GLUE_TASK = ".glue.";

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
                .filter(t -> t.name().startsWith("cf_") && !t.name().contains(GLUE_TASK))
                .toList();
    }

    private record WorkerInput(String name, Object input) {}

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
        for (Map<String, Object> in : List.<Map<String, Object>>of(Map.of("text", "abc"), Map.of("text", "abc", "times", "3"),
                Map.of("text", 5, "times", 2), Map.of("text", Map.of("a", 1), "times", 1), Map.of("times", 2.9))) {
            report.same(() -> conductor.attach(Fixtures.Values::nativeRun, startRaw("cf_values_native", in)),
                    () -> conductor.attach(Fixtures.Values::compiledRun, startRaw("cf_values", in)));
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
}
