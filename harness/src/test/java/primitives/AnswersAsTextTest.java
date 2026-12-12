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
package primitives;

import java.util.List;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.junit.jupiter.api.Test;

import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.llm;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** An answer that is JSON, read as text: the server parses it, the code still gets the text. */
class AnswersAsTextTest {

    public static class AsText {
        @Workflow(name = "answers_as_text")
        public List<String> run(String question) {
            String body = http("document").get("http://docs.test/document").as(String.class);
            String reply = llm("ask").model("test/model").prompt(question).as(String.class);
            return List.of(body, reply);
        }
    }

    private final DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(AsText.class);

    @Test
    void aJsonAnswerReadsAsItsText() {
        env.http("document").respond("{\"title\": \"Guide\", \"pages\": [1, 2]}");
        env.llm("ask").respond("{\"team\": \"billing\"}");

        List<String> out = env.start(AsText::run, "where does this go?").result();

        assertEquals(List.of("{\"title\":\"Guide\",\"pages\":[1,2]}", "{\"team\":\"billing\"}"), out);
    }

    @Test
    void aTextAnswerStaysText() {
        env.http("document").respond("\"plain words\"");
        env.llm("ask").respond("billing, I think");

        List<String> out = env.start(AsText::run, "where does this go?").result();

        assertEquals(List.of("plain words", "billing, I think"), out);
    }
}
