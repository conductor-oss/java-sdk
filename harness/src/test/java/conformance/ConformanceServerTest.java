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
package conformance;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.Conductor;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import conformance.Conformance.Item;
import conformance.Conformance.Pair;
import servertest.LiveServer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every case of {@link Conformance} against a real server: its result, its graph, the invariants of
 * what ran, and a replay of the finished execution against the code. The cases run at once; each is
 * a test of its own.
 */
@Tag("server")
class ConformanceServerTest {

    private static final Duration WAIT = Duration.ofSeconds(60);

    private static LiveServer.Hosted hosted;

    @BeforeAll
    static void host() {
        // 158 workflows to register: a server of its own, so neither this suite nor the others wait on it
        hosted = LiveServer.own().conductor();
        hosted.conductor().host().workflows(Conformance.class).tasks(new Conformance.T()).startHosting();
        hosted.awaitDefinitions(Conformance.class);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    @TestFactory
    Stream<DynamicTest> everyCase() throws Exception {
        if (Conformance.CASES.isEmpty()) {
            Conformance.defs();
        }
        Path dir = Files.createTempDirectory("conformance");
        Conductor conductor = hosted.conductor();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        Map<String, Future<String>> results = new LinkedHashMap<>();
        for (Conformance.Case k : Conformance.CASES) {
            results.put(k.id(), pool.submit(() -> Conformance.runCase(conductor, k, dir)));
        }
        pool.shutdown();
        return results.entrySet().stream().map(e -> DynamicTest.dynamicTest(e.getKey(),
                () -> assertEquals("PASS", e.getValue().get(3, TimeUnit.MINUTES))));
    }

    @Test
    void workflowsWhoseInputAndResultAreNotStrings() {
        Conductor conductor = hosted.conductor();
        assertEquals(new Pair("a(i)", 2), conductor.start(Conformance::pojoWf, new Item("i", List.of("a", "b"))).result(WAIT));
        assertEquals(42, conductor.start(Conformance::intWf, 20).result(WAIT));
        assertEquals(List.of("a(p)", "a(q)"), conductor.start(Conformance::listWf, List.of("p", "q")).result(WAIT));
    }
}
