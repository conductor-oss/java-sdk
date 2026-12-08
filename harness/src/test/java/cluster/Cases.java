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

import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;

import cluster.ClusterWorkflows.Approval;
import cluster.ClusterWorkflows.Batch;
import cluster.ClusterWorkflows.Batching;
import cluster.ClusterWorkflows.Effects;
import cluster.ClusterWorkflows.Forking;
import cluster.ClusterWorkflows.Order;
import cluster.ClusterWorkflows.Plan;
import cluster.ClusterWorkflows.Request;
import cluster.ClusterWorkflows.Routing;
import cluster.ClusterWorkflows.Shipment;
import cluster.ClusterWorkflows.Shipping;
import cluster.ClusterWorkflows.Tasks;

/**
 * The executions the cluster tests run: 23 inputs to the six workflows of {@link ClusterWorkflows},
 * chosen so that every arm of every {@code if} and {@code switch}, loops of no, one and several
 * passes, an empty and a full fan-out, and a signal that comes early, late and never are each
 * taken at least once.
 *
 * <p>What each must give is worked out by running the same code in memory, where nothing can be
 * killed ({@link #answer}); {@code ClusterWorkflowsTest} pins some of those answers to literals.
 */
final class Cases {

    private Cases() {}

    enum Kind { ROUTE, BATCH, FORK, APPROVAL, EFFECTS, SHIPPING }

    /**
     * @param decision what is signalled to an {@link Approval}, or null for no signal
     * @param decideAfterMillis how long after the start the signal is sent
     */
    record Case(String id, Kind kind, Object input, String decision, long decideAfterMillis) {

        Case(String id, Kind kind, Object input) {
            this(id, kind, input, null, 0);
        }
    }

    /** What an execution gives without faults: its result, and the tasks its workers ran, by reference name. */
    record Answer(Object result, List<String> tasks) {}

    /** The cases of one round. {@code round} goes into every id, so that rounds do not share effects. */
    static List<Case> cases(String round) {
        List<Case> cases = new ArrayList<>();
        // decisions: every arm of the switch, the if inside a case both ways, the early return, the && both ways
        cases.add(new Case("route-gold", Kind.ROUTE, new Order(round + "-g1", 240, "gold")));
        cases.add(new Case("route-gold-risky", Kind.ROUTE, new Order(round + "-g2", 175, "gold")));
        cases.add(new Case("route-gold-reviewed-twice", Kind.ROUTE, new Order(round + "-g3", 690, "gold")));
        cases.add(new Case("route-silver", Kind.ROUTE, new Order(round + "-s1", 320, "silver")));
        cases.add(new Case("route-silver-reviewed", Kind.ROUTE, new Order(round + "-s2", 795, "silver")));
        cases.add(new Case("route-default-waits", Kind.ROUTE, new Order(round + "-b1", 30, "bronze")));
        cases.add(new Case("route-rejected-no-tasks", Kind.ROUTE, new Order(round + "-r1", 0, "gold")));
        // loops: continue, break, both arms, the timer in later passes; no pass at all; every item skipped; a long one
        cases.add(new Case("batch-mixed", Kind.BATCH, new Batch(round + "-m",
                List.of("widget", "cup", "skip-me", "gizmo", "tea", "stop", "never"))));
        cases.add(new Case("batch-empty", Kind.BATCH, new Batch(round + "-e", List.of())));
        cases.add(new Case("batch-all-skipped", Kind.BATCH, new Batch(round + "-k", List.of("skip-a", "skip-b"))));
        cases.add(new Case("batch-long", Kind.BATCH, new Batch(round + "-l",
                List.of("a", "bb", "ccccc", "dd", "eeeeee", "f", "ggggg", "hh"))));
        // fork and join: a fan-out of three, of one, of none
        cases.add(new Case("fork-three", Kind.FORK, new Plan(round + "-f3", List.of("widget", "cup", "gizmo"))));
        cases.add(new Case("fork-one", Kind.FORK, new Plan(round + "-f1", List.of("a"))));
        cases.add(new Case("fork-none", Kind.FORK, new Plan(round + "-f0", List.of())));
        // waits: a signal during the long task, one during the wait for it, each answer, and none
        cases.add(new Case("approval-yes-early", Kind.APPROVAL, new Request(round + "-ay", 120), "yes", 200));
        cases.add(new Case("approval-no-early", Kind.APPROVAL, new Request(round + "-an", 120), "no", 200));
        cases.add(new Case("approval-yes-late", Kind.APPROVAL, new Request(round + "-al", 120), "yes", 7000));
        cases.add(new Case("approval-never", Kind.APPROVAL, new Request(round + "-at", 3)));
        // side effects
        cases.add(new Case("effects-1", Kind.EFFECTS, round + "-p1"));
        cases.add(new Case("effects-2", Kind.EFFECTS, round + "-p2"));
        cases.add(new Case("effects-3", Kind.EFFECTS, round + "-p3"));
        // sub-workflows: a child in a lane, a child for the orders over 100, a task for the others
        cases.add(new Case("shipping-mixed", Kind.SHIPPING, new Shipment(round + "-sm", List.of(
                new Order(round + "-sm1", 240, "gold"), new Order(round + "-sm2", 30, "bronze"),
                new Order(round + "-sm3", 320, "silver"), new Order(round + "-sm4", 0, "gold")))));
        cases.add(new Case("shipping-one-child", Kind.SHIPPING, new Shipment(round + "-so", List.of(
                new Order(round + "-so1", 175, "bronze")))));
        return cases;
    }

    /** A host of every workflow, in memory or on the in-memory server. */
    static DurableTestEnvironment hosted(DurableTestEnvironment env) {
        return env.workflows(Routing.class, Batching.class, Forking.class, Approval.class, Effects.class, Shipping.class)
                .tasks(new Tasks());
    }

    static TestRun<?> start(DurableTestEnvironment env, Case c) {
        return switch (c.kind()) {
            case ROUTE -> env.start(Routing::route, (Order) c.input());
            case BATCH -> env.start(Batching::batch, (Batch) c.input());
            case FORK -> env.start(Forking::fork, (Plan) c.input());
            case APPROVAL -> env.start(Approval::approve, (Request) c.input());
            case EFFECTS -> env.start(Effects::pay, (String) c.input());
            case SHIPPING -> env.start(Shipping::ship, (Shipment) c.input());
        };
    }

    static WorkflowHandle<?> start(Conductor driver, Case c) {
        return switch (c.kind()) {
            case ROUTE -> driver.start(Routing::route, (Order) c.input());
            case BATCH -> driver.start(Batching::batch, (Batch) c.input());
            case FORK -> driver.start(Forking::fork, (Plan) c.input());
            case APPROVAL -> driver.start(Approval::approve, (Request) c.input());
            case EFFECTS -> driver.start(Effects::pay, (String) c.input());
            case SHIPPING -> driver.start(Shipping::ship, (Shipment) c.input());
        };
    }

    /**
     * What a case gives without faults: run in memory, where the workflow method runs once, top to
     * bottom, and nothing is replayed. An {@link Effects} case has no single answer (its token is
     * random): its result here only says which fields it has.
     */
    static Answer answer(Case c) {
        try (DurableTestEnvironment env = hosted(DurableTestEnvironment.inMemory())) {
            TestRun<?> run = start(env, c);
            if (c.decision() != null) {
                run.signal(Approval::decide, c.decision());
            }
            Object result = run.result();
            return new Answer(result, run.ranTasks().stream().sorted().toList());
        }
    }
}
