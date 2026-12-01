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

import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.AgentCall.AgentResult;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.Test;

import agents.Agents.Choice;
import agents.Agents.Ticket;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link Agents}, each agent answered as the stub agent in {@code stubs/ai_stub.py} answers it, and
 * the person's answer stubbed: no server, no agent. Polling, the callback, the retry of the failing
 * agent and the replay check need a server.
 */
class AgentsTest {

    private static final String ID = "T-1";
    private static final Ticket TICKET = new Ticket(ID, "http://agents");

    /** The nine AGENT calls the server check counts, in the order the code makes them. */
    private static final List<String> AGENT_CALLS =
            List.of("research", "audit", "support", "support_2", "whoami", "triage", "refund", "refund_2", "charge");

    private static AgentResult reply(String text, String state) {
        return new AgentResult(text, state, List.of(), "task-" + text.length(), "ctx-1");
    }

    /** Every agent answered as the stub agent answers, and the person chooses a refund to the card. */
    private static DurableTestEnvironment env() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory().workflows(Agents.class);
        env.agent("research").respond(reply("Done: Find tickets like " + ID, "completed"));
        env.agent("audit").respond(reply("Done: Audit the account behind " + ID, "completed"));
        env.agent("support").respond(reply("Agent reply: Summarize ticket " + ID + " has been reviewed.", "completed"));
        env.agent("support_2").respond(reply("Agent reply: What first? (turn 2 of this conversation).", "completed"));
        env.agent("whoami").respond(
                reply("Agent reply: Who is asking? has been reviewed. Authorized as support-bot.", "completed"));
        env.agent("triage").respond(new AgentResult("Triaged", "completed",
                List.of(Map.of("parts", List.of(
                        Map.of("kind", "text", "text", "Triaged"),
                        Map.of("kind", "data", "data", Map.of("priority", "high", "team", "billing"))))),
                "task-t", "ctx-2"));
        env.agent("refund").respond(reply("Refund to card or store credit?", "input-required"));
        env.agent("refund_2").respond(reply("Done, as you said: card", "completed"));
        env.agent("charge").fail("the agent failed");
        env.human("refund_choice").answer(new Choice("card"));
        return env;
    }

    @Test
    void everyAgentAnswersAsTheServerCheckExpects() {
        TestRun<List<String>> run = env().start(Agents::run, TICKET);

        assertEquals(Agents.expected(ID), run.result());
        assertEquals(AGENT_CALLS, run.ranTasks().stream().filter(AGENT_CALLS::contains).toList());
        assertTrue(run.ran("refund_choice"));
        assertFalse(run.ran("charge_2")); // a retry is the same task, not another call
    }

    @Test
    void noAnswerFromThePersonRefundsToStoreCredit() {
        DurableTestEnvironment env = env();
        env.human("refund_choice").timeout();
        env.agent("refund_2").respond(reply("Done, as you said: store credit", "completed"));

        List<String> out = env.start(Agents::run, TICKET).result();

        assertEquals("completed: Done, as you said: store credit", out.get(4));
    }

    @Test
    void anAgentThatNeedsNoInputIsNotAskedAgainAndNoPersonIsAsked() {
        DurableTestEnvironment env = env();
        env.agent("refund").respond(reply("Refunded to the card", "completed"));

        TestRun<List<String>> run = env.start(Agents::run, TICKET);

        assertEquals("completed: Refunded to the card", run.result().get(4));
        assertFalse(run.ran("refund_choice"));
        assertFalse(run.ran("refund_2"));
    }

    @Test
    void anAgentThatSucceedsAddsNoChargeLine() {
        DurableTestEnvironment env = env();
        env.agent("charge").respond(reply("charged", "completed"));

        List<String> out = env.start(Agents::run, TICKET).result();

        assertEquals(7, out.size());
        assertFalse(out.stream().anyMatch(line -> line.startsWith("charge ")));
    }

    @Test
    void aStructuredAnswerWithNoDataPartGivesNulls() {
        DurableTestEnvironment env = env();
        env.agent("triage").respond(reply("no data here", "completed"));

        assertEquals("priority null, team null", env.start(Agents::run, TICKET).result().get(3));
    }

    @Test
    void aLongRunningAgentThatFailsFailsTheWorkflowWhereItIsJoined() {
        DurableTestEnvironment env = env();
        env.agent("audit").fail("audit agent gone");

        WorkflowFailedException failure =
                assertThrows(WorkflowFailedException.class, () -> env.start(Agents::run, TICKET).result());
        assertEquals("task audit FAILED: audit agent gone", failure.getMessage());
    }
}
