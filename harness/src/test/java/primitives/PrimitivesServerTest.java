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
package primitives;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.testing.DurableReplay;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.client.http.WorkflowClient;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import servertest.LiveServer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every primitive's workflow against a real server, one test each, run at once: what it returned,
 * what the execution shows, and a replay of each execution against its code. One file per
 * primitive; read them in this order:
 *
 * <pre>
 *   TaskCalls     calling tasks: by stub, by name
 *   SwitchCase    decisions: if, switch (plain Java) and switchOn
 *   Loops         for, while, do-while (plain Java), doWhile, forEach, repeatUntil
 *   Parallel      async, join, fanOut
 *   SubWorkflows  child, startWorkflow
 *   Timers        sleep, sleepUntil, awaitCondition with a timeout, @Schedule
 *   Messages      @Variable, @Signal, @Update, @Query
 *   Errors        retries, TaskFailure, compensation, failing the run
 *   SideEffects   once, now, random, workflowId
 *   SystemTasks   http, event, human, external, llm, mcp, agent
 * </pre>
 *
 * SystemTasks calls the MCP server and A2A agent of stubs/ai_stub.py, which {@link LiveServer} runs.
 */
@Tag("server")
@Execution(ExecutionMode.CONCURRENT)
class PrimitivesServerTest {

    private static final Duration WAIT = Duration.ofMinutes(3);

    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        conductor.workflows(TaskCalls.class, SwitchCase.class, Loops.class, Parallel.class, SubWorkflows.class,
                        SubWorkflows.Child.class, Timers.class, Messages.class, Errors.class, SideEffects.class,
                        SystemTasks.class)
                .tasks(new TaskCalls.Tasks(), new SwitchCase.Tasks(), new Loops.Tasks(), new Parallel.Tasks(),
                        new SubWorkflows.Tasks(), new Timers.Tasks(), new Messages.Tasks(), new Errors.Tasks(),
                        new SideEffects.Tasks())
                .start();
        hosted.awaitDefinitions(TaskCalls.class, SwitchCase.class, Loops.class, Parallel.class, SubWorkflows.class,
                SubWorkflows.Child.class, Timers.class, Messages.class, Errors.class, SideEffects.class, SystemTasks.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @Test
    void taskCalls() throws Exception {
        WorkflowHandle<String> run = conductor.start(TaskCalls::run, "eu");
        assertEquals("1250+125/10", run.result(WAIT), "stub and by-name calls");
        Execution e = Execution.of(run);
        assertTrue(e.has("p_quote_2"), "a second call of a task is its own step");
        assertTrue(e.has("tax_check"), "a reference name of your choosing");
        replays(TaskCalls.class, run);
    }

    @Test
    void resultsAsFutures() {
        WorkflowHandle<String> first = conductor.start(TaskCalls::run, "eu");
        WorkflowHandle<String> second = conductor.start(TaskCalls::run, "eu");
        CompletableFuture<String> a = first.resultAsync();
        CompletableFuture<String> b = second.resultAsync();
        CompletableFuture.allOf(a, b).orTimeout(WAIT.toSeconds(), TimeUnit.SECONDS).join();
        assertEquals("1250+125/10", a.join());
        assertEquals("1250+125/10", b.join());
    }

    @Test
    void decisions() throws Exception {
        for (SwitchCase.Order order : List.of(
                new SwitchCase.Order("gift-1", true, 1, "eu", SwitchCase.Size.SMALL),
                new SwitchCase.Order("o-2", false, 20, "us", SwitchCase.Size.LARGE),
                new SwitchCase.Order("o-3", false, 5, "apac", SwitchCase.Size.MEDIUM))) {
            WorkflowHandle<List<String>> run = conductor.start(SwitchCase::run, order);
            List<String> expected = new ArrayList<>();
            expected.add(order.rush() ? "courier" : "post");
            if (order.qty() > 10) {
                expected.add("pallet");
            }
            expected.add(order.qty() == 1 ? "envelope" : order.qty() < 10 ? "box" : "crate");
            expected.add(switch (order.region()) { case "eu" -> "dhl"; case "us" -> "ups"; default -> "local"; });
            expected.add(switch (order.size()) { case SMALL -> "small-van"; case LARGE -> "truck"; default -> "van"; });
            expected.add(order.region().equals("eu") ? "label-eu" : "label-intl");
            expected.add(switch (order.region()) { case "eu" -> "eu-carrier"; case "us" -> "us-carrier"; default -> "any-carrier"; });
            expected.add(order.id().startsWith("gift") ? "wrapped" : "plain");
            assertEquals(expected, run.result(WAIT), order.id() + ": every decision took its arm");
            Execution x = Execution.of(run);
            assertTrue(String.valueOf(order.rush()).equals(x.caseTaken("if_rush")) || (!order.rush() && x.ran("if_rush")),
                    order.id() + ": the if is a SWITCH named after its condition");
            assertTrue(order.region().equals(x.caseTaken("carrier")) || x.ran("carrier"),
                    order.id() + ": switchOn is a SWITCH with the name given");
            assertTrue(x.count("SWITCH") >= 7, order.id() + ": every decision whose arms call a task is drawn");
            replays(SwitchCase.class, run);
        }
    }

    @Test
    void loops() throws Exception {
        WorkflowHandle<List<String>> run = conductor.start(Loops::run, "loops-" + System.nanoTime());
        assertEquals(List.of("for-1", "for-2", "each-a", "each-b", "checked 3", "do-1", "do-2", "1x1", "1x2", "2x1",
                "2x2", "attempt-1", "attempt-2", "attempt-3", "x", "y", "z", "polled 3"), run.result(WAIT),
                "every loop ran its passes");
        Execution l = Execution.of(run);
        assertTrue(l.loopsOf("p_step_12").contains("retry_until_ok"), "doWhile tags its body with the loop's name");
        assertEquals(2, l.loopsOf("p_step_8").size(), "nested Java loops are both on the inner calls");
        assertEquals(2, l.count("DO_WHILE"), "forEach and repeatUntil run on the server");
        replays(Loops.class, run);
    }

    @Test
    void parallel() throws Exception {
        WorkflowHandle<List<String>> run = conductor.start(Parallel::run, List.of("a", "b"));
        assertEquals(List.of("left", "right-1+right-2", "lone", "lane-a", "lane-b", "fan-a", "fan-b", "fan2-a", "fan2-b"),
                run.result(WAIT), "lanes, a fan-out per item");
        Execution p = Execution.of(run);
        assertTrue(p.count("FORK") >= 3, "async is a FORK_JOIN");
        assertTrue(p.has("by_item"), "fanOut is a dynamic fork");
        replays(Parallel.class, run);
    }

    @Test
    void subWorkflows() throws Exception {
        WorkflowHandle<String> run = conductor.start(SubWorkflows::run, 3);
        assertEquals("6/12/14", run.result(WAIT), "a child, two side by side");
        Execution s = Execution.of(run);
        assertEquals(3, s.count("SUB_WORKFLOW"));
        assertEquals(2, s.count("START_WORKFLOW"));
        replays(SubWorkflows.class, run);
    }

    @Test
    void messages() throws Exception {
        WorkflowHandle<String> run = conductor.start(Messages::run, "ana");
        assertEquals(1, run.update(Messages::add, "apple"), "an update returns its handler's value");
        assertEquals(2, run.update(Messages::add, "pear"));
        assertEquals(2, run.query(Messages::count), "a query reads the state");
        run.signal(Messages::checkout);
        assertEquals("ana: order of 2", run.result(WAIT), "the signal woke the code");
        assertEquals(Boolean.TRUE, new WorkflowClient(hosted.client()).getWorkflow(run.workflowId(), false)
                .getVariables().get("checkedOut"), "variables are on the execution");
        replays(Messages.class, run);
    }

    @Test
    void errors() throws Exception {
        String stamp = String.valueOf(System.nanoTime());
        WorkflowHandle<List<String>> paid = conductor.start(Errors::run, new Errors.Purchase("ok-" + stamp, 50, false));
        assertEquals(List.of("ok after 3", "reserved seat", "reserved meal", "paid 50"), paid.result(WAIT),
                "retries absorb a flaky task");
        assertEquals(3, Execution.of(paid).attempts("p_flaky"), "the flaky task ran three times");

        WorkflowHandle<List<String>> declined = conductor.start(Errors::run, new Errors.Purchase("no-" + stamp, 500, false));
        assertEquals(List.of("ok after 3", "reserved seat", "reserved meal", "p_pay FAILED_WITH_TERMINAL_ERROR",
                "released meal", "released seat"), declined.result(WAIT), "a declined payment is compensated, last first");

        WorkflowHandle<List<String>> fails = conductor.start(Errors::run, new Errors.Purchase("fail-" + stamp, 500, true));
        String reason = failure(fails);
        assertTrue(reason != null && reason.contains("declined: ok after 3"),
                "WorkflowFailedException fails the run with its reason: " + reason);
        Throwable failedAsync = fails.resultAsync().handle((result, error) -> error).join();
        assertInstanceOf(WorkflowFailedException.class, failedAsync, "resultAsync of a failed run");
        replays(Errors.class, paid, declined, fails);
    }

    @Test
    void sideEffects() throws Exception {
        WorkflowHandle<SideEffects.Seen> run = conductor.start(SideEffects::run, "ord");
        SideEffects.Seen v = run.result(WAIT);
        assertTrue(v.id().startsWith("ord-") && v.id().equals(v.id2()), "once is recorded, not run again");
        assertTrue(v.roll() >= 0 && v.roll() < 1 && v.roll2() >= 0 && v.roll2() < 1, "random is in [0, 1)");
        assertTrue(!v.at2().isBefore(v.at()), "now does not go back");
        assertEquals(run.workflowId(), v.workflowId(), "workflowId is this run's");
        replays(SideEffects.class, run);
    }

    @Test
    void systemTasks() throws Exception {
        WorkflowHandle<List<String>> run = conductor.start(SystemTasks::run, new SystemTasks.Ai(LiveServer.get().aiUrl()));
        run.completeTask("review", new SystemTasks.Answer("ops-bot", true), WAIT);
        run.completeTask("delivered", new SystemTasks.Delivery("at the door"), WAIT);
        assertEquals(List.of("http: kitchensink-agent", "human: ops-bot", "external: at the door", "llm: unavailable",
                "mcp tools: 2", "mcp call: Sunny and 18C in Paris", "agent: Agent reply: Check order 7 has been reviewed."),
                run.result(WAIT), "each answered");
        assertTrue(Execution.of(run).has("announce"), "the event was published");
        replays(SystemTasks.class, run);
    }

    @Test
    void timers() throws Exception {
        WorkflowHandle<String> run = conductor.start(Timers::run, new Timers.Ticks(2));
        assertEquals("waited and timed out", run.result(WAIT), "slept, then gave up waiting");
        assertEquals(4, Execution.of(run).count("WAIT"), "one WAIT per sleep, one for sleepUntil, one for awaitCondition");
        Map<String, Object> schedule = get("/scheduler/schedules/p_timers_weekdays", false);
        assertNotNull(schedule, "@Schedule registered the schedule");
        assertEquals(Boolean.TRUE, schedule.get("paused"), "the schedule is registered paused");
        replays(Timers.class, run);
    }

    /** Runs the code again against each recorded execution, as a worker does, and fails on any difference. */
    private static void replays(Class<?> workflow, WorkflowHandle<?>... runs) throws Exception {
        Path dir = Files.createTempDirectory("primitives");
        for (WorkflowHandle<?> run : runs) {
            Path file = dir.resolve(run.workflowId() + ".json");
            Files.writeString(file, new ObjectMapper().writeValueAsString(get("/workflow/" + run.workflowId(), true)));
            DurableReplay.assertCompatible(workflow, file);
        }
    }

    /** The reason a run failed with, or null when it did not fail. */
    private static String failure(WorkflowHandle<?> run) {
        try {
            run.result(WAIT);
            return null;
        } catch (RuntimeException e) {
            return e.getMessage();
        }
    }

    private static Map<String, Object> get(String path, boolean includeTasks) {
        ConductorClientRequest.Builder request =
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path(path);
        if (includeTasks) {
            request.addQueryParam("includeTasks", true);
        }
        return hosted.client().execute(request.build(), new TypeReference<Map<String, Object>>() {}).getData();
    }

    /** What the server recorded for a run: its tasks by reference name. */
    private record Execution(List<Map<String, Object>> tasks) {

        @SuppressWarnings("unchecked")
        static Execution of(WorkflowHandle<?> run) {
            return new Execution((List<Map<String, Object>>) get("/workflow/" + run.workflowId(), true).get("tasks"));
        }

        boolean has(String ref) {
            return tasks.stream().anyMatch(t -> ref.equals(t.get("referenceTaskName")));
        }

        boolean ran(String ref) {
            return tasks.stream().anyMatch(t -> ref.equals(t.get("referenceTaskName")) && "COMPLETED".equals(t.get("status")));
        }

        long attempts(String ref) {
            return tasks.stream().filter(t -> ref.equals(t.get("referenceTaskName"))).count();
        }

        long count(String taskType) {
            return tasks.stream().filter(t -> taskType.equals(t.get("taskType"))).count();
        }

        String caseTaken(String ref) {
            for (Map<String, Object> t : tasks) {
                if (ref.equals(t.get("referenceTaskName")) && t.get("outputData") instanceof Map<?, ?> out
                        && out.get("selectedCase") != null) {
                    return String.valueOf(out.get("selectedCase"));
                }
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        List<String> loopsOf(String ref) {
            for (Map<String, Object> t : tasks) {
                if (ref.equals(t.get("referenceTaskName")) && t.get("workflowTask") instanceof Map<?, ?> entry
                        && entry.get("metadata") instanceof Map<?, ?> metadata && metadata.get("loops") instanceof List<?> loops) {
                    return (List<String>) loops;
                }
            }
            return List.of();
        }
    }
}
