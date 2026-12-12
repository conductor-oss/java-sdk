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
package org.conductoross.conductor.sdk;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A signal or update handler that throws changes nothing: the variables are as before it ran. */
class HandlerFailureTest {

    public static class Basket {
        @Variable private List<Integer> items = new ArrayList<>();
        @Variable private boolean closed;

        @Update("add")
        public int add(int item) {
            items.add(item);
            if (item < 0) {
                throw new IllegalArgumentException("negative: " + item);
            }
            return items.size();
        }

        @Signal("add_quietly")
        public void addQuietly(int item) {
            items.add(item);
            if (item < 0) {
                throw new IllegalArgumentException("negative: " + item);
            }
        }

        @Query("items")
        public List<Integer> items() {
            return List.copyOf(items);
        }

        @Signal("close")
        public void close() {
            closed = true;
        }

        @Workflow(name = "handler_failure_test", version = 1)
        public List<Integer> run() {
            awaitCondition(() -> closed, Duration.ofMinutes(5));
            return items;
        }
    }

    private static DurableTestEnvironment env(boolean server) {
        return (server ? DurableTestEnvironment.inMemoryServer() : DurableTestEnvironment.inMemory())
                .workflows(Basket.class);
    }

    @Test
    void anUpdateThatThrowsLeavesTheVariablesAsTheyWere() {
        anUpdateThatThrowsLeavesTheVariablesAsTheyWere(true);
    }

    @Test
    void anUpdateThatThrowsLeavesTheVariablesAsTheyWereInMemory() {
        anUpdateThatThrowsLeavesTheVariablesAsTheyWere(false);
    }

    private void anUpdateThatThrowsLeavesTheVariablesAsTheyWere(boolean server) {
        DurableTestEnvironment env = env(server);
        TestRun<List<Integer>> run = env.start(Basket::run);

        assertEquals(1, (int) run.update(Basket::add, 1));
        assertThrows(RuntimeException.class, () -> run.update(Basket::add, -1));

        assertEquals(List.of(1), run.query(Basket::items));
        run.signal(Basket::close);
        assertEquals(List.of(1), run.result());
    }

    @Test
    void aSignalThatThrowsLeavesTheVariablesAsTheyWere() {
        aSignalThatThrowsLeavesTheVariablesAsTheyWere(true);
    }

    @Test
    void aSignalThatThrowsLeavesTheVariablesAsTheyWereInMemory() {
        aSignalThatThrowsLeavesTheVariablesAsTheyWere(false);
    }

    private void aSignalThatThrowsLeavesTheVariablesAsTheyWere(boolean server) {
        DurableTestEnvironment env = env(server);
        TestRun<List<Integer>> run = env.start(Basket::run);

        run.signal(Basket::addQuietly, 1);
        run.signal(Basket::addQuietly, -1);
        run.signal(Basket::close);

        assertEquals(List.of(1), run.result());
    }
}
