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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A write to a {@code @Variable} whose receiver Java read before the call that paused the code,
 * as in {@code log.add(tasks.echo(..))}, lands in the variable: held in memory or replayed, and
 * when a handler changed the variable while the code waited.
 */
class VariableWritesTest {

    public static class Tasks {
        @WorkerTask("vw_echo")
        public String echo(@InputParam("s") String s) {
            return s;
        }

        @WorkerTask("vw_length")
        public int length(@InputParam("s") String s) {
            return s.length();
        }
    }

    public static class Log {
        private final Tasks tasks;

        public Log(Tasks tasks) {
            this.tasks = tasks;
        }

        @Variable
        List<String> log = new ArrayList<>();

        @Variable
        Map<String, Integer> lengths = new LinkedHashMap<>();

        @Variable
        boolean go;

        @Signal("note")
        public void note(String s) {
            log.add(s);
            go = true;
        }

        @Workflow(name = "vw_log")
        public String run(@InputParam("mode") String mode) {
            log.add("start");
            if (mode.equals("signal")) {
                // the first segment ends at this wait, so the handler runs while the add is pending
                log.add("woke " + Conductor.awaitCondition(() -> go, Duration.ofHours(1)));
            }
            log.add(tasks.echo("after-task"));
            lengths.put("abc", tasks.length("abc"));
            log.add("end");
            return log + " " + lengths;
        }
    }

    public static class Board {
        public List<String> cards = new ArrayList<>();
        public int moves;
    }

    /** Writes one level down: to a list that is a value of a map, and to a list of an object. */
    public static class Nested {

        @Variable
        Map<String, List<String>> byTeam = new LinkedHashMap<>();

        @Variable
        Board board = new Board();

        @Variable
        boolean go;

        @Signal("move")
        public void move(String card) {
            byTeam.computeIfAbsent("ops", team -> new ArrayList<>()).add(card);
            byTeam.get("dev").add(card);
            board.moves++;
            go = true;
        }

        @Workflow(name = "vw_nested")
        public String run(@InputParam("mode") String mode) {
            byTeam.put("dev", new ArrayList<>(List.of("start")));
            board.cards.add("start");
            // the list is read, then the wait pauses the code, and the handler changes the variable it is in
            if (mode.equals("map")) {
                byTeam.get("dev").add("woke " + Conductor.awaitCondition(() -> go, Duration.ofHours(1)));
            } else {
                board.cards.add("woke " + Conductor.awaitCondition(() -> go, Duration.ofHours(1)));
            }
            return byTeam + " " + board.cards + " " + board.moves;
        }
    }

    private static DurableTestEnvironment env(boolean replay) {
        DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer();
        if (replay) {
            env.setting("conductor.workflow.vw_log.parkTimeout", "0");
        }
        return env.workflows(Log.class).tasks(new Tasks());
    }

    @Test
    void aWriteWhoseReceiverWasReadBeforeATaskCallIsKeptWhenTheCodeIsHeld() {
        assertEquals("[start, after-task, end] {abc=3}", run(false, "tasks"));
    }

    @Test
    void aWriteWhoseReceiverWasReadBeforeATaskCallIsKeptWhenTheCodeIsReplayed() {
        assertEquals("[start, after-task, end] {abc=3}", run(true, "tasks"));
    }

    @Test
    void aWriteMadeWhileAHandlerChangedTheVariableKeepsBothWhenTheCodeIsHeld() {
        assertEquals("[start, noted, woke true, after-task, end] {abc=3}", run(false, "signal"));
    }

    @Test
    void aWriteMadeWhileAHandlerChangedTheVariableKeepsBothWhenTheCodeIsReplayed() {
        assertEquals("[start, noted, woke true, after-task, end] {abc=3}", run(true, "signal"));
    }

    @Test
    void aWriteToAListInAMapAHandlerChangedKeepsBothWhenTheCodeIsHeld() {
        assertEquals("{dev=[start, card, woke true], ops=[card]} [start] 1", nested(false, "map"));
    }

    @Test
    void aWriteToAListInAMapAHandlerChangedKeepsBothWhenTheCodeIsReplayed() {
        assertEquals("{dev=[start, card, woke true], ops=[card]} [start] 1", nested(true, "map"));
    }

    @Test
    void aWriteToAListOfAnObjectAHandlerChangedKeepsBothWhenTheCodeIsHeld() {
        assertEquals("{dev=[start, card], ops=[card]} [start, woke true] 1", nested(false, "object"));
    }

    @Test
    void aWriteToAListOfAnObjectAHandlerChangedKeepsBothWhenTheCodeIsReplayed() {
        assertEquals("{dev=[start, card], ops=[card]} [start, woke true] 1", nested(true, "object"));
    }

    private static String nested(boolean replay, String mode) {
        try (DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer()) {
            if (replay) {
                env.setting("conductor.workflow.vw_nested.parkTimeout", "0");
            }
            env.workflows(Nested.class);
            TestRun<String> run = env.start(Nested::run, mode);
            run.signal(Nested::move, "card");
            return run.result();
        }
    }

    private static String run(boolean replay, String mode) {
        try (DurableTestEnvironment env = env(replay)) {
            TestRun<String> run = env.start(Log::run, mode);
            if (mode.equals("signal")) {
                run.signal(Log::note, "noted");
            }
            return run.result();
        }
    }
}
