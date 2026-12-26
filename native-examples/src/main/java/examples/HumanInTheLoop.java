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
package examples;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.HumanTaskHandle;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.external;
import static org.conductoross.conductor.sdk.Conductor.human;
import static org.conductoross.conductor.sdk.Conductor.switchOn;

/**
 * Human in the loop: waiting for a person, or for another system, to answer.
 *
 * <pre>
 *   human(ref).title(text)              a HUMAN task: it waits for a person's answer, which
 *     .assignee(who).input(map)         comes back as the type given; empty when nobody answers
 *     .await(Type.class, timeout)       in time. title and assignee are for whatever shows the
 *                                       task to people; the server does not act on them.
 *   run.humanTasks()                    the human tasks waiting now, from the client: what each
 *   run.nextHumanTask(timeout)          asked (ref, title, assignee, input), and
 *   task.complete(answer)               complete(answer) to answer it
 *   external(ref)                       a WAIT task that any system completes, for example
 *     .await(Type.class, timeout)       POST /api/tasks/{workflowId}/{ref}/COMPLETED with the
 *                                       output as the JSON body
 *   run.completeTask(ref, output, t)    the same from Java: completes the task once the
 *                                       workflow reaches it
 *   switchOn(name, value).when(...)     the answer picks the path: pay when approved, tell the
 *                                       employee when rejected, escalate when nobody answered
 * </pre>
 *
 * The workflow may wait days for an answer; nothing is held meanwhile.
 *
 * <pre>
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:humanInTheLoop
 * </pre>
 *
 * This main answers the waits itself, as a manager and a bank would: one expense approved, one
 * rejected.
 */
public class HumanInTheLoop {

    public record Expense(String id, String employee, String manager, int amount, String reason) {}

    /** What the manager answers. */
    public record Decision(boolean approved, String comment) {}

    /** What the bank sends when the money has moved. */
    public record Transfer(String reference) {}

    @WorkerTask("request_transfer")
    public String requestTransfer(String employee, int amount) {
        return "transfer of " + amount + " to " + employee + " requested";
    }

    @WorkerTask("notify_employee")
    public String notifyEmployee(String employee, String message) {
        return "told " + employee + ": " + message;
    }

    @WorkerTask("escalate_expense")
    public String escalate(String expenseId, String manager) {
        return expenseId + " escalated past " + manager;
    }

    @Workflow(name = "expense_approval")
    public String approve(Expense expense) {
        if (expense.amount() <= 100) {
            requestTransfer(expense.employee(), expense.amount());
            return expense.id() + ": approved without review";
        }

        // a person decides; after three days without an answer, escalate
        Optional<Decision> decision = human("manager_review")
                .title("Approve " + expense.amount() + " for " + expense.employee() + ": " + expense.reason())
                .assignee(expense.manager())
                .input(Map.of("employee", expense.employee(), "amount", expense.amount(), "reason", expense.reason()))
                .await(Decision.class, Duration.ofDays(3));

        // the decision picks the path: a SWITCH named manager_decision, every case shown in the
        // diagram and the one taken run
        String outcome = decision.map(d -> d.approved() ? "approved" : "rejected").orElse("no_answer");
        return switchOn("manager_decision", outcome)
                .when("approved", () -> {
                    // ask the bank, then wait for the bank to say the money moved
                    requestTransfer(expense.employee(), expense.amount());
                    Optional<Transfer> transfer = external("bank_confirmation").await(Transfer.class, Duration.ofDays(5));
                    return expense.id() + ": approved (" + decision.get().comment() + "), paid as "
                            + transfer.map(Transfer::reference).orElse("unknown: the bank did not confirm");
                })
                .when("rejected", () -> {
                    notifyEmployee(expense.employee(), "expense " + expense.id() + " rejected: " + decision.get().comment());
                    return expense.id() + ": rejected, " + decision.get().comment();
                })
                .when("no_answer", () -> {
                    escalate(expense.id(), expense.manager());
                    return expense.id() + ": no answer in three days, escalated";
                })
                .get();
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.host().workflows(HumanInTheLoop.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            HumanInTheLoop humanInTheLoop = conductor.proxy(HumanInTheLoop.class);

            // approved: the bank is asked to pay, and confirms
            Expense travel = new Expense("EXP-7", "ana", "mia", 840, "conference travel");
            WorkflowHandle<String> approved = conductor.start(() -> humanInTheLoop.approve(travel));
            System.out.println("execution: " + approved.workflowId());
            HumanTaskHandle review = approved.nextHumanTask(Duration.ofSeconds(30));
            System.out.println("asked:     " + review.title().orElse(review.ref()) + " (" + review.ref()
                    + ", for " + review.assignee().orElse("anyone") + ")");
            review.complete(new Decision(true, "have a good trip"));
            approved.completeTask("bank_confirmation", new Transfer("TX-2291"), Duration.ofSeconds(30));
            System.out.println("result:    " + approved.result(Duration.ofSeconds(30)));

            // rejected: the employee is told why, and nothing is paid
            Expense dinner = new Expense("EXP-9", "ana", "mia", 460, "team dinner");
            WorkflowHandle<String> rejected = conductor.start(() -> humanInTheLoop.approve(dinner));
            System.out.println("execution: " + rejected.workflowId());
            HumanTaskHandle second = rejected.nextHumanTask(Duration.ofSeconds(30));
            System.out.println("asked:     " + second.title().orElse(second.ref()) + " (" + second.ref()
                    + ", for " + second.assignee().orElse("anyone") + ")");
            second.complete(new Decision(false, "over the team budget"));
            System.out.println("result:    " + rejected.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
