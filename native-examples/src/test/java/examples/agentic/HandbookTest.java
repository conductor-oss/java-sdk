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
package examples.agentic;

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.SearchCall.Hit;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import examples.agentic.Handbook.Answer;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The search's hits and the model's answer are given by the test: no vector database, no model. */
class HandbookTest {

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Handbook.class);

    @AfterEach
    void closeEnvironment() {
        env.close();
    }

    @Test
    void eachDocumentIsAddedWithItsTitle() {
        TestRun<Integer> run = env.start(Handbook::ingest, Handbook.HANDBOOK);
        assertEquals(3, run.result());
        Map<String, Object> added = run.inputOf("add");
        assertEquals("refunds", added.get("docId"));
        assertEquals(Map.of("title", "Refunds"), added.get("metadata"));
        assertEquals("handbook", added.get("index"));
        assertEquals("stub-embed", added.get("embeddingModel"));
    }

    @Test
    void theAnswerIsAskedWithTheNearestDocumentsAsItsContext() {
        env.search("find").respond(List.of(
                new Hit("refunds", "Refunds are paid back to the card within five days.", 0.2, Map.of()),
                new Hit("returns", "Items can be returned within thirty days with the receipt.", 0.9, Map.of())));
        env.llm("answer").respond("Five days [refunds].");

        TestRun<Answer> run = env.start(Handbook::ask, "How long do refunds take?");

        assertEquals(new Answer("Five days [refunds].", List.of("refunds", "returns")), run.result());
        assertEquals("""
                Context:
                [refunds] Refunds are paid back to the card within five days.
                [returns] Items can be returned within thirty days with the receipt.

                Question: How long do refunds take?""", run.inputOf("answer").get("userInput"));
        assertEquals("How long do refunds take?", run.inputOf("find").get("query"));
    }
}
