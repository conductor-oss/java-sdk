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
package examples.deterministic;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import examples.deterministic.Primitives.Order;
import examples.deterministic.Primitives.Paid;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Each workflow of {@link Primitives}: what it returns, and the Conductor task its Java becomes. */
class PrimitivesTest {

    private static final Order ORDER = new Order("o-1", "ana", "PT", List.of("mug", "tea", "pot"), 4_250, false);

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Primitives.class).tasks(new Primitives.Tasks());

    @Test
    void aTaskCallIsASimpleTask() {
        assertEquals("to ana: paid, thank you: PAY-ana-4250", env.start(Primitives::workerTask, ORDER).result());
        assertTrue(types("primitive_worker_task").contains("SIMPLE"));
    }

    @Test
    void aTaskNamedByAValueIsADynamicTask() {
        assertEquals("o-1 leaves by truck", env.start(Primitives::dynamicTask, ORDER).result());
        assertEquals("o-2 flies tonight",
                env.start(Primitives::dynamicTask, new Order("o-2", "bo", "US", List.of("mug"), 900, true)).result());
        // one task in the definition: the server reads its name from the value when it gets there
        Map<String, Object> dynamic = entry("primitive_dynamic_task", "dynamic_task");
        assertEquals("DYNAMIC", dynamic.get("type"));
        assertEquals("taskToRun", dynamic.get("dynamicTaskNameParam"));
    }

    @Test
    void httpIsAnHttpTask() {
        env.http("get_order").respond("""
                {"id": "1042", "customer": "ana", "status": "paid", "total": 42.5}""");
        env.http("create_shipment").respond("""
                {"shipmentId": "S-1", "orderId": "1042", "carrier": "dhl"}""");
        assertEquals("ana's order 1042 ships as S-1 with dhl", env.start(Primitives::httpTask, "http://api", "1042").result());
        assertTrue(types("primitive_http").contains("HTTP"));
        assertTrue(!types("primitive_http").contains("SIMPLE"), "no worker is involved");
    }

    @Test
    void anIfIsASwitch() {
        assertEquals("road:o-1", env.start(Primitives::ifElse, ORDER).result());
        assertEquals("air:o-2", env.start(Primitives::ifElse, new Order("o-2", "bo", "US", List.of("mug"), 900, true)).result());
        assertEquals("sea:o-3", env.start(Primitives::ifElse, new Order("o-3", "cy", "US", List.of("mug"), 900, false)).result());
        assertEquals("held for REVIEW-o-4",
                env.start(Primitives::ifElse, new Order("o-4", "di", "PT", List.of("sofa"), 80_000, false)).result());
        assertTrue(types("primitive_if_else").contains("SWITCH"));
    }

    @Test
    void switchOnIsASwitchWithACasePerValue() {
        assertEquals("road:o-1", env.start(Primitives::switchCases, ORDER).result());
        assertEquals("air:o-2", env.start(Primitives::switchCases, new Order("o-2", "bo", "US", List.of("mug"), 900, false)).result());
        assertEquals("sea:o-3", env.start(Primitives::switchCases, new Order("o-3", "cy", "BR", List.of("mug"), 900, false)).result());
        Map<String, Object> byCountry = entry("primitive_switch", "by_country");
        assertEquals("SWITCH", byCountry.get("type"));
        assertEquals(Set.of("PT", "US"), ((Map<?, ?>) byCountry.get("decisionCases")).keySet());
    }

    @Test
    void asyncAndJoinAreAForkJoin() {
        assertEquals(new Paid("PAY-ana-4250", 21), env.start(Primitives::forkJoin, ORDER).result());
        Map<String, Object> fork = entry("primitive_fork_join", "fork");
        assertEquals("FORK_JOIN", fork.get("type"));
        assertEquals(2, ((List<?>) fork.get("forkTasks")).size(), "a branch per async");
        assertTrue(types("primitive_fork_join").contains("JOIN"));
    }

    @Test
    void fanOutIsADynamicFork() {
        assertEquals(List.of("mug reserved for o-1", "tea reserved for o-1", "pot reserved for o-1"),
                env.start(Primitives::dynamicFork, ORDER).result());
        assertEquals(List.of(), env.start(Primitives::dynamicFork, new Order("o-5", "eve", "PT", List.of(), 0, false)).result());
        assertEquals("FORK_JOIN_DYNAMIC", entry("primitive_dynamic_fork", "reserve_each").get("type"));
    }

    @Test
    void forEachIsADoWhile() {
        assertEquals(List.of("packed mug", "packed tea", "packed pot"), env.start(Primitives::loop, ORDER).result());
        assertEquals(List.of(), env.start(Primitives::loop, new Order("o-5", "eve", "PT", List.of(), 0, false)).result());
        assertEquals("DO_WHILE", entry("primitive_loop", "pack_each").get("type"));
    }

    @Test
    void childIsASubWorkflow() {
        assertEquals("o-1 paid as PAY-ana-4250, fraud score 21", env.start(Primitives::subWorkflow, ORDER).result());
        assertEquals("SUB_WORKFLOW", entry("primitive_sub_workflow", "primitive_fork_join").get("type"));
        assertEquals("START_WORKFLOW", entry("primitive_sub_workflow", "start_primitive_wait").get("type"));
    }

    @Test
    void sleepIsAWait() {
        assertEquals("to ana: how was your order?", env.start(Primitives::waitStep, ORDER).result());
        assertEquals("WAIT", entry("primitive_wait", "sleep").get("type"));
    }

    @Test
    void anEarlyReturnAndAThrowAreTerminate() {
        assertEquals("PAY-ana-4250", env.start(Primitives::terminate, ORDER).result());
        assertEquals("nothing to charge",
                env.start(Primitives::terminate, new Order("o-6", "fay", "PT", List.of("sample"), 0, false)).result());
        WorkflowFailedException failed = assertThrows(WorkflowFailedException.class,
                () -> env.start(Primitives::terminate, new Order("o-7", "gus", "PT", List.of(), 100, false)).result());
        assertTrue(failed.getMessage().contains("order o-7 has no items"), failed.getMessage());
        assertTrue(types("primitive_terminate").contains("TERMINATE"));
    }

    /** Every workflow here is compiled, and none of its tasks runs the workflow's Java. */
    @Test
    void everyWorkflowIsCompiledIntoTasksTheServerOrAWorkerRuns() {
        Set<String> server = Set.of("DYNAMIC", "HTTP", "SWITCH", "FORK_JOIN", "JOIN", "FORK_JOIN_DYNAMIC", "DO_WHILE", "SUB_WORKFLOW",
                "START_WORKFLOW", "WAIT", "TERMINATE", "INLINE", "JSON_JQ_TRANSFORM", "SET_VARIABLE");
        Set<String> workers = Set.of("charge_card", "send_email", "fraud_score", "book_courier", "review_order", "reserve_stock",
                "pack_item", "ship_by_air", "ship_by_road");
        List<Map<String, Object>> definitions = Conductor.definitions(Primitives.class);
        assertEquals(11, definitions.size());
        for (Map<String, Object> definition : definitions) {
            assertTrue(((Map<?, ?>) definition.get("metadata")).containsKey("compiled"), definition.get("name") + " is compiled");
            for (Map<String, Object> task : tasks(definition)) {
                String type = String.valueOf(task.get("type"));
                assertTrue(server.contains(type) || type.equals("SIMPLE") && workers.contains(task.get("name")),
                        definition.get("name") + " has a task neither the server nor a worker runs: " + task);
            }
        }
    }

    private static Map<String, Object> definition(String name) {
        return Conductor.definitions(Primitives.class).stream().filter(d -> name.equals(d.get("name"))).findFirst().orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tasks(Map<String, Object> definition) {
        List<Map<String, Object>> all = new java.util.ArrayList<>();
        Entries.forEachEntry((List<Map<String, Object>>) definition.get("tasks"), all::add);
        return all;
    }

    private static Set<String> types(String workflow) {
        Set<String> types = new LinkedHashSet<>();
        tasks(definition(workflow)).forEach(t -> types.add(String.valueOf(t.get("type"))));
        return types;
    }

    private static Map<String, Object> entry(String workflow, String ref) {
        return tasks(definition(workflow)).stream().filter(t -> ref.equals(t.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no " + ref + " in " + workflow));
    }
}
