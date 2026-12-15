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
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Loan decision: a deterministic workflow.
 *
 * <p>{@code @Workflow(compiled = true)}: when the host starts, the method is compiled into a regular
 * workflow definition, and the server runs that graph on its own. There is no replay: every
 * execution runs the graph registered when it started, and a later change to the code does not
 * reach executions already running. The method reads as ordinary Java:
 *
 * <ul>
 *   <li>each task call is a task;
 *   <li>each {@code if} on a task's result is a SWITCH, its condition JavaScript the server runs
 *       with Java's meaning ({@code monthly * 3 <= income} wraps at 32 bits as Java does);
 *   <li>{@code outcome}, set differently in each arm, is read after the arms from the one that ran;
 *   <li>the early {@code return} ends the workflow from inside its arm.
 * </ul>
 *
 * <p>The compiled run ends as the native run of this code would: the same result, or the same
 * failure. An application with {@code months = 0} fails where Java throws, with
 * {@code ArithmeticException: / by zero} and the line: the server sees the zero and fails the
 * workflow there, with a reason the compiler wrote (no host runs the code to ask the JVM).
 * {@code Conductor.definitions(LoanDecision.class)} prints the graph; see
 * {@code docs/compiled-workflows.md}.
 */
public class LoanDecision {

    public record Application(String applicant, int amount, int months, int income) {}

    public record CreditReport(int score, int openLoans, boolean bankrupt) {}

    public record Decision(String outcome, String reason, String reference) {}

    public static class Tasks {

        /** A credit bureau stand-in. */
        @WorkerTask("credit_report")
        public CreditReport creditReport(String applicant) {
            return switch (applicant) {
                case "ana" -> new CreditReport(780, 1, false);
                case "bo" -> new CreditReport(680, 3, false);
                case "cy" -> new CreditReport(700, 0, true);
                default -> new CreditReport(600, 5, false);
            };
        }

        /** An underwriter's review, for applications on the line. */
        @WorkerTask("underwriter_review")
        public String manualReview(String applicant, int score) {
            return score >= 670 ? "approved" : "declined";
        }

        @WorkerTask("notify_applicant")
        public String notifyApplicant(String applicant, String outcome) {
            return "letter-" + applicant + "-" + outcome;
        }
    }

    private final Tasks tasks;

    public LoanDecision(Tasks tasks) {
        this.tasks = tasks;
    }

    @Workflow(name = "loan_decision", version = 1, compiled = true)
    public Decision decide(Application application) {
        CreditReport credit = tasks.creditReport(application.applicant());
        if (credit.bankrupt()) {
            return new Decision("declined", "a bankruptcy is on file",
                    tasks.notifyApplicant(application.applicant(), "declined"));
        }
        int monthly = application.amount() / application.months();
        boolean affordable = monthly * 3 <= application.income();
        String outcome;
        if (credit.score() >= 720 && affordable) {
            outcome = "approved";
        } else if (credit.score() >= 620 && affordable) {
            outcome = tasks.manualReview(application.applicant(), credit.score());
        } else {
            outcome = "declined";
        }
        String reference = tasks.notifyApplicant(application.applicant(), outcome);
        return new Decision(outcome, "score " + credit.score() + ", " + monthly + " a month", reference);
    }

    @SuppressWarnings("unchecked")
    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            conductor.workflows(LoanDecision.class).tasks(new Tasks()).start();
            // the graph the server runs: the steps at the top level
            Map<String, Object> def = Conductor.definitions(LoanDecision.class).get(0);
            System.out.println("compiled into: " + ((List<Map<String, Object>>) def.get("tasks")).stream()
                    .map(t -> t.get("taskReferenceName") + " (" + t.get("type") + ")").toList());
            for (Application a : List.of(new Application("ana", 12_000, 12, 5_000), new Application("bo", 6_000, 6, 4_000),
                    new Application("cy", 1_000, 10, 9_000), new Application("dee", 50_000, 10, 2_000))) {
                WorkflowHandle<Decision> run = conductor.start(LoanDecision::decide, a);
                System.out.println(a.applicant() + ": " + run.result(Duration.ofSeconds(30)) + "  (" + run.workflowId() + ")");
            }
        }
        client.shutdown();
    }
}
