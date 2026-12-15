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
package teardown;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.conductoross.conductor.sdk.Conductor.join;

/**
 * Workflow code that catches the error its lane is unwound with. A worker that does not keep an
 * execution in memory drops its copy of the code after every continuation: each lane is unwound by
 * an {@code Error} thrown into the call it waits in. These workflows catch it in the ways code
 * does: a retry on any {@code Throwable}, an exception of their own, a fallback value, a
 * {@code doWhile} whose body or whose condition catches, a wait whose condition catches, an undo at
 * every level of a deep call, a lane started with {@code async}. Each must run as code that catches only its tasks' own failures
 * would: the charge is made once, and a failure is the workflow's only when the task failed.
 * {@code TeardownServerTest} runs them on a server ({@code ./gradlew :harness:serverTest}).
 */
public class Teardown {

    private static final Map<String, Map<String, AtomicInteger>> RUNS = new ConcurrentHashMap<>();
    private static final Map<String, List<Thread>> LANES = new ConcurrentHashMap<>();

    /** The tasks that ran for an order, and how many times each did. */
    public static Map<String, Integer> runs(String order) {
        Map<String, Integer> runs = new TreeMap<>();
        RUNS.getOrDefault(order, Map.of()).forEach((task, n) -> runs.put(task, n.get()));
        return runs;
    }

    /** The threads the code of an order ran on, one for each time it ran from the top, in that order. */
    public static List<Thread> threads(String order) {
        return LANES.getOrDefault(order, List.of());
    }

    private static void ran(String task, String order) {
        RUNS.computeIfAbsent(order, k -> new ConcurrentHashMap<>()).computeIfAbsent(task, k -> new AtomicInteger())
                .incrementAndGet();
    }

    /** Where a lane's code starts: notes the thread it runs on, for a test to see what became of it. */
    private static void here(String order) {
        LANES.computeIfAbsent(order, k -> new CopyOnWriteArrayList<>()).add(Thread.currentThread());
    }

    public static class Tasks {
        /** Charges an order; one whose name starts with {@code declined} fails, and is not retried. */
        @WorkerTask("td_charge")
        public String charge(@InputParam("order") String order) {
            ran("td_charge", order);
            if (order.startsWith("declined")) {
                throw new NonRetryableException("card declined");
            }
            return "charged " + order;
        }

        @WorkerTask("td_refund")
        public String refund(@InputParam("order") String order) {
            ran("td_refund", order);
            return "refunded " + order;
        }

        @WorkerTask("td_status")
        public String status(@InputParam("order") String order) {
            ran("td_status", order);
            return "settled";
        }

        @WorkerTask("td_note")
        public String note(@InputParam("order") String order) {
            ran("td_note", order);
            return "noted " + order;
        }
    }

    private final Tasks tasks;

    public Teardown(Tasks tasks) {
        this.tasks = tasks;
    }

    /** Retries the charge on any {@code Throwable}: it catches the error that unwinds it, and calls again. */
    @Workflow(name = "td_retry_on_throwable")
    public String retryOnThrowable(@InputParam("order") String order) {
        here(order);
        while (true) {
            try {
                return tasks.charge(order);
            } catch (Throwable t) {
                // try again
            }
        }
    }

    /** Throws an exception of its own for anything the charge throws. */
    @Workflow(name = "td_wrap_and_rethrow")
    public String wrapAndRethrow(@InputParam("order") String order) {
        here(order);
        try {
            return tasks.charge(order);
        } catch (Throwable t) {
            throw new IllegalStateException("could not charge " + order, t);
        }
    }

    /** Returns a value of its own for anything the charge throws. */
    @Workflow(name = "td_fallback")
    public String fallback(@InputParam("order") String order) {
        here(order);
        try {
            return tasks.charge(order);
        } catch (Throwable t) {
            return "not charged";
        }
    }

    /** The retry written with {@code doWhile}: the body catches, and the loop goes round. */
    @Workflow(name = "td_dowhile_body_catches")
    public String doWhileBodyCatches(@InputParam("order") String order) {
        here(order);
        String[] receipt = {null};
        doWhile("charge", () -> {
            try {
                receipt[0] = tasks.charge(order);
            } catch (Throwable t) {
                // try again
            }
        }, () -> receipt[0] == null);
        return receipt[0];
    }

    /** A {@code doWhile} whose condition asks a task, and goes round on anything the question throws. */
    @Workflow(name = "td_dowhile_condition_catches")
    public String doWhileConditionCatches(@InputParam("order") String order) {
        here(order);
        int[] passes = {0};
        doWhile("settle", () -> passes[0]++, () -> {
            try {
                return !tasks.status(order).equals("settled");
            } catch (Throwable t) {
                return true;
            }
        });
        return "settled after " + passes[0] + " pass";
    }

    /**
     * Waits for a condition that asks a task, and takes anything the question throws for "not
     * yet": unwound at the task, the condition says to go on waiting.
     */
    @Workflow(name = "td_wait_condition_catches")
    public String waitConditionCatches(@InputParam("order") String order) {
        here(order);
        boolean settled = awaitCondition(() -> {
            try {
                return tasks.status(order).equals("settled");
            } catch (Throwable t) {
                return false;
            }
        }, Duration.ofMinutes(5));
        return settled ? "settled" : "not settled";
    }

    /** Charges at the bottom of a call 150 deep; every level refunds on anything, and throws it on. */
    @Workflow(name = "td_undo_at_every_level")
    public String undoAtEveryLevel(@InputParam("order") String order) {
        here(order);
        return nested(order, 150);
    }

    private String nested(String order, int depth) {
        if (depth == 0) {
            return tasks.charge(order);
        }
        try {
            return nested(order, depth - 1);
        } catch (Throwable t) {
            tasks.refund(order);
            throw t;
        }
    }

    /** Two lanes: one retries its charge on any {@code Throwable}, the other catches nothing. */
    @Workflow(name = "td_two_lanes")
    public String twoLanes(@InputParam("order") String order) {
        here(order);
        Future<String> charged = async(() -> {
            here(order + " charging");
            while (true) {
                try {
                    return tasks.charge(order);
                } catch (Throwable t) {
                    // try again
                }
            }
        });
        Future<String> noted = async(() -> {
            here(order + " noting");
            return tasks.note(order);
        });
        join(charged, noted);
        return charged.resultNow() + ", " + noted.resultNow();
    }
}
