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
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;

import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * Research: split a question, research the parts at once, combine the findings.
 *
 * <p>A planner model splits the topic into questions (structured output), {@code fanOut} gives each
 * question a lane of its own where a researcher model answers it, all at once, and a writer combines
 * the findings. The number of lanes is the model's choice, made at run time; each lane is a branch of
 * the execution, retried on its own, and a lane that fails fails only its own question until the
 * code decides otherwise.
 *
 * <pre>
 *   llm(ref)...as(Plan.class)                      the planner's answer, read into a record
 *   fanOut(name, items, item -> llm(...)...)        a lane per item, all at once; their results in order
 * </pre>
 *
 * <p>Runs against the stand-in models of {@code native-examples/stubs/ai_stub.py}; see LlmCalls.
 */
public class Research {

    static final String PLANNER = "litellm/research-planner";
    static final String RESEARCHER = "litellm/researcher";
    static final String WRITER = "litellm/research-writer";

    /** The planner's answer. */
    public record Plan(List<String> questions) {}

    public record Report(String topic, List<String> questions, List<String> findings, String summary) {}

    @Workflow(name = "research_report")
    public Report research(String topic) {
        Plan plan = llm("plan").model(PLANNER)
                .system("Split the topic into at most three questions. Answer only with JSON: {\"questions\": [\"...\"]}")
                .prompt("Topic: " + topic)
                .as(Plan.class);

        // one lane per question, all at once
        List<String> findings = fanOut("investigate", plan.questions(), question -> llm("answer").model(RESEARCHER)
                .system("Answer the question in two sentences.")
                .prompt(question)
                .as(String.class));

        String summary = llm("combine").model(WRITER)
                .system("Combine the findings into one short paragraph.")
                .prompt(String.join("\n", findings))
                .as(String.class);
        return new Report(topic, plan.questions(), findings, summary);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(Research.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            Research research = conductor.proxy(Research.class);
            WorkflowHandle<Report> run = conductor.start(() -> research.research("durable execution"));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(60)));
        } finally {
            client.shutdown();
        }
    }
}
