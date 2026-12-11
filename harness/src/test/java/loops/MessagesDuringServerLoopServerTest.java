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

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import servertest.LiveServer;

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

    public record Status(boolean done) {}

    /** Each task holds its first pass until the test lets it go, so the test can act mid-loop. */
    public static class Tasks {
        static volatile CountDownLatch eachEntered;
        static volatile CountDownLatch eachRelease;
        static volatile CountDownLatch untilEntered;
        static volatile CountDownLatch untilRelease;

        @WorkerTask("msgloop_each")
        public String each(String item) {
            hold(eachEntered, eachRelease);
            return "did " + item;
        }

        @WorkerTask("msgloop_until")
        public Status until(String key) {
            hold(untilEntered, untilRelease);
            return new Status(true);
        }

        private static void hold(CountDownLatch entered, CountDownLatch release) {
            entered.countDown();
            try {
                release.await(WAIT.toSeconds(), TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public static class Cart {
        private final Tasks tasks;

        public Cart(Tasks tasks) {
            this.tasks = tasks;
        }

        @Variable private List<String> items = new ArrayList<>();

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
            Status polled = repeatUntil(() -> tasks.until("k"), Status::done, Backoff.every(Duration.ofSeconds(1)));
            done.add("polled " + polled.done());
            return done;
        }
    }

    @Test
    void aQueryDuringAServerLoopSeesMessagesTheLoopDoesNot() throws Exception {
        Tasks.eachEntered = new CountDownLatch(1);
        Tasks.eachRelease = new CountDownLatch(1);
        Tasks.untilEntered = new CountDownLatch(1);
        Tasks.untilRelease = new CountDownLatch(1);
        try (LiveServer.Hosted hosted = LiveServer.get().conductor()) {
            hosted.conductor().workflows(Cart.class).tasks(new Tasks()).start();
            hosted.awaitDefinitions(Cart.class);
            WorkflowHandle<List<String>> run = hosted.conductor().start(Cart::run, List.of("a"));

            assertTrue(Tasks.eachEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS), "forEach started its pass");
            assertEquals(List.of("a"), run.query(Cart::items), "the query before any message");
            int size = CompletableFuture.supplyAsync(() -> run.update(Cart::add, "b"))
                    .get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertEquals(2, size, "the update ran while forEach was on the server");
            assertEquals(List.of("a", "b"), run.query(Cart::items), "the query sees the update during forEach");
            Tasks.eachRelease.countDown();

            assertTrue(Tasks.untilEntered.await(WAIT.toSeconds(), TimeUnit.SECONDS), "repeatUntil started its pass");
            int size2 = CompletableFuture.supplyAsync(() -> run.update(Cart::add, "c"))
                    .get(WAIT.toSeconds(), TimeUnit.SECONDS);
            assertEquals(3, size2, "the update ran while repeatUntil was on the server");
            assertEquals(List.of("a", "b", "c"), run.query(Cart::items),
                    "the query sees the update during repeatUntil");
            Tasks.untilRelease.countDown();

            assertEquals(List.of("did a", "polled true"), run.result(WAIT), "forEach kept the items it was given");
        }
    }
}
