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
package agents;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import agents.Agents.Choice;
import agents.Agents.Ticket;
import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Agents} against a real server and the stub A2A agents: the replies, nine AGENT calls, a
 * long-running agent the server polled and one that called back, the workflow going on while they
 * worked, a person's answer continuing the agent task that asked, one retry of a failing agent,
 * and a replay against the code.
 */
@Tag("server")
class AgentsServerTest {

    @Test
    @SuppressWarnings("unchecked")
    void agentsAgainstTheStub() throws Exception {
        try (LiveServer.Hosted hosted = LiveServer.get().conductor()) {
            hosted.conductor().host().workflows(Agents.class).startHosting();
            hosted.awaitDefinitions(Agents.class);
            String id = "T-" + System.nanoTime() % 100000;
            WorkflowHandle<List<String>> run =
                    hosted.conductor().start(Agents::run, new Ticket(id, LiveServer.get().aiUrl()));
            run.completeTask("refund_choice", new Choice("card"), Duration.ofMinutes(2));
            assertEquals(Agents.expected(id), run.result(Duration.ofMinutes(3)));

            ServerExecution execution = ServerExecution.of(hosted.client(), run.workflowId());
            List<Map<String, Object>> tasks = execution.tasks();
            assertEquals(9, tasks.stream().filter(t -> "AGENT".equals(t.get("taskType")))
                    .map(t -> t.get("referenceTaskName")).distinct().count(), "AGENT calls");
            Map<String, Object> research = execution.task("research");
            assertTrue(((Number) research.get("pollCount")).intValue() >= 3,
                    "the server polled the long-running agent: pollCount " + research.get("pollCount"));
            Map<String, Object> audit = execution.task("audit");
            assertEquals("a2a-callback", audit.get("workerId"), "the agent's callback completed the audit");
            assertNotNull(((Map<String, Object>) audit.get("outputData")).get("pushToken"));
            assertTrue(endTime(execution.task("refund_2")) < endTime(research),
                    "the workflow went on while the long-running agents worked");
            Object asked = ((Map<String, Object>) execution.task("refund").get("outputData")).get("taskId");
            Object answered = ((Map<String, Object>) execution.task("refund_2").get("inputData")).get("taskId");
            assertNotNull(asked);
            assertEquals(asked, answered, "the answer continues the agent task that asked");
            assertEquals(2, tasks.stream().filter(t -> "charge".equals(t.get("referenceTaskName"))).count(),
                    "the failing agent was tried twice (one retry)");
            execution.assertReplays(Agents.class);
        }
    }

    private static long endTime(Map<String, Object> task) {
        return ((Number) task.get("endTime")).longValue();
    }
}
