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
package examples.deterministic;

import java.time.Duration;
import java.util.List;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.llm;

/**
 * Ticket triage: a deterministic workflow around a model.
 *
 * <p>A model reads the ticket and answers with a route (structured output, {@code as(Route.class)});
 * a plain Java {@code switch} on its team sends the ticket to that team's task, and an urgent ticket
 * pages the team's on-call. Compiled ({@code compiled = true}), it is a fixed graph: the model call,
 * a SWITCH with a case per team, and the page in a case of its own. The model is free in what it
 * says, not in what the workflow does with it.
 *
 * <p>The model's answer is checked where it arrives: a step on the server checks it against {@code
 * Route} (a team that is text, an {@code urgent} that is true or false). An answer that does not
 * fit (a team that is an object, {@code urgent: "maybe"}) fails the run there, with a reason that
 * names the value; nothing in the workflow reads it first.
 *
 * <p>Runs against the stand-in model {@code router} of {@code native-examples/stubs/ai_stub.py}, which
 * routes by the words a ticket uses; see LlmCalls.
 */
public class TicketTriage {

    static final String ROUTER = "litellm/ticket-router";
    static final String INSTRUCTIONS = """
            Route the ticket to one team: billing, technical or shipping, else human. Answer with JSON:
            {"team": ..., "reason": ..., "urgent": true when the customer says it is urgent}.""";

    public record Ticket(String id, String customer, String message) {}

    public record Route(String team, String reason, boolean urgent) {}

    public record Handled(String team, String reference, boolean paged) {}

    public static class Tasks {
        @WorkerTask("open_billing_case")
        public String billingCase(String ticketId, String customer) {
            return "BILL-" + ticketId + "-" + customer;
        }

        @WorkerTask("file_bug_report")
        public String bugReport(String ticketId, String reason) {
            return "BUG-" + ticketId;
        }

        @WorkerTask("trace_shipment")
        public String traceShipment(String ticketId) {
            return "TRACE-" + ticketId;
        }

        @WorkerTask("assign_to_person")
        public String assignHuman(String ticketId, String reason) {
            return "QUEUE-" + ticketId;
        }

        @WorkerTask("page_on_call")
        public String pageOnCall(String team, String ticketId) {
            return "paged " + team + " for " + ticketId;
        }
    }

    private final Tasks tasks;

    public TicketTriage(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "ticket_triage", version = 1, compiled = true)
    public Handled triage(Ticket ticket) {
        Route route = llm("classify").model(ROUTER).system(INSTRUCTIONS).prompt(ticket.message()).as(Route.class);
        String reference = switch (route.team()) {
            case "billing" -> tasks.billingCase(ticket.id(), ticket.customer());
            case "technical" -> tasks.bugReport(ticket.id(), route.reason());
            case "shipping" -> tasks.traceShipment(ticket.id());
            default -> tasks.assignHuman(ticket.id(), route.reason());
        };
        boolean paged = false;
        if (route.urgent()) {
            tasks.pageOnCall(route.team(), ticket.id());
            paged = true;
        }
        return new Handled(route.team(), reference, paged);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(TicketTriage.class).tasks(new Tasks()).start();
            for (Ticket t : List.of(new Ticket("T-1", "ana", "I was charged twice for my order, refund please"),
                    new Ticket("T-2", "bo", "The app crashes at login, URGENT"),
                    new Ticket("T-3", "cy", "Do you have a store in Lisbon?"))) {
                WorkflowHandle<Handled> run = conductor.start(TicketTriage::triage, t);
                System.out.println(t.id() + ": " + run.result(Duration.ofSeconds(30)) + "  (" + run.workflowId() + ")");
            }
        }
        client.shutdown();
    }
}
