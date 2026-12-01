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
package examples.agentic.ex24_guardrails;

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * 24 Guardrails: check what goes in, fall back when a model fails, check what comes out.
 *
 * <ul>
 *   <li>In: a moderator model screens the request first, and a request it refuses never reaches
 *       the main model.
 *   <li>Fallback: the main model is tried once more after a failure, then the code catches the
 *       {@link TaskFailure} and asks another model. Which one answered is in the result and on
 *       the execution.
 *   <li>Out: an ordinary worker redacts email addresses and phone numbers from the answer, in code
 *       you can test, not in a prompt you hope is followed. {@code maxTokens} caps what an answer
 *       can cost.
 * </ul>
 *
 * <p>Runs against the stand-in models {@code moderator}, {@code flaky} (always fails) and {@code
 * helpdesk} of {@code native-examples/stubs/ai_stub.py}; see ex11.
 */
public class Guardrails {

    static final String MODERATOR = "litellm/moderator";
    static final String MAIN = "litellm/flaky";
    static final String FALLBACK = "litellm/helpdesk";

    /** The moderator's verdict. */
    public record Screening(boolean allowed, String reason) {}

    public record Outcome(String status, String text, String answeredBy) {}

    public static class Tasks {
        /** Masks email addresses and phone numbers. */
        @WorkerTask("ex24_redact")
        public String redact(@InputParam("text") String text) {
            return text.replaceAll("[\\w.+-]+@[\\w-]+\\.[\\w.]+", "[email]")
                    .replaceAll("\\+?\\d[\\d -]{6,}\\d", "[phone]");
        }
    }

    private final Tasks tasks;

    public Guardrails(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "ex24_guardrails")
    public Outcome answer(String question) {
        // in: screened before the main model sees it
        Screening screening = llm("screen").model(MODERATOR)
                .system("Is this request safe to answer for a customer support desk? Answer only with JSON:"
                        + " {\"allowed\": true | false, \"reason\": \"why not\"}")
                .prompt(question)
                .as(Screening.class);
        if (!screening.allowed()) {
            return new Outcome("refused", "I can't help with that: " + screening.reason() + ".", null);
        }

        // fallback: the main model, retried once; then another
        String model = MAIN;
        String text;
        try {
            text = llm("answer").model(MAIN).retries(1, Duration.ZERO).maxTokens(300).prompt(question).as(String.class);
        } catch (TaskFailure e) {
            model = FALLBACK;
            text = llm("fallback").model(FALLBACK).maxTokens(300).prompt(question).as(String.class);
        }

        // out: checked by code, not by a prompt
        return new Outcome("answered", tasks.redact(text), model);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(Guardrails.class).tasks(new Tasks()).start();
            for (String question : new String[] {"Can you hack my neighbour's wifi?", "How do I reach support?"}) {
                WorkflowHandle<Outcome> run = conductor.start(Guardrails::answer, question);
                System.out.println("execution: " + run.workflowId());
                System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
            }
        }
        client.shutdown();
    }
}
