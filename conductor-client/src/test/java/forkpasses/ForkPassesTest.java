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
 * Lanes started in a loop, as {@code specs/native-workflows/02-protocol.md} lowers them. Running:
 * lanes still running at the next durable call are one FORK_JOIN with a branch per lane, and a
 * {@code join} there is its JOIN, which waits for them ("async x2 then join"); each lane's entries
 * stay in its branch (paths rule P4). Drawn (§ Discovery): the code does not join the lanes next in
 * the loop, so the fork in the loop has a JOIN that does not wait, and the later {@code join} is a
 * JOIN of its own, with {@code waitForFork}. Lanes started and joined in one pass are a fork and
 * JOIN in that pass. A Java loop is code: its lanes are the same fork, with no loop around it.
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
        String out = e.getTaskReferenceName() + " " + e.getType();
        for (List<WorkflowTask> branch : e.getForkTasks()) {
            out += " " + branch.stream().map(WorkflowTask::getTaskReferenceName).toList();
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
     * The lanes of every pass are branches of one fork, since the code does nothing durable until
     * its join after the loop, and that fork's JOIN is the code's join: it waits for every lane.
     * In a doWhile, each lane's entries are tagged with the pass that started it; a Java loop is
     * code and tags nothing.
     */
    private static void assertAForkInEachPass(DurableTestEnvironment server, String workflowId, String loop) {
        List<WorkflowTask> entries = entries(server, workflowId);
        assertEquals(List.of(
                        "fork FORK_JOIN [fp_take, fp_give] [fp_take_2, fp_give_2] [fp_take_3, fp_give_3]",
                        "fork_join JOIN"),
                entries.stream().map(ForkPassesTest::shape).toList());
        for (int pass = 1; pass <= 3; pass++) {
            WorkflowTask take = entries.get(0).getForkTasks().get(pass - 1).get(0);
            assertEquals(loop == null ? null : List.of(pass), take.getMetadata().get("passes"), take.getTaskReferenceName());
            assertEquals(loop == null ? null : List.of(loop), take.getMetadata().get("loops"), take.getTaskReferenceName());
        }
        // the code's join completes after every lane
        Map<String, Long> ended = new java.util.HashMap<>();
        new WorkflowClient(server.conductor().client()).getWorkflow(workflowId, true).getTasks()
                .forEach(t -> ended.put(t.getReferenceTaskName(), t.getEndTime()));
        for (String give : List.of("fp_give", "fp_give_2", "fp_give_3")) {
            assertTrue(ended.get("fork_join") >= ended.get(give), give + " ended after the join");
        }
        assertEquals(loop == null
                        ? List.of("fork FORK_JOIN [fp_take, fp_give]", "fork_join JOIN on [fp_give]")
                        : List.of(loop + " DO_WHILE [fork FORK_JOIN [fp_take, fp_give], fork_join JOIN]", "join JOIN on [fp_give]"),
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
    void lanesStartedOnEachPassOfAJavaLoopAreOneForkWithNoLoop() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(InFor.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(InFor::run);
            assertEquals(60, handle.result(Duration.ofSeconds(30)));
            assertAForkInEachPass(server, handle.workflowId(), null);
        }
    }

    @Test
    void lanesStartedAndJoinedInOnePassAreAForkInThatPass() {
        try (DurableTestEnvironment server = DurableTestEnvironment.inMemoryServer().workflows(JoinedInPass.class)
                .tasks(new Tasks())) {
            var handle = server.conductor().start(JoinedInPass::run);
            assertEquals(1 + 10 + 2 + 20, handle.result(Duration.ofSeconds(30)));
            assertEquals(List.of(
                            "fork FORK_JOIN [fp_take] [fp_give]",
                            "fork_join JOIN",
                            "fork_2 FORK_JOIN [fp_take_2] [fp_give_2]",
                            "fork_2_join JOIN"),
                    entries(server, handle.workflowId()).stream().map(ForkPassesTest::shape).toList());
            assertEquals(List.of("fp_pairs DO_WHILE [fork FORK_JOIN [fp_take] [fp_give], fork_join JOIN on [fp_take, fp_give]]"),
                    graph(server, handle.workflowId()).stream().map(ForkPassesTest::drawn).toList());
        }
    }
}
