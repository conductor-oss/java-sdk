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
package cluster;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import org.conductoross.conductor.sdk.testing.Chaos;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import cluster.Cases.Answer;
import cluster.Cases.Case;
import cluster.Cases.Kind;
import cluster.ClusterWorkflows.Approval;
import cluster.ClusterWorkflows.Packed;
import cluster.ClusterWorkflows.Receipt;
import cluster.ClusterWorkflows.Tasks;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workflows of the cluster chaos test, without a cluster: what each case gives, that the
 * cases take every task and every arm, and that the in-memory server (the real worker and replay
 * path) gives the same, also while its hosts are killed and cut off. {@link ClusterChaosTest}
 * holds a real cluster to the same answers; a failure here is a failure of the workflows or of
 * the SDK, not of a server.
 */
class ClusterWorkflowsTest {

    /**
     * The answers the cluster is held to are worked out by running the code in memory. These are
     * some of them, worked out by hand from {@link ClusterWorkflows}, so that the oracle itself
     * is checked against something.
     */
    @Test
    void theAnswersWithoutFaultsAreTheOnesWorkedOutByHand() {
        Map<String, Answer> answers = answers();

        // gold, risk 90 of 690: reviewed in the case (risk > 50) and again after it (risk > 80, amount > 500)
        assertEquals("r0-g3 by reviewed reviewed express(r0-g3)", answers.get("route-gold-reviewed-twice").result());
        assertEquals(List.of("cc_express", "cc_review", "cc_review_2", "cc_risk", "cc_ship"),
                workerTasks(answers.get("route-gold-reviewed-twice").tasks()));
        // the default arm, the only one with a timer
        assertEquals("r0-b1 by economy(r0-b1)", answers.get("route-default-waits").result());
        assertTrue(answers.get("route-default-waits").tasks().contains("sleep"));
        // an amount of 0 returns before any task
        assertEquals(new Answer("r0-r1 rejected", List.of()), answers.get("route-rejected-no-tasks"));

        // widget 6, cup 3, skip-me skipped, gizmo 5, tea 3, then stop: over 4 is boxed; the two
        // passes with a total over 12 wait; four polls answer 0, 1, 2, 3
        Answer mixed = answers.get("batch-mixed");
        assertEquals(new Packed(List.of("box[widget]", "bag[cup]", "box[gizmo]", "bag[tea]"), 17, 3), mixed.result());
        assertEquals(List.of("cc_bag", "cc_bag_2", "cc_pack", "cc_pack_2", "cc_poll", "cc_poll_2", "cc_poll_3",
                "cc_poll_4", "cc_weigh", "cc_weigh_2", "cc_weigh_3", "cc_weigh_4"), workerTasks(mixed.tasks()));
        assertEquals(2, mixed.tasks().stream().filter(ref -> ref.startsWith("sleep")).count());
        // a loop of no pass still polls
        assertEquals(new Packed(List.of(), 0, 3), answers.get("batch-empty").result());
        assertEquals(new Packed(List.of(), 0, 3), answers.get("batch-all-skipped").result());

        // three lanes, a fan-out of three with an if in each, a lane started after the join
        assertEquals("quote(r0-f3) | signed draft(r0-f3) | survey(r0-f3) | box[widget],bag[cup],box[gizmo]"
                + " | r0-f3 sealed with 3 | quote(late r0-f3)", answers.get("fork-three").result());
        // a fan-out of nothing has no fork at all
        assertEquals("quote(r0-f0) | signed draft(r0-f0) | survey(r0-f0) |  | r0-f0 sealed with 0 | quote(late r0-f0)",
                answers.get("fork-none").result());
        assertFalse(answers.get("fork-none").tasks().contains("fanout"));

        assertEquals("published draft of r0-ay", answers.get("approval-yes-early").result());
        assertEquals("archived draft of r0-an", answers.get("approval-no-early").result());
        assertEquals("r0-at not decided", answers.get("approval-never").result());

        // orders over 100 are routed by a child, the others bagged; a child in a lane packs all four ids
        assertEquals(List.of("r0-sm1 by express(r0-sm1)", "bag[r0-sm2]", "r0-sm3 by standard(r0-sm3)", "bag[r0-sm4]",
                "packed 4 weighing 24"), answers.get("shipping-mixed").result());
        assertEquals(List.of("cc_bag", "cc_bag_2", "cc_batch", "cc_route", "cc_route_2"),
                workerTasks(answers.get("shipping-mixed").tasks()));
    }

    /** Every task of {@link Tasks} is run by some case: a task no case reaches is not tested by the cluster. */
    @Test
    void theCasesRunEveryTask() {
        Set<String> declared = new TreeSet<>();
        for (Method method : Tasks.class.getDeclaredMethods()) {
            WorkerTask task = method.getAnnotation(WorkerTask.class);
            if (task != null) {
                declared.add(task.value());
            }
        }
        Set<String> ran = new TreeSet<>();
        answers().values().forEach(answer -> answer.tasks().forEach(ref -> ran.add(base(ref))));

        declared.removeAll(ran);
        declared.remove("cc_bonus"); // run when an execution's random() says so: not in every run of the cases
        assertEquals(Set.of(), declared, "tasks that no case runs");
    }

    /** The real worker and replay path, on the in-memory server, gives what running the code in memory gives. */
    @Test
    void theInMemoryServerGivesTheSameAnswers() {
        try (DurableTestEnvironment env = Cases.hosted(DurableTestEnvironment.inMemoryServer())) {
            checkAll(env, "m");
        }
    }

    /**
     * The same on three hosts that are killed, started again and cut off at random while the
     * executions run: each execution's code continues on another host, and gives the same.
     */
    @Test
    void theInMemoryServerGivesTheSameAnswersWhileItsHostsAreKilledAndCutOff() {
        try (DurableTestEnvironment env = Cases.hosted(DurableTestEnvironment.inMemoryServer().hosts(3))
                .resultTimeout(Duration.ofMinutes(2))) {
            try (Chaos chaos = env.chaos(11).every(Duration.ofMillis(30)).start()) {
                checkAll(env, "c");
                assertFalse(chaos.log().isEmpty(), "faults were injected");
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    /** Every case's answer, by the case's id. */
    private static Map<String, Answer> answers() {
        Map<String, Answer> answers = new LinkedHashMap<>();
        for (Case c : Cases.cases("r0")) {
            answers.put(c.id(), Cases.answer(c));
        }
        return answers;
    }

    /** Starts every case on {@code env}, all at once, and holds each to its answer without faults. */
    private static void checkAll(DurableTestEnvironment env, String round) {
        List<Case> cases = Cases.cases(round);
        List<TestRun<?>> runs = new ArrayList<>();
        for (Case c : cases) {
            TestRun<?> run = Cases.start(env, c);
            if (c.decision() != null) {
                run.signal(Approval::decide, c.decision());
            }
            runs.add(run);
        }
        for (int i = 0; i < cases.size(); i++) {
            Case c = cases.get(i);
            Object result = runs.get(i).result();
            List<String> ran = workerTasks(runs.get(i).ranTasks());
            if (c.kind() == Kind.EFFECTS) {
                // its token is random: it is one token, and the tasks are the ones its coin chose
                Receipt receipt = (Receipt) result;
                assertNotNull(receipt.token(), c.id());
                assertEquals("charged " + c.input() + " with " + receipt.token(), receipt.charged(), c.id());
                assertEquals("emailed " + c.input() + " about " + receipt.token(), receipt.emailed(), c.id());
                assertEquals(receipt.lucky() ? "bonus for " + c.input() + " with " + receipt.token() : null,
                        receipt.bonus(), c.id());
                assertTrue(receipt.dated(), c.id());
                assertEquals(receipt.lucky() ? List.of("cc_bonus", "cc_charge", "cc_email") : List.of("cc_charge", "cc_email"),
                        ran, c.id());
                continue;
            }
            Answer answer = Cases.answer(c);
            assertEquals(answer.result(), result, c.id());
            assertEquals(workerTasks(answer.tasks()), ran, c.id() + ": the tasks its workers ran");
        }
    }

    /** The reference names of worker tasks and sub-workflows among {@code refs}, sorted: the ones both engines name alike. */
    private static List<String> workerTasks(List<String> refs) {
        return refs.stream().filter(ref -> ref.startsWith("cc_")).sorted().toList();
    }

    /** {@code cc_bag} of {@code cc_bag_2}, of {@code cc_bag__3}: the task a reference name is a call of. */
    private static String base(String ref) {
        return ref.replaceAll("_+\\d+$", "");
    }
}
