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
package kitchensink;

import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.AgentCall;
import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.McpCall;
import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;

import kitchensink.KitchenSinkModel.Approval;
import kitchensink.KitchenSinkModel.Callback;
import kitchensink.KitchenSinkModel.CancelRequest;
import kitchensink.KitchenSinkModel.FanoutPlan;
import kitchensink.KitchenSinkModel.JobStatus;
import kitchensink.KitchenSinkModel.KitchenSinkInput;
import kitchensink.KitchenSinkModel.KitchenSinkResult;
import kitchensink.KitchenSinkModel.OddEven;
import kitchensink.KitchenSinkModel.Receipt;
import kitchensink.KitchenSinkModel.Stats;
import kitchensink.KitchenSinkModel.SubFlowInput;
import kitchensink.KitchenSinkModel.SubFlowResult;
import kitchensink.KitchenSinkModel.Summary;
import tools.jackson.databind.JsonNode;

import static org.conductoross.conductor.sdk.Conductor.agent;
import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.doWhile;
import static org.conductoross.conductor.sdk.Conductor.event;
import static org.conductoross.conductor.sdk.Conductor.external;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.forEach;
import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.human;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.llm;
import static org.conductoross.conductor.sdk.Conductor.mcp;
import static org.conductoross.conductor.sdk.Conductor.now;
import static org.conductoross.conductor.sdk.Conductor.once;
import static org.conductoross.conductor.sdk.Conductor.random;
import static org.conductoross.conductor.sdk.Conductor.repeatUntil;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.sleepUntil;
import static org.conductoross.conductor.sdk.Conductor.startWorkflow;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.conductoross.conductor.sdk.Conductor.task;
import static org.conductoross.conductor.sdk.Conductor.workflowId;

/**
 * The kitchensink workflow, written as code. A plain class: the @Workflow method is the workflow,
 * and any method on any class can be one. No base class, no interface.
 *
 * Section 1 mirrors rest/src/main/resources/kitchensink/kitchensink.json task for task, with the same
 * task names and reference names, so the two diagrams can be compared side by side. The decision is
 * a switchOn, switch_oddEven (oddEvenDecision in the JSON).
 * Section 2 adds what the JSON version has no equivalent for: timers and a polling loop in plain
 * loops, signals, updates, queries, human tasks, external callbacks, compensation and an LLM call.
 * Section 3 covers iteration, timers until an instant, MCP and A2A agents.
 * Section 4 composes the constructs inside each other: nested ifs and switches, ifs and forks in
 * loops, loops and sub workflows in forks, lanes started inside an if. Plain ifs, switches and loops
 * are code: the execution shows the calls they made, in order.
 * Section 5 uses Conductor's own constructs for the same ideas: switchOn, doWhile, the loops the
 * server runs (forEach, repeatUntil), fanOut named after its call site, a workflow started by name,
 * random() and workflowId().
 *
 * The one sentence: every static call imported from Conductor goes to the server and shows in the
 * graph; everything else is just Java.
 *
 *   tasks.x(...)                     SIMPLE task, run by whichever worker polls that name
 *   task("name")...                  the same, when the name is only known at runtime
 *   if / switch                      code: no task of its own; the calls of the arm taken, in order
 *   switchOn(name, value)            a SWITCH: every case shows, and the one taken, named by the code
 *   for / while / do-while           code: no task of its own; the calls of each pass, in order
 *   doWhile(name, body, condition)   a loop the diagram draws as a DO_WHILE, an iteration per pass
 *   forEach, repeatUntil             loops the server runs: a DO_WHILE, the code wakes once
 *   async, fanOut, child, sleep,     server-side tasks: FORK_JOIN, FORK_JOIN_DYNAMIC, SUB_WORKFLOW, WAIT,
 *   http, human, ...                 HTTP, HUMAN, EVENT, START_WORKFLOW, LLM_*
 *   once(name, () -> ...)            Java executed here, once, with the result recorded on the execution
 *   now(), random(), workflowId()    the same for the time, a random number and this run's id
 *   everything else                  plain Java, invisible to the server
 *
 * One workflow per construct, each with its alternatives, is in the primitives package.
 *
 * Three rules:
 *   1. anything non-deterministic or with a side effect that is not a task goes through once(), now()
 *      or random()
 *   2. calls are matched by task name and ordinal within their lane on a re-run; inputs are not
 *      compared. Logging, and changing calls in code that running executions have not reached
 *      yet, are safe. Most changes to calls before that point hold them, but some are not
 *      detected and give a call the result recorded for another: two calls of the same task
 *      swapped, a call's input changed, and some calls added or removed (the rule 7 table in
 *      design/native-workflows/determinism.md lists each)
 *   3. blocking I/O belongs in tasks, or in once() when it is small
 *
 * Failures: a task whose retries are exhausted throws TaskFailure at the call. Catch it to
 * compensate or continue; let it propagate and the workflow fails with that reason. The task
 * itself shows FAILED in the UI either way.
 */
public class KitchenSinkWorkflow {

    // The tasks, taken as a constructor parameter. Conductor creates the workflow for each re-run
    // and passes a stand-in whose calls schedule the tasks: tasks.charge(...) runs once, on a
    // worker, however often the code re-runs, and a re-run gets the recorded result back. A
    // KitchenSinkTasks created here instead would run its methods in the workflow on every re-run,
    // so Conductor rejects it.
    private final KitchenSinkTasks tasks;

    public KitchenSinkWorkflow(KitchenSinkTasks tasks) {
        this.tasks = tasks;
    }

    // Workflow variables: durable, shown in the UI and the API as workflow.variables, restored on
    // a re-run. Every other field is an ordinary field (injected clients, caches) and is not persisted.
    @Variable private String stage = "new";
    @Variable private boolean cancelled;
    @Variable private List<String> notes = new ArrayList<>();

    // Handlers run between pauses of the workflow method, never concurrently with it.
    @Signal("cancel")
    public void cancel(CancelRequest request) {
        cancelled = true;
        notes.add("cancelled: " + request.reason());
    }

    @Update("addNote")                       // a signal whose return value goes back to the caller
    public int addNote(String note) {
        notes.add(note);
        return notes.size();
    }

    @Query("summary")                        // computed on the worker; variables need no query, read them directly
    public String summary() {
        return stage + " (" + notes.size() + " notes)";
    }

    @Workflow(name = "kitchensink", version = 1, ownerEmail = "example@email.com", timeout = "P3D")
    public KitchenSinkResult kitchenSink(KitchenSinkInput input) {
        Deque<Runnable> compensations = new ArrayDeque<>();

        // once(): execute this Java here, once, and record the result. Ids, config reads, small
        // calls that do not deserve a task. Recorded on the execution; it is not a step in the graph.
        String runId = once("runId", () -> "ks-" + UUID.randomUUID());

        // ---------------------------------------------------------------- section 1: the JSON kitchensink
        // The .ref("...") and "fanout1"-style names below exist only to match the JSON definition.
        // In ordinary code they are omitted and derived from the task name or the call site.
        stage = "classic";

        // task_1 (SIMPLE): a plain call, typed by the worker method; no interface to write
        Stats stats = tasks.task1(input.mod(), input.oddEven());

        // event_0 (EVENT). Sinks "sqs:queue" and "kafka:topic" work the same way.
        event("event_0").to("conductor").send(stats);

        // task_2 (DYNAMIC): the task name is a runtime value, so this is the by-name call
        OddEven oddEven = task(input.task2Name()).ref("task_2")
                .input("mod", stats.mod())
                .input("oddEven", stats.oddEven())
                .as(OddEven.class);

        // switch_oddEven (SWITCH): the JSON kitchensink's oddEvenDecision, a switch the execution
        // shows with every case and the one the value took. The taken case runs as ordinary code and
        // its calls land inside that branch; the others show what they would call.
        switchOn("switch_oddEven", oddEven.oddEven())
                .when("0", () -> {
                    // task_4 (SIMPLE) decides what to fan out; fanout1 + join1 (FORK_JOIN_DYNAMIC + JOIN).
                    // A case may make several calls; fanOut runs in stages, one dynamic fork per stage.
                    FanoutPlan plan = tasks.task4(oddEven);
                    List<Map<String, Object>> results = fanOut("fanout1", plan.tasks(),
                            t -> task(t.name()).input(t.input()).asMap());
                    notes.add("fanned out " + results.size() + " tasks");
                })
                .when("1", () -> {
                    // forkx + join2 (FORK_JOIN + JOIN). Each async block is a branch that runs on its own:
                    // the first child starts the moment task_10 finishes, whatever task_11 is doing.
                    // (Child refs derive as sub_flow_1 and sub_flow_1_2; the JSON calls them wf3 and wf4.)
                    Future<SubFlowResult> wf3 = async(() -> {
                        tasks.task10();
                        return child(SubFlow::run, new SubFlowInput(stats.mod(), stats.oddEven()));
                    });
                    Future<SubFlowResult> wf4 = async(() -> {
                        tasks.task11();
                        return child(SubFlow::run, new SubFlowInput(stats.mod(), stats.oddEven()));
                    });
                    join(wf3, wf4);
                    notes.add("sub flows: " + wf3.resultNow().task6() + " / " + wf4.resultNow().task6());
                })
                .otherwise(() -> {
                    throw new WorkflowFailedException("unexpected oddEven: " + oddEven.oddEven());
                })
                .run();

        // get_es_1 (HTTP): runs on the server, no worker involved. Needs Elasticsearch on 9200,
        // as the JSON kitchensink does; without it the call fails and we carry on with empty lists.
        List<String> statuses = List.of();
        List<String> workflowIds = List.of();
        try {
            JsonNode search = http("get_es_1")
                    .get("http://localhost:9200/conductor/_search?size=10")
                    .asJson();
            statuses = search.findValuesAsString("status");         // ${get_es_1.output..status}
            workflowIds = search.findValuesAsString("workflowId");   // ${get_es_1.output..workflowId}
        } catch (TaskFailure e) {
            notes.add("search unavailable: " + e.getMessage());
        }

        // task_30 (SIMPLE)
        Summary summary = tasks.task30(statuses, workflowIds);

        // ---------------------------------------------------------------- section 2: beyond the JSON sink
        stage = "extended";

        // A timer in a plain loop. Each sleep is a WAIT task; the code wakes once per iteration.
        for (int tick = 1; tick <= 3 && !cancelled; tick++) {
            sleep(Duration.ofSeconds(tick));
            notes.add("tick " + tick + " at " + now());
        }

        // A polling loop with backoff: check, wait, check again. Each check is a task and each
        // wait a WAIT; the code wakes after each one. (repeatUntil runs the whole loop on the server.)
        JobStatus status = tasks.checkStatus(runId);
        Duration wait = Duration.ofSeconds(input.quickTimers() ? 1 : 5);
        for (int attempt = 1; !status.done() && attempt < 20; attempt++) {
            sleep(wait);
            wait = wait.multipliedBy(2).compareTo(Duration.ofMinutes(5)) < 0 ? wait.multipliedBy(2) : Duration.ofMinutes(5);
            status = tasks.checkStatus(runId);
        }

        // Compensation is plain try/catch. A task whose retries are exhausted throws TaskFailure.
        // If task_30 fails after the charge succeeded, the refund runs.
        Receipt receipt = null;
        try {
            receipt = tasks.charge(runId, input.mod() * 100);
            Receipt charged = receipt;
            compensations.push(() -> tasks.refund(runId, charged.amount()));
            tasks.task30(List.of("after-charge"), workflowIds);
        } catch (TaskFailure e) {
            notes.add("compensating: " + e.getMessage());
            while (!compensations.isEmpty()) {
                compensations.pop().run();
            }
        }

        // HUMAN task: shows up in the UI and the human task API. Empty when nobody answers in time.
        Optional<Approval> approval = human("approval")
                .assignee("finance")
                .input(Map.of("runId", runId, "amount", input.mod() * 100))
                .await(Approval.class, Duration.ofDays(2));

        // External callback: a WAIT that any system completes with
        //   POST /api/tasks/{workflowId}/callback/COMPLETED   {"payload": "..."}
        Optional<Callback> callback = external("callback")
                .await(Callback.class, Duration.ofHours(1));

        // Wait for something a handler changes. Handlers mutate variables, this re-checks them.
        boolean enoughNotes = awaitCondition(() -> cancelled || notes.size() >= 5, Duration.ofMinutes(10));

        // Fire-and-forget workflow (START_WORKFLOW): no join, no wait, returns the new workflow id.
        // By name, startWorkflow("audit_log", 1, input) starts any registered definition.
        startWorkflow(SubFlow::run, new SubFlowInput(input.mod(), enoughNotes ? "1" : "0"));

        // LLM call on the server (LLM_CHAT_COMPLETE): no model SDK on the worker. Needs a model
        // provider configured on the server; without one we fall back to a plain note.
        String note;
        try {
            note = llm("delivery_note")
                    .model("openai/gpt-4o-mini")
                    .prompt("Summarize these notes in one sentence: " + String.join("; ", notes))
                    .as(String.class);
        } catch (TaskFailure e) {
            note = String.join("; ", notes);
        }

        // ---------------------------------------------------------------- section 3: iteration, dates, AI
        stage = "ai";

        // One task per item, in order. (forEach runs the loop on the server and wakes the code once.)
        List<String> labels = new ArrayList<>();
        for (String box : List.of("box-1", "box-2", "box-3")) {
            labels.add(tasks.labelItem(box));
        }

        // WAIT until an instant (resolved to the minute by the server). Quick timers wait until the
        // start of this minute, which has passed: the WAIT ends at once.
        sleepUntil(input.quickTimers() ? now().truncatedTo(ChronoUnit.MINUTES) : now().plusSeconds(60));

        // MCP: list a server's tools and call one, from the Conductor server.
        List<McpCall.McpTool> tools = mcp("mcp_tools").server(input.mcpServer()).listTools();
        McpCall.McpResult weather =
                mcp("mcp_weather").server(input.mcpServer()).call("get_weather", Map.of("city", "Seattle"));

        // An AI agent over A2A, discovered from its agent card; the server waits for its reply.
        AgentCall.AgentResult reply =
                agent("support_agent").remote(input.agentUrl()).ask("Summarize order " + runId);

        // ---------------------------------------------------------------- section 4: composition
        stage = "composition";
        String lane = oddEven.oddEven();
        List<String> composed = new ArrayList<>();

        // if -> if / switch -> task: the if's true arm holds another if, its else a switch.
        boolean odd = lane.equals("1");
        String nested;
        if (odd) {
            boolean big = input.mod() > 3;
            if (big) {
                nested = tasks.step("odd-big");
            } else {
                nested = tasks.step("odd-small");
            }
        } else {
            switch (lane) {
                case "0" -> nested = tasks.step("even-only");
                default -> nested = "no task";
            }
        }
        composed.add(nested);

        // while -> if: a Java loop is code: the execution shows the call each pass makes, in order.
        int pass = 1;
        while (pass <= 2) {
            if (pass % 2 == 1) {
                composed.add(tasks.step("while-odd"));
            } else {
                composed.add(tasks.step("while-even"));
            }
            pass++;
        }

        // loop -> fork -> if: a fork and its join each round, with an if in one branch.
        for (int round = 1; round <= 2; round++) {
            String name = "r" + round;
            boolean first = round == 1;
            Future<String> left = async(() -> {
                String picked;
                if (first) {
                    picked = tasks.step(name + "-first");
                } else {
                    picked = tasks.step(name + "-later");
                }
                return picked;
            });
            Future<String> right = async(() -> tasks.step(name + "-right"));
            join(left, right);
            composed.add(left.resultNow());
            composed.add(right.resultNow());
        }

        // fork -> loop: a loop in each branch, each lane running its own.
        Future<List<String>> labelLoop = async(() -> {
            List<String> labelled = new ArrayList<>();
            for (String item : List.of("x", "y")) {
                labelled.add(tasks.labelItem(item));
            }
            return labelled;
        });
        Future<String> codeLoop = async(() -> {
            String last = "";
            for (int i = 1; i <= 2; i++) {
                last = tasks.step("code-loop-" + i);
            }
            return last;
        });
        join(labelLoop, codeLoop);
        composed.addAll(labelLoop.resultNow());
        composed.add(codeLoop.resultNow());

        // fork -> sub workflow -> join: a child next to a branch with a switch and a task after it.
        SubFlowInput childInput = new SubFlowInput(input.mod(), lane);
        Future<SubFlowResult> childLane = async(() -> child(SubFlow::run, childInput));
        Future<String> beside = async(() -> {
            String picked;
            String side = childInput.oddEven();
            switch (side) {
                case "1" -> picked = tasks.step("beside-odd");
                default -> picked = tasks.step("beside-even");
            }
            return tasks.step(picked + "-then");
        });
        join(childLane, beside);
        composed.add(beside.resultNow());

        // if -> fork: a lane started inside an arm, and joined after the if.
        Future<String> fromArm;
        if (lane.equals("1")) {
            fromArm = async(() -> tasks.step("case-lane-odd"));
        } else {
            fromArm = async(() -> tasks.step("case-lane-even"));
        }
        join(fromArm); composed.add(fromArm.resultNow()); // waits here, as get() would

        // fork -> if -> fork: a lane starts another inside an if and does not join it.
        // Joining the outer lane still waits for the inner one, and its slow task.
        Future<String> outerLane = async(() -> {
            boolean startInner = input.mod() >= 0;
            if (startInner) {
                async(() -> tasks.slowStep("inner-lane"));
            } else {
                notes.add("not taken");
            }
            return tasks.step("after-case");
        });
        join(outerLane);
        composed.add(task("step").ref("after_outer_join").input("label", outerLane.resultNow()).as(String.class));

        // loop -> if -> fork -> (sub workflow, polling loop) -> join: everything at once.
        for (int depth = 1; depth <= 2; depth++) {
            String result;
            if (depth == 1) {
                Future<SubFlowResult> deepChild = async(() -> child(SubFlow::run, childInput));
                Future<JobStatus> polled = async(() -> {
                    JobStatus deep = tasks.checkStatus(runId + "-deep");
                    while (!deep.done()) {
                        sleep(Duration.ofSeconds(1));
                        deep = tasks.checkStatus(runId + "-deep");
                    }
                    return deep;
                });
                join(deepChild, polled);
                result = polled.resultNow().done() ? "deep-done" : "deep-not-done";
            } else {
                List<String> items = new ArrayList<>();
                for (String item : List.of("p", "q")) {
                    items.add(tasks.labelItem(item));
                }
                result = tasks.step("deep-" + items.size());
            }
            composed.add(result);
        }

        // for -> for -> if: nested Java loops, code: the calls of every pass, in order.
        for (int outer = 1; outer <= 2; outer++) {
            String prefix = "o" + outer;
            for (int inner = 1; inner <= 2; inner++) {
                if (inner == 1) {
                    composed.add(tasks.step(prefix + "-first"));
                } else {
                    composed.add(tasks.step(prefix + "-second"));
                }
            }
        }

        // ---------------------------------------------------------------- section 5: Conductor's own constructs
        // The same ideas as plain Java above, as calls: a name you choose, or a loop the server runs.
        stage = "constructs";
        List<String> constructs = new ArrayList<>();

        // switchOn: a switch named by the code, here yielding a value. Its taken case runs as written;
        // only the previews of the others come from reading the code.
        String tier = switchOn("tier", input.mod() > 3 ? "high" : "low")
                .when("high", () -> tasks.step("tier-high"))
                .when("low", () -> tasks.step("tier-low"))
                .otherwise(() -> tasks.step("tier-other"))
                .get();
        constructs.add(tier);

        // a switch expression: each arm yields what its task returned (switch_lane, or switch_lane_2
        // on the even path, where section 4 already has a switch_lane)
        String size = switch (lane) {
            case "1" -> tasks.step("size-odd");
            default -> tasks.step("size-even");
        };
        constructs.add(size);

        // doWhile: a loop the code runs, named label_rounds in the diagram; the body runs at least once
        List<String> rounds = new ArrayList<>();
        doWhile("label_rounds", () -> rounds.add(tasks.labelItem("round-" + (rounds.size() + 1))), () -> rounds.size() < 2);
        constructs.addAll(rounds);

        // forEach: the server runs label_item once per item (a DO_WHILE); the code wakes once
        constructs.addAll(forEach("server_labels", List.of("s1", "s2"), tasks::labelItem));

        // repeatUntil: the server polls check_status until it reports done, waiting between checks
        JobStatus repeated = repeatUntil(() -> tasks.checkStatus(runId + "-repeat"), JobStatus::done,
                Backoff.every(Duration.ofSeconds(1)).attempts(10));
        constructs.add(repeated.done() ? "repeat-done" : "repeat-not-done");

        // fanOut named after its call site (fanout), one lane per item
        constructs.addAll(fanOut(List.of("f1", "f2"), item -> tasks.labelItem(item)));

        // a child by name: any registered workflow, written in code or JSON (start_sub_flow_1_2)
        startWorkflow("sub_flow_1", 1, Map.of("mod", input.mod(), "oddEven", lane));

        // random() and workflowId(): recorded like now(), the same on every re-run
        double roll = random();
        constructs.add(roll >= 0 && roll < 1 ? "rolled" : "bad roll");
        constructs.add(workflowId().isEmpty() ? "no id" : "has id");

        stage = "done";
        return new KitchenSinkResult(
                runId,
                oddEven.oddEven(),
                summary.count(),
                statuses,
                workflowIds,
                receipt != null,
                approval.map(Approval::approver).orElse(null),
                callback.map(Callback::payload).orElse(null),
                status.done() ? note : note + " (job did not finish)",
                cancelled,
                labels,
                tools.size(),
                weather.text(),
                reply.text(),
                composed,
                constructs);
    }
}
