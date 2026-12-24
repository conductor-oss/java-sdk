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

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * Reflection: draft, review, revise, until the reviewer approves.
 *
 * <p>A writer model drafts; a judge model reviews the draft against the brief and answers whether
 * it passes and, if not, what to fix (structured output); the writer revises with that feedback.
 * The loop is plain Java with a cap on the rounds, so a draft that never passes ends rather than
 * spending forever. Every draft and every review is a step of the execution: what changed between
 * rounds, and why, is there to read.
 *
 * <pre>
 *   for (round ...) {
 *     Review r = llm("review")...as(Review.class);   the judge's verdict, read into a record
 *     if (r.approved()) return ...;
 *     draft = llm("revise")...prompt(draft + r.feedback())...;
 *   }
 * </pre>
 *
 * <p>Runs against the stand-in models {@code drafter} and {@code judge} of {@code
 * native-examples/stubs/ai_stub.py}; see LlmCalls.
 */
public class Reflection {

    static final String WRITER = "litellm/drafter";
    static final String JUDGE = "litellm/judge";
    static final int MAX_ROUNDS = 3;

    /** The judge's verdict. */
    public record Review(boolean approved, String feedback) {}

    public record Result(String text, int rounds, boolean approved) {}

    @Workflow(name = "reflection")
    public Result write(String brief) {
        String draft = llm("draft").model(WRITER).prompt(brief).as(String.class);
        for (int round = 1; round <= MAX_ROUNDS; round++) {
            Review review = llm("review").model(JUDGE)
                    .system("Review the draft against the brief. It must cite its sources. Answer only with JSON:"
                            + " {\"approved\": true | false, \"feedback\": \"what to fix\"}")
                    .prompt("Brief: " + brief + "\n\nDraft: " + draft)
                    .as(Review.class);
            if (review.approved()) {
                return new Result(draft, round, true);
            }
            if (round < MAX_ROUNDS) {
                draft = llm("revise").model(WRITER)
                        .prompt("Brief: " + brief + "\n\nDraft: " + draft + "\n\nFeedback: " + review.feedback())
                        .as(String.class);
            }
        }
        return new Result(draft, MAX_ROUNDS, false);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(Reflection.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            Reflection reflection = conductor.proxy(Reflection.class);
            WorkflowHandle<Result> run = conductor.start(() -> reflection.write("Explain durable workflows in one sentence."));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
