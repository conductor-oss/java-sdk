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
package loops;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import servertest.LiveServer;
import servertest.ServerExecution;

import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.repeatUntil;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Messages sent while {@code forEach} or {@code repeatUntil} runs its passes on the server: the
 * handlers run and a {@code @Query} sees what they changed, but the loop does not, since it read
 * its input when the call was made.
 */
@Tag("server")
class MessagesDuringServerLoopServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    /** What a pass of the polled task saw: the items it was given, and whether the loop is done. */
    public record Seen(List<String> items, boolean done) {}

    /** Holds a task's first pass until the test opens it, so the test can act mid-loop. */
    static final class Gate {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch open = new CountDownLatch(1);

        void hold() {
            entered.countDown();
            try {
                if (!open.await(WAIT.toSeconds(), TimeUnit.SECONDS)) {
                    throw new IllegalStateException("the test did not open the gate");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    public static class Tasks {
        // static: the test reaches the gates while the workers run the tasks
        static volatile Gate eachGate;
        static volatile Gate pollGate;
        static final AtomicInteger polls = new AtomicInteger();

        @WorkerTask("msgloop_each")
        public String each(String item) {
            eachGate.hold();
            return "did " + item;
        }

        /** The first pass waits at the gate and is not done; the second is. */
        @WorkerTask("msgloop_poll")
        public Seen poll(List<String> items) {
            if (polls.incrementAndGet() == 1) {
                pollGate.hold();
                return new Seen(items, false);
            }
            return new Seen(items, true);
        }
    }

    public static class Cart {
        private final Tasks tasks;

        public Cart(Tasks tasks) {
            this.tasks = tasks;
        }

        @Variable private List<String> items = new ArrayList<>();
        @Variable private List<String> notes = new ArrayList<>();

        @Signal("note")
        public void note(String note) {
            notes.add(note);
        }

        @Query("notes")
        public List<String> notes() {
            return notes;
        }

        @Update("add")
        public int add(String item) {
            items.add(item);
            return items.size();
        }

        @Query("items")
        public List<String> items() {
            return items;
        }

        @Workflow(name = "msgloop_cart")
        public List<String> run(List<String> start) {
            items.addAll(start);
            List<String> done = new ArrayList<>(forEach("each_item", items, tasks::each));
            Seen polled = repeatUntil(() -> tasks.poll(items), Seen::done, Backoff.every(Duration.ofSeconds(1)));
            done.add("polled " + polled.items());
            return done;
        }
    }

    @Test
    void aQueryDuringAServerLoopSeesMessagesTheLoopDoesNot() throws Exception {
        Tasks.eachGate = new Gate();
        Tasks.pollGate = new Gate();
        Tasks.polls.set(0);
        try (LiveServer.Hosted hosted = LiveServer.get().conductor()) {
            hosted.conductor().workflows(Cart.class).tasks(new Tasks()).init();
            hosted.awaitDefinitions(Cart.class);
            WorkflowHandle<List<String>> run = hosted.conductor().start(Cart::run, List.of("a"));

            sendDuring(run, Tasks.eachGate, "b", List.of("a", "b"), "forEach");
            sendDuring(run, Tasks.pollGate, "c", List.of("a", "b", "c"), "repeatUntil");

            assertEquals(List.of("did a", "polled [a, b]"), run.result(WAIT),
                    "each loop kept the items it was given when the call was made");
            assertEquals(2, Tasks.polls.get(), "repeatUntil made a second pass after the update");
            ServerExecution.of(hosted.client(), run.workflowId()).assertReplays(Cart.class);
        }
    }

    /**
     * With the loop's first pass held at the gate, adds an item with an update and sends a note
     * with a signal, checks that a query sees both, then opens the gate.
     */
    private static void sendDuring(WorkflowHandle<List<String>> run, Gate gate, String item, List<String> expected,
            String loop) throws Exception {
        assertTrue(gate.entered.await(WAIT.toSeconds(), TimeUnit.SECONDS), loop + " started its pass");
        // on a thread of its own, so an update the server held until the loop ended fails here, not hangs
        int size = CompletableFuture.supplyAsync(() -> run.update(Cart::add, item)).get(WAIT.toSeconds(), TimeUnit.SECONDS);
        assertEquals(expected.size(), size, "the update ran while " + loop + " was on the server");
        assertEquals(expected, run.query(Cart::items), "the query sees the update during " + loop);
        run.signal(Cart::note, "during " + loop);
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (!run.query(Cart::notes).contains("during " + loop) && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(run.query(Cart::notes).contains("during " + loop), "the signal ran while " + loop + " was on the server");
        gate.open.countDown();
    }
}
