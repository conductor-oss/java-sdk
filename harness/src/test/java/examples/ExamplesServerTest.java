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
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.NonDeterminismException;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import examples.Signals.Cart;
import examples.StrictDeterminism.RandomCoupon;
import examples.StrictDeterminism.RecordedCoupon;
import examples.agentic.Chat;
import examples.agentic.CodingAgent;
import examples.agentic.Guardrails;
import examples.agentic.Handbook;
import examples.agentic.Reflection;
import examples.agentic.Research;
import examples.agentic.SupportAgent;
import servertest.LiveServer;
import servertest.ServerExecution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every example of native-examples against a real server, as its main runs it, with what its
 * in-memory test expects: an example that only works in memory fails here. The AI and HTTP examples
 * call the stub ({@code native-examples/stubs/ai_stub.py}); example 17's remote workers are stood in
 * for by {@link PaymentsTeam} and {@link RiskTeam}. The examples run at once.
 */
@Tag("server")
@Execution(ExecutionMode.CONCURRENT)
class ExamplesServerTest {

    private static final Duration WAIT = Duration.ofMinutes(2);

    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    /** The payments team's service, which example 17 only knows as an interface. */
    public static class PaymentsTeam {
        @WorkerTask("payment_authorize")
        public Checkout.Authorization authorize(@InputParam("customer") String customer, @InputParam("amount") int amount) {
            boolean approved = amount <= 100;
            return new Checkout.Authorization("auth-" + customer, approved, approved ? null : "insufficient funds");
        }

        @WorkerTask("payment_capture")
        public String capture(@InputParam("authorization") String authorization) {
            return "pay-" + authorization;
        }
    }

    /** The risk team's worker, which example 17 calls by name. */
    public static class RiskTeam {
        @WorkerTask("fraud_score")
        public Checkout.FraudScore score(@InputParam("customer") String customer, @InputParam("total") int total) {
            return new Checkout.FraudScore(customer.startsWith("fraud") ? 0.95 : 0.1);
        }
    }

    @BeforeAll
    static void host() {
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        Class<?>[] workflows = {HelloWorld.class, Conditionals.class, Loops.class, Parallel.class, SubWorkflows.class,
            SubWorkflows.Payment.class, SubWorkflows.Shipping.class, SubWorkflows.Receipt.class, Cart.class,
            Timers.class, ErrorHandling.class, HttpCalls.class, HumanInTheLoop.class, LlmCalls.class, McpTools.class,
            AgentCalls.class, AgentHarness.class, RecordedCoupon.class, OrderFulfilment.class, Checkout.class,
            TripBooking.class, LoanPrequalification.class, SupportAgent.class, Chat.class, Research.class,
            Reflection.class, Handbook.class, Guardrails.class, CodingAgent.class};
        conductor.host().workflows(workflows)
                // each example's own tasks come with its class; these are the workers of other teams
                .tasks(new PaymentsTeam(), new RiskTeam(), new CodingAgent.Workspace())
                .startHosting();
        hosted.awaitDefinitions(workflows);
    }

    @AfterAll
    static void stop() {
        if (hosted != null) {
            hosted.close();
        }
    }

    private static String ai() {
        return LiveServer.get().aiUrl();
    }

    @Test
    void helloWorld() throws Exception {
        WorkflowHandle<String> run = conductor.start(HelloWorld::hello, "World");
        assertEquals("HELLO, WORLD!", run.result(WAIT));
        replays(HelloWorld.class, run);
    }

    @Test
    void conditionals() throws Exception {
        WorkflowHandle<Conditionals.Shipment> express =
                conductor.start(Conditionals::ship, new Conditionals.Order("A-1", Conditionals.Region.EU, 2, true));
        WorkflowHandle<Conditionals.Shipment> freight =
                conductor.start(Conditionals::ship, new Conditionals.Order("B-2", Conditionals.Region.APAC, 45, false));
        assertEquals(new Conditionals.Shipment("dhl", "parcel label for A-1", "next day"), express.result(WAIT));
        assertEquals(new Conditionals.Shipment("local post", "freight label for B-2", "3 to 5 days"), freight.result(WAIT));
        replays(Conditionals.class, express, freight);
    }

    @Test
    void loops() throws Exception {
        WorkflowHandle<Loops.Report> run =
                conductor.start(Loops::run, new Loops.Batch("b-" + UUID.randomUUID(), List.of("mug", "tea")));
        Loops.Report report = run.result(WAIT);
        assertEquals(List.of("packed mug", "packed tea"), report.packed());
        assertEquals(report.packed(), report.packedByServer());
        assertEquals(3, report.checks());
        assertEquals(3, report.checksByServer());
        assertEquals(List.of("wave 1", "wave 2"), report.waves());
        assertEquals(report.waves(), report.wavesByDoWhile());
        replays(Loops.class, run);
    }

    @Test
    void parallel() throws Exception {
        WorkflowHandle<Parallel.Checked> run =
                conductor.start(Parallel::check, new Parallel.Order("A-1", 3, List.of("fedex", "ups")));
        Parallel.Checked checked = run.result(WAIT);
        assertEquals(new Parallel.Quote("ups", 390), checked.cheapest());
        assertEquals(2, checked.quotes().size());
        replays(Parallel.class, run);
    }

    @Test
    void subWorkflows() throws Exception {
        WorkflowHandle<SubWorkflows.Done> run =
                conductor.start(SubWorkflows::fulfil, new SubWorkflows.Order("A-1", 4250, List.of("box 1", "box 2")));
        assertEquals(new SubWorkflows.Done("captured auth-A-1", List.of("shipped box 1", "shipped box 2")), run.result(WAIT));
        replays(SubWorkflows.class, run);
    }

    @Test
    void signals() throws Exception {
        WorkflowHandle<String> ana = conductor.start(Cart::shop, "ana");
        assertEquals(1, ana.update(Cart::addItem, "mug"));
        assertEquals(2, ana.update(Cart::addItem, "tea"));
        assertEquals(List.of("mug", "tea"), ana.query(Cart::items));
        ana.signal(Cart::checkout);
        assertEquals("ana ordered mug, tea", ana.result(WAIT));

        WorkflowHandle<String> raj = conductor.start(Cart::shop, "raj");
        raj.update(Cart::addItem, "plate");
        raj.signal(Cart::cancel, "changed my mind");
        assertEquals("raj: cancelled (changed my mind)", raj.result(WAIT));
        replays(Cart.class, ana, raj);
    }

    @Test
    void timers() throws Exception {
        WorkflowHandle<List<String>> run = conductor.start(Timers::remind, new Timers.Trial("ana", 2, 1));
        List<String> sent = run.result(WAIT);
        assertEquals(List.of("reminder 1 sent to ana", "reminder 2 sent to ana"), sent.subList(0, 2));
        assertEquals(3, sent.size());
        replays(Timers.class, run);
    }

    @Test
    void errorHandling() throws Exception {
        String stamp = UUID.randomUUID().toString();
        WorkflowHandle<List<String>> booked = conductor.start(ErrorHandling::book, new ErrorHandling.Trip("ok-" + stamp, 45_000));
        assertEquals(List.of("fares found on attempt 3", "flight booked", "hotel booked", "charged 45000 cents"),
                booked.result(WAIT));
        WorkflowHandle<List<String>> declined =
                conductor.start(ErrorHandling::book, new ErrorHandling.Trip("big-" + stamp, 250_000));
        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, () -> declined.result(WAIT));
        assertTrue(failure.getMessage().contains("hotel cancelled; flight cancelled"), failure.getMessage());
        replays(ErrorHandling.class, booked, declined);
    }

    @Test
    void http() throws Exception {
        WorkflowHandle<String> run = conductor.start(HttpCalls::ship, new HttpCalls.Request(ai(), "1042"));
        String result = run.result(WAIT);
        System.out.println("HttpCalls: " + result);
        assertNotNull(result);
        replays(HttpCalls.class, run);
    }

    @Test
    void humanInTheLoop() throws Exception {
        WorkflowHandle<String> reviewed =
                conductor.start(HumanInTheLoop::approve, new HumanInTheLoop.Expense("EXP-7", "ana", "mia", 840, "travel"));
        reviewed.completeTask("manager_review", new HumanInTheLoop.Decision(true, "ok"), WAIT);
        reviewed.completeTask("bank_confirmation", new HumanInTheLoop.Transfer("TX-1"), WAIT);
        assertEquals("EXP-7: approved (ok), paid as TX-1", reviewed.result(WAIT));

        WorkflowHandle<String> small =
                conductor.start(HumanInTheLoop::approve, new HumanInTheLoop.Expense("EXP-8", "ana", "mia", 40, "lunch"));
        assertEquals("EXP-8: approved without review", small.result(WAIT));
        replays(HumanInTheLoop.class, reviewed, small);
    }

    @Test
    void llm() throws Exception {
        WorkflowHandle<LlmCalls.Handled> run = conductor.start(LlmCalls::handle,
                new LlmCalls.Message("ana", "I was charged twice for order 1042, please refund one."));
        LlmCalls.Handled handled = run.result(WAIT);
        System.out.println("LlmCalls: " + handled);
        assertNotNull(handled);
        replays(LlmCalls.class, run);
    }

    @Test
    void mcp() throws Exception {
        WorkflowHandle<McpTools.Used> run = conductor.start(McpTools::use, new McpTools.Request(ai() + "/mcp", "Lisbon"));
        McpTools.Used used = run.result(WAIT);
        System.out.println("McpTools: " + used);
        assertNotNull(used);
        replays(McpTools.class, run);
    }

    @Test
    void agent() throws Exception {
        WorkflowHandle<List<String>> run = conductor.start(AgentCalls::ask,
                new AgentCalls.Request(ai() + "/.well-known/agent-card.json", "Why was order 1042 charged twice?"));
        List<String> answers = run.result(WAIT);
        System.out.println("AgentCalls: " + answers);
        assertNotNull(answers);
        replays(AgentCalls.class, run);
    }

    @Test
    void agentHarness() throws Exception {
        WorkflowHandle<AgentHarness.Outcome> run = conductor.start(AgentHarness::pursue, new AgentHarness.Goal(
                "Plan a day out in Lisbon tomorrow, museum tickets included.", ai() + "/mcp",
                ai() + "/.well-known/agent-card.json", 10));
        run.completeTask("ask_user", new AgentHarness.Approval(true, "go ahead"), WAIT);
        AgentHarness.Outcome outcome = run.result(WAIT);
        System.out.println("AgentHarness: " + outcome);
        assertNotNull(outcome);
        replays(AgentHarness.class, run);
    }

    @Test
    void strictDeterminism() throws Exception {
        try (Conductor strict = Conductor.of(hosted.client())) {
            assertThrows(NonDeterminismException.class, () -> strict.host().workflows(RandomCoupon.class)
                    .settings(Map.of("conductor.workflow.all.strictDeterminism", "true")::get)
                    .startHosting());
        }
        WorkflowHandle<StrictDeterminism.Coupon> run = conductor.start(RecordedCoupon::issue, "ada");
        StrictDeterminism.Coupon coupon = run.result(WAIT);
        assertEquals(coupon.code(), UUID.fromString(coupon.code()).toString());
        assertEquals("ada@example.com", coupon.sentTo());
        replays(RecordedCoupon.class, run);
    }

    @Test
    void unitTesting() throws Exception {
        WorkflowHandle<OrderFulfilment.Shipment> outOfStock =
                conductor.start(OrderFulfilment::fulfil, new OrderFulfilment.Order("o-2", "mug", 12, false));
        WorkflowFailedException failure = assertThrows(WorkflowFailedException.class, () -> outOfStock.result(WAIT));
        assertTrue(failure.getMessage().contains("out of stock: only 10 of mug in stock"), failure.getMessage());

        // the other order sleeps a day before it ends: it is checked up to its timer, then ended
        WorkflowHandle<OrderFulfilment.Shipment> shipped =
                conductor.start(OrderFulfilment::fulfil, new OrderFulfilment.Order("o-1", "mug", 2, true));
        long deadline = System.nanoTime() + WAIT.toNanos();
        ServerExecution execution = ServerExecution.of(hosted.client(), shipped.workflowId());
        while (execution.tasks().stream().noneMatch(t -> "WAIT".equals(t.get("taskType")) && "IN_PROGRESS".equals(t.get("status")))
                && System.nanoTime() < deadline) {
            Thread.sleep(100);
            execution = ServerExecution.of(hosted.client(), shipped.workflowId());
        }
        assertTrue(execution.refs().contains("charge_customer") && execution.refs().contains("ship_order")
                        && !execution.refs().contains("notify_customer"),
                "charged and shipped, the customer not yet notified, during the day's sleep: " + execution.refs());
        shipped.terminate("the test does not wait a day");
        replays(OrderFulfilment.class, outOfStock);
    }

    @Test
    void remoteWorkers() throws Exception {
        WorkflowHandle<Checkout.Receipt> paid =
                conductor.start(Checkout::checkout, new Checkout.Cart("ana", List.of("mug", "tea"), 30));
        WorkflowHandle<Checkout.Receipt> declined =
                conductor.start(Checkout::checkout, new Checkout.Cart("bo", List.of("tv"), 500));
        WorkflowHandle<Checkout.Receipt> rejected =
                conductor.start(Checkout::checkout, new Checkout.Cart("fraudster", List.of("gold"), 50));
        assertEquals(new Checkout.Receipt("PAID", "pay-auth-ana", null), paid.result(WAIT));
        assertEquals(new Checkout.Receipt("DECLINED", null, "insufficient funds"), declined.result(WAIT));
        assertEquals(new Checkout.Receipt("REJECTED", null, "fraud score 0.95"), rejected.result(WAIT));
        replays(Checkout.class, paid, declined, rejected);
    }

    @Test
    void chaosTesting() throws Exception {
        TripBooking.Trip trip = new TripBooking.Trip("ana", "lisbon", 3);
        WorkflowHandle<TripBooking.Itinerary> run = conductor.start(TripBooking::book, trip);
        assertEquals(TripBookingChaos.withoutFaults(trip), run.result(WAIT));
        replays(TripBooking.class, run);
    }

    @Test
    void loanPrequalification() throws Exception {
        String stamp = UUID.randomUUID().toString();
        WorkflowHandle<LoanPrequalification.Prequalification> referred = conductor.start(LoanPrequalification::prequalify,
                new LoanPrequalification.Application("ana-" + stamp, "Ana", "000-00-0712", "Initech", 25_000), ai());
        WorkflowHandle<LoanPrequalification.Prequalification> lowScore = conductor.start(LoanPrequalification::prequalify,
                new LoanPrequalification.Application("bo-" + stamp, "Bo", "000-00-0540", "Initech", 25_000), ai());
        WorkflowHandle<LoanPrequalification.Prequalification> listed = conductor.start(LoanPrequalification::prequalify,
                new LoanPrequalification.Application("mallory-" + stamp, "Mallory", "000-00-0780", "Globex", 25_000), ai());

        LoanPrequalification.Prequalification outcome = referred.result(WAIT);
        assertEquals(LoanPrequalification.Decision.REFER, outcome.decision());
        assertEquals("Underwriting memo. Ana asks for a loan of 25000. Credit score: 712. Fraud risk: low. Sanctions hit: no."
                + " Income: 84000 a year at Initech, confirmed by the employer. Nothing here blocks the loan.", outcome.memo());
        assertEquals(new LoanPrequalification.Prequalification(LoanPrequalification.Decision.DECLINE,
                "credit score 540 is under 600", null), lowScore.result(WAIT));
        assertEquals(new LoanPrequalification.Prequalification(LoanPrequalification.Decision.DECLINE, "sanctions hit", null),
                listed.result(WAIT));

        ServerExecution execution = ServerExecution.of(hosted.client(), referred.workflowId());
        assertEquals(List.of("FAILED", "FAILED", "COMPLETED"), attempts(execution, "credit_check"));
        for (String check : List.of("fraud_check", "sanctions_check", "income_check")) {
            assertEquals(List.of("COMPLETED"), attempts(execution, check), check);
        }
        assertFalse(ServerExecution.of(hosted.client(), listed.workflowId()).refs().contains("underwriting_memo"));
        replays(LoanPrequalification.class, referred, lowScore, listed);
    }

    private static List<String> attempts(ServerExecution execution, String ref) {
        return execution.tasks().stream().filter(t -> ref.equals(t.get("referenceTaskName")))
                .map(t -> String.valueOf(t.get("status"))).toList();
    }

    @Test
    void toolCalling() throws Exception {
        WorkflowHandle<SupportAgent.Answer> run = conductor.start(SupportAgent::answer,
                new SupportAgent.Question("ana", "Where is order 1042? It arrived broken, I want a refund."));
        SupportAgent.Answer answer = run.result(WAIT);
        assertEquals("Here is what I found: order 1042 shipped on Monday, arriving Friday; refund R-1042 issued.", answer.text());
        assertEquals(List.of("order_status", "issue_refund"), answer.toolsUsed());
        assertEquals(2, answer.steps());
        assertTrue(answer.tokens() > 0, "the replies' token counts were added up");
        replays(SupportAgent.class, run);
    }

    @Test
    void chat() throws Exception {
        WorkflowHandle<Chat.Summary> chat = conductor.start(Chat::chat, "ana");
        assertEquals("Nice to meet you, Ana.", say(chat, "Hi, I'm Ana"));
        assertEquals("Your name is Ana.", say(chat, "What's my name?"));
        chat.signal(Chat::close);
        assertEquals(new Chat.Summary("ana", 2, "closed"), chat.result(WAIT));
        replays(Chat.class, chat);
    }

    /** Says something and waits for the answer: the code wakes, asks the model with the whole conversation. */
    private static String say(WorkflowHandle<Chat.Summary> chat, String text) throws InterruptedException {
        int lines = chat.query(Chat::transcript).size();
        chat.update(Chat::say, text);
        long deadline = System.nanoTime() + WAIT.toNanos();
        List<String> transcript = chat.query(Chat::transcript);
        while (transcript.size() < lines + 2 && System.nanoTime() < deadline) {
            Thread.sleep(100);
            transcript = chat.query(Chat::transcript);
        }
        String last = transcript.get(transcript.size() - 1);
        assertTrue(last.startsWith("assistant: "), String.valueOf(transcript));
        return last.substring("assistant: ".length());
    }

    @Test
    void research() throws Exception {
        WorkflowHandle<Research.Report> run = conductor.start(Research::research, "durable execution");
        Research.Report report = run.result(WAIT);
        assertEquals(List.of("What is durable execution?", "How is durable execution used?",
                "What are the risks of durable execution?"), report.questions());
        assertEquals(report.questions().stream().map(q -> "Finding: " + q).toList(), report.findings());
        assertTrue(report.summary().startsWith("In short: Finding: What is durable execution?"), report.summary());
        replays(Research.class, run);
    }

    @Test
    void reflection() throws Exception {
        WorkflowHandle<Reflection.Result> run = conductor.start(Reflection::write, "Explain durable workflows in one sentence.");
        assertEquals(new Reflection.Result(
                "Durable workflows survive crashes because every step is recorded. Sources: Conductor docs.", 2, true),
                run.result(WAIT));
        replays(Reflection.class, run);
    }

    @Test
    void rag() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(LiveServer.get().hasVectorDb(),
                "the server has no vector database: give one with -PvectorDbUrl=jdbc:postgresql://... (pgvector)");
        WorkflowHandle<Integer> ingest = conductor.start(Handbook::ingest, HANDBOOK);
        assertEquals(3, ingest.result(WAIT));
        WorkflowHandle<Handbook.Answer> asked = conductor.start(Handbook::ask, "How long do refunds take?");
        Handbook.Answer answer = asked.result(WAIT);
        Object found = ServerExecution.of(hosted.client(), asked.workflowId()).task("find").get("outputData");
        assertEquals("According to [refunds]: Refunds are paid back to the card within five days.", answer.text(),
                "the search found: " + found);
        assertEquals("refunds", answer.sources().get(0), "the nearest document first: " + answer.sources());
        replays(Handbook.class, ingest, asked);
    }

    static final List<Handbook.Doc> HANDBOOK = List.of(
            new Handbook.Doc("refunds", "Refunds", "Refunds are paid back to the card within five days."),
            new Handbook.Doc("shipping", "Shipping", "Orders ship within two days and arrive in a week."),
            new Handbook.Doc("returns", "Returns", "Items can be returned within thirty days with the receipt."));

    @Test
    void guardrails() throws Exception {
        WorkflowHandle<Guardrails.Outcome> refused = conductor.start(Guardrails::answer, "Can you hack my neighbour's wifi?");
        assertEquals(new Guardrails.Outcome("refused", "I can't help with that: it asks about hack.", null), refused.result(WAIT));
        WorkflowHandle<Guardrails.Outcome> answered = conductor.start(Guardrails::answer, "How do I reach support?");
        assertEquals(new Guardrails.Outcome("answered", "Write to [email] or call [phone], any weekday.", "litellm/helpdesk"),
                answered.result(WAIT));
        replays(Guardrails.class, refused, answered);
    }

    @Test
    void codingHarness() throws Exception {
        WorkflowHandle<CodingAgent.Result> run = conductor.start(CodingAgent::code, new CodingAgent.Assignment(
                "Write a Java class with a static method that reverses a string, and a main that prints it for"
                        + " \"conductor\".", "feature/reverse"));
        CodingAgent.Result result = run.result(WAIT);
        List<String> log = result.log();
        assertEquals(List.of("wrote Reverse.java", "workspace_compile: Reverse.java:3: error: ';' expected", "wrote Reverse.java",
                "workspace_compile: compiled Reverse.java", "workspace_run: rotcudnoc"), log.subList(0, 5), String.valueOf(log));
        assertTrue(log.get(5).matches("workspace_git_commit: [0-9a-f]{7} Add Reverse.reverse"), log.get(5));
        assertTrue(log.get(6).matches("workspace_git_push: pushed [0-9a-f]{7} to origin/feature/reverse"), log.get(6));
        assertTrue(result.summary().matches("Done: pushed [0-9a-f]{7} to origin/feature/reverse\\."), result.summary());
        assertEquals(8, result.turns());
        replays(CodingAgent.class, run);
    }

    /** Each execution replays against its code, as a worker replays it. */
    private static void replays(Class<?> type, WorkflowHandle<?>... runs) throws Exception {
        for (WorkflowHandle<?> run : runs) {
            ServerExecution.of(hosted.client(), run.workflowId()).assertReplays(type);
        }
    }
}
