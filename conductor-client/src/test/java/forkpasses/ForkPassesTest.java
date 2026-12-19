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
package forkpasses;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.WorkflowClient;
import com.netflix.conductor.common.metadata.workflow.WorkflowTask;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Lanes are a fork where the code starts them: in a loop, a fork in each pass, drawn in the loop.
 * Lanes a pass leaves running for a join after the loop are drawn joined there, and run as
 * branches of a fork around the loop, so the passes run side by side and the join waits for every
 * lane; lanes started and joined in one pass are a fork and JOIN in that pass. Every entry the code emits names the
 * graph entry it runs.
 */
class ForkPassesTest {

    public static class Tasks {
        @WorkerTask("fp_take")
        public int take(@InputParam("n") int n) {
            return n;
        }

        @WorkerTask("fp_give")
        public int give(@InputParam("n") int n) {
            return n * 10;
        }
    }

    /** One lane per pass of a doWhile, joined after the loop. */
    public static class InDoWhile {
        private final Tasks tasks;

        public InDoWhile(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "fp_do_while")
        public int run() {
            List<Future<Integer>> started = new ArrayList<>();
            doWhile("fp_passes", () -> {
                int n = started.size() + 1;
                started.add(async(() -> {
                    tasks.take(n);
                    return tasks.give(n);
                }));
            }, () -> started.size() < 3);
            join(started.toArray(new Future<?>[0]));
            return started.stream().mapToInt(Future::resultNow).sum();
        }
    }

    /** One lane per pass of a Java for loop, joined after the loop. */
    public static class InFor {
        private final Tasks tasks;

        public InFor(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "fp_for")
        public int run() {
            List<Future<Integer>> started = new ArrayList<>();
            for (int i = 1; i <= 3; i++) {
                int n = i;
                started.add(async(() -> {
                    tasks.take(n);
                    return tasks.give(n);
                }));
            }
            join(started.toArray(new Future<?>[0]));
            return started.stream().mapToInt(Future::resultNow).sum();
        }
    }

    /** Two lanes started and joined on each pass. */
    public static class JoinedInPass {
        private final Tasks tasks;

        public JoinedInPass(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "fp_joined_in_pass")
        public int run() {
            int[] sum = {0};
            int[] pass = {0};
            doWhile("fp_pairs", () -> {
                pass[0]++;
                Future<Integer> a = async(() -> tasks.take(pass[0]));
                Future<Integer> b = async(() -> tasks.give(pass[0]));
                join(a, b);
                sum[0] += a.resultNow() + b.resultNow();
            }, () -> pass[0] < 2);
            return sum[0];
        }
    }

    private static List<WorkflowTask> entries(DurableTestEnvironment server, String workflowId) {
        WorkflowClient workflows = new WorkflowClient(server.conductor().client());
        return workflows.getWorkflow(workflowId, true).getWorkflowDefinition().getTasks();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> graph(DurableTestEnvironment server, String workflowId) {
        WorkflowClient workflows = new WorkflowClient(server.conductor().client());
        Map<String, Object> nativeMeta = (Map<String, Object>) workflows.getWorkflow(workflowId, false)
                .getWorkflowDefinition().getMetadata().get("native");
        return (List<Map<String, Object>>) nativeMeta.get("graph");
    }

    private static String shape(WorkflowTask e) {
        Map<String, Object> m = e.getMetadata();
        String out = e.getTaskReferenceName() + " " + e.getType() + " -> " + m.get("graphRef");
        for (List<WorkflowTask> branch : e.getForkTasks()) {
            out += " " + branch.stream().map(t -> t.getTaskReferenceName() + "->" + t.getMetadata().get("graphRef")).toList();
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static String drawn(Map<String, Object> e) {
        String out = e.get("taskReferenceName") + " " + e.get("type");
        if (e.get("joinOn") instanceof List<?> on && !on.isEmpty()) {
            out += " on " + on;
        }
        if (e.get("forkTasks") instanceof List<?> branches) {
            for (Object b : branches) {
                out += " " + ((List<Map<String, Object>>) b).stream().map(t -> t.get("taskReferenceName")).toList();
            }
        }
        if (e.get("loopOver") instanceof List<?> body) {
            out += " " + ((List<Map<String, Object>>) body).stream().map(ForkPassesTest::drawn).toList();
        }
        return out;
    }

    /**
     * The lanes of each pass are a fork, drawn in the loop, and the code's join after the loop is
     * drawn there. When the code runs, the forks of the passes are branches of a fork around the
     * loop, each with the JOIN the engine needs after a fork, so the passes run side by side; the
     * code's join is that fork's JOIN and completes only after every lane. The fork around the
     * loop and the passes' JOINs run no graph entry.
     */
    private static void assertAForkInEachPass(DurableTestEnvironment server, String workflowId, String loop) {
        List<WorkflowTask> entries = entries(server, workflowId);
        assertEquals(List.of(
                        "fork_passes FORK_JOIN -> null [fork->fork, fork_join->null]"
                                + " [fork_2->fork, fork_2_join->null] [fork_3->fork, fork_3_join->null]",
                        "join JOIN -> join"),
                entries.stream().map(ForkPassesTest::shape).toList());
        for (int pass = 1; pass <= 3; pass++) {
            WorkflowTask passFork = entries.get(0).getForkTasks().get(pass - 1).get(0);
            assertEquals(List.of(pass), passFork.getMetadata().get("passes"));
            assertEquals(List.of(pass == 1 ? "fp_take" : "fp_take_" + pass, pass == 1 ? "fp_give" : "fp_give_" + pass),
                    passFork.getForkTasks().get(0).stream().map(WorkflowTask::getTaskReferenceName).toList());
        }
        // the code's join completes after every lane
        Map<String, Long> ended = new java.util.HashMap<>();
        new WorkflowClient(server.conductor().client()).getWorkflow(workflowId, true).getTasks()
                .forEach(t -> ended.put(t.getReferenceTaskName(), t.getEndTime()));
        for (String give : List.of("fp_give", "fp_give_2", "fp_give_3")) {
            assertTrue(ended.get("join") >= ended.get(give), give + " ended after the join");
        }
        // a for loop is named after its line, as the running code names it
        String named = String.valueOf(((List<?>) entries.get(0).getForkTasks().get(0).get(0).getMetadata().get("loops")).get(0));
        assertTrue(named.startsWith(loop), named);
        assertEquals(List.of(named + " DO_WHILE [fork FORK_JOIN [fp_take, fp_give]]", "join JOIN on [fp_give]"),
                graph(server, workflowId).stream().map(ForkPassesTest::drawn).toList());
    }

    @Test
    void lanesStartedOnEachPassOfADoWhileAreAForkInEachPass() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(InDoWhile.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(InDoWhile::run);
            assertEquals(60, handle.result(Duration.ofSeconds(30)));
            assertAForkInEachPass(server, handle.workflowId(), "fp_passes");
        }
    }

    @Test
    void lanesStartedOnEachPassOfAJavaLoopAreAForkInEachPass() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(InFor.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(InFor::run);
            assertEquals(60, handle.result(Duration.ofSeconds(30)));
            assertAForkInEachPass(server, handle.workflowId(), "InFor_loop_");
        }
    }

    @Test
    void lanesStartedAndJoinedInOnePassAreAForkInThatPass() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(JoinedInPass.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(JoinedInPass::run);
            assertEquals(1 + 10 + 2 + 20, handle.result(Duration.ofSeconds(30)));
            assertEquals(List.of(
                            "fork FORK_JOIN -> fork [fp_take->fp_take] [fp_give->fp_give]",
                            "fork_join JOIN -> fork_join",
                            "fork_2 FORK_JOIN -> fork [fp_take_2->fp_take] [fp_give_2->fp_give]",
                            "fork_2_join JOIN -> fork_join"),
                    entries(server, handle.workflowId()).stream().map(ForkPassesTest::shape).toList());
            assertEquals(List.of("fp_pairs DO_WHILE [fork FORK_JOIN [fp_take] [fp_give], fork_join JOIN on [fp_take, fp_give]]"),
                    graph(server, handle.workflowId()).stream().map(ForkPassesTest::drawn).toList());
        }
    }
}
