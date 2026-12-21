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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.client.http.WorkflowClient;

import kitchensink.KitchenSinkModel.Approval;
import kitchensink.KitchenSinkModel.Callback;
import kitchensink.KitchenSinkModel.CancelRequest;
import kitchensink.KitchenSinkModel.KitchenSinkInput;
import kitchensink.KitchenSinkModel.KitchenSinkResult;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Hosts the workers and drives three executions end to end against a running server, playing the
 * outside world too: a finance user answering the human task and a carrier posting the callback.
 *
 * <pre>
 *   odd path   (oddEven "1"): two async lanes, each a task then a child workflow, joined
 *   even path  (oddEven "0"): a task plans a fan-out, one lane per planned task
 *   failure    (mod 11):      the charge fails terminally, the code catches TaskFailure
 * </pre>
 *
 * ConductorClient.fromEnvironment() reads CONDUCTOR_SERVER_URL and CONDUCTOR_AUTH_*, falling back
 * to the local server at http://localhost:8080/api. Set KITCHENSINK_EXPORT to a file path to save the odd-path
 * execution, which KitchenSinkTest replays.
 */
public class Main {

    private static final List<String> failures = new CopyOnWriteArrayList<>();

    /** The path a check belongs to, when the paths run at once. */
    private static final ThreadLocal<String> PATH = ThreadLocal.withInitial(() -> "");

    public static void main(String[] args) throws Exception {
        // The client is this program's to shut down; Conductor uses it and leaves it open.
        ConductorClient client = ConductorClient.fromEnvironment();
        Conductor conductor = Conductor.of(client);

        // KITCHENSINK_HOST=false drives the executions without hosting the workers, so a separate
        // kitchensink.Worker process can be killed and restarted mid-run (see chaos.sh).
        if (!"false".equals(System.getenv("KITCHENSINK_HOST"))) {
            Worker.host(conductor);
        }

        // MCP server and A2A agent: stubs/ai_stub.py by default
        List<String> failed = runAll(conductor, System.getenv().getOrDefault("KITCHENSINK_AI_URL", "http://localhost:8765"), false);

        conductor.close();
        client.shutdown();
        System.out.println();
        if (failed.isEmpty()) {
            System.out.println("KITCHENSINK PASSED: all checks passed for all three executions");
            System.exit(0);
        }
        System.out.println("KITCHENSINK FAILED: " + failed);
        System.exit(1);
    }

    /**
     * Runs the three executions, odd, even and failing, and checks each; returns the checks that
     * failed, none when all passed. {@code ai} is the stub's URL as the server reaches it.
     * {@code fast}, for a test, runs the three at once, each check named after its path, with quick
     * timers: run in turn, each takes over two minutes of real timers, which the chaos runs time
     * their faults against.
     */
    static List<String> runAll(Conductor conductor, String ai, boolean fast) throws Exception {
        failures.clear();
        String stamp = String.valueOf(System.currentTimeMillis());
        String mcp = ai + "/mcp";
        String agentCard = ai + "/.well-known/agent-card.json";
        List<Callable<Void>> paths = List.of(
                () -> {
                    KitchenSinkResult odd = runOrReport(conductor, new KitchenSinkInput(5, "1", "task_5", mcp, agentCard, fast), "odd-" + stamp, true);
                    if (odd != null) {
                        check("odd: switch took case 1", "1".equals(odd.oddEven()));
                        check("odd: charged", odd.charged());
                    }
                    return null;
                },
                () -> {
                    KitchenSinkResult even = runOrReport(conductor, new KitchenSinkInput(5, "0", "task_5", mcp, agentCard, fast), "even-" + stamp, false);
                    if (even != null) {
                        check("even: switch took case 0", "0".equals(even.oddEven()));
                    }
                    return null;
                },
                () -> {
                    KitchenSinkResult failed = runOrReport(conductor, new KitchenSinkInput(11, "1", "task_5", mcp, agentCard, fast), "fail-" + stamp, false);
                    if (failed != null) {
                        check("failure: charge over the limit is not charged", !failed.charged());
                    }
                    return null;
                });
        if (!fast) {
            for (Callable<Void> path : paths) {
                path.call();
            }
            return List.copyOf(failures);
        }
        ExecutorService pool = Executors.newFixedThreadPool(paths.size());
        try {
            List<String> names = List.of("odd", "even", "failure");
            List<Future<Void>> running = new ArrayList<>();
            for (int i = 0; i < paths.size(); i++) {
                String name = names.get(i);
                Callable<Void> path = paths.get(i);
                running.add(pool.submit(() -> {
                    PATH.set(name + " path: ");
                    return path.call();
                }));
            }
            for (Future<Void> path : running) {
                try {
                    path.get();
                } catch (ExecutionException e) {
                    throw e.getCause() instanceof Exception cause ? cause : e;
                }
            }
        } finally {
            pool.shutdownNow();
        }
        return List.copyOf(failures);
    }

    /**
     * Runs one execution. With {@code KITCHENSINK_KEEP_GOING} (the chaos run, which injects task
     * failures) an execution that fails is reported and the next one runs; its checks are skipped.
     */
    private static KitchenSinkResult runOrReport(Conductor conductor, KitchenSinkInput input, String key, boolean export)
            throws Exception {
        if (System.getenv("KITCHENSINK_KEEP_GOING") == null) {
            return runOne(conductor, input, key, export);
        }
        try {
            return runOne(conductor, input, key, export);
        } catch (RuntimeException e) {
            System.out.println("ENDED " + e.getClass().getSimpleName() + ": " + e.getMessage());
            return null;
        }
    }

    private static KitchenSinkResult runOne(Conductor conductor, KitchenSinkInput input, String key, boolean export) throws Exception {
        System.out.println();
        System.out.println("=== kitchensink " + input);

        // Typed start with an idempotency key. The check that a second start with the key returns
        // the same run is off for now: the server does not support idempotency keys yet, so the
        // second start would create another execution that nothing drives to its end.
        WorkflowHandle<KitchenSinkResult> run =
                conductor.newExecution(KitchenSinkWorkflow::kitchenSink).idempotencyKey("kitchensink-" + key).correlationId(key).priority(5).start(input);
        System.out.println("started " + run.workflowId());

        // Handlers by method reference: an update with a reply, a query, a signal.
        int noteCount = run.update(KitchenSinkWorkflow::addNote, "first note");
        String summary = run.query(KitchenSinkWorkflow::summary);
        run.signal(KitchenSinkWorkflow::cancel, new CancelRequest("demo"));
        System.out.println("update -> " + noteCount + " notes; query -> " + summary);
        check("update returns the handler's value", noteCount >= 1);
        check("query reads the variables", summary != null && summary.contains("notes"));

        // The outside world: a person answers the human task, a carrier posts the callback.
        takeTime(conductor, run.workflowId(), "approval");
        run.completeTask("approval", new Approval("finance-bot", true), Duration.ofMinutes(10));
        System.out.println("answered the approval");
        takeTime(conductor, run.workflowId(), "callback");
        run.completeTask("callback", new Callback("delivered"), Duration.ofMinutes(10));
        System.out.println("posted the callback");

        KitchenSinkResult result = run.result(Duration.ofMinutes(10));
        System.out.println("result: " + result);
        Map<String, Object> variables = new WorkflowClient(conductor.client()).getWorkflow(run.workflowId(), false).getVariables();
        System.out.println("variables: " + variables);

        check("run id recorded once", result.runId() != null && result.runId().startsWith("ks-"));
        check("cancel signal observed by the code", result.cancelled());
        check("approval answered", "finance-bot".equals(result.approvedBy()));
        check("callback received", "delivered".equals(result.callbackPayload()));
        check("the polling loop finished", result.note() != null && !result.note().endsWith("(job did not finish)"));
        check("stage variable is done", "done".equals(variables.get("stage")));
        check("a loop over items labelled each, in order", List.of("LABEL[box-1]", "LABEL[box-2]", "LABEL[box-3]").equals(result.labels()));
        check("MCP server listed its tools", result.toolCount() == 2);
        check("MCP tool call returned its text", result.weather() != null && result.weather().contains("Seattle"));
        check("agent replied over A2A", result.agentReply() != null && result.agentReply().contains("reviewed"));
        check("start priority applied", Integer.valueOf(5).equals(field(conductor, run.workflowId(), "priority")));
        check("the SWITCH task recorded case " + input.oddEven() + " as taken",
                input.oddEven().equals(caseTaken(conductor, run.workflowId(), "switch_oddEven")));
        List<String> composed = new ArrayList<>(List.of(
                "1".equals(input.oddEven()) ? "odd-big" : "even-only", "while-odd", "while-even",
                "r1-first", "r1-right", "r2-later", "r2-right",
                "LABEL[x]", "LABEL[y]", "code-loop-2",
                "1".equals(input.oddEven()) ? "beside-odd-then" : "beside-even-then",
                "1".equals(input.oddEven()) ? "case-lane-odd" : "case-lane-even",
                "after-case", "deep-done", "deep-2",
                "o1-first", "o1-second", "o2-first", "o2-second"));
        check("composed constructs returned their results, in order: " + result.composed(), composed.equals(result.composed()));
        // a plain if, switch or loop is code (02-protocol.md §9): only switchOn makes a SWITCH, and only
        // doWhile (or a forEach whose body is code) tags its calls with a loop
        check("switchOn: switch_oddEven took the case of task_2's oddEven",
                input.oddEven().equals(caseTaken(conductor, run.workflowId(), "switch_oddEven")));
        check("composition: the only SWITCHes are the switchOns, switch_oddEven and tier: " + switches(conductor, run.workflowId()),
                List.of("switch_oddEven", "tier").equals(switches(conductor, run.workflowId())));
        check("composition: the only loop tags are the doWhile's, label_rounds: " + loopTags(conductor, run.workflowId()),
                Set.of("label_rounds").equals(loopTags(conductor, run.workflowId())));
        check("composition: a join waits for a lane started inside a switch case",
                startOf(conductor, run.workflowId(), "after_outer_join") >= endOf(conductor, run.workflowId(), "slow_step"));
        List<String> constructs = List.of(input.mod() > 3 ? "tier-high" : "tier-low",
                "1".equals(input.oddEven()) ? "size-odd" : "size-even", "LABEL[round-1]", "LABEL[round-2]",
                "LABEL[s1]", "LABEL[s2]", "repeat-done", "LABEL[f1]", "LABEL[f2]", "rolled", "has id");
        check("Conductor's constructs returned their results, in order: " + result.constructs(), constructs.equals(result.constructs()));
        check("constructs: switchOn is a SWITCH with the name given",
                (input.mod() > 3 ? "high" : "low").equals(caseTaken(conductor, run.workflowId(), "tier")));
        check("constructs: doWhile tags both passes of its body with the loop's name",
                taggedWith(conductor, run.workflowId(), "label_rounds") == 2);
        check("constructs: forEach and repeatUntil are loops the server runs",
                "DO_WHILE".equals(taskNamed(conductor, run.workflowId(), "server_labels").get("taskType"))
                        && "DO_WHILE".equals(taskNamed(conductor, run.workflowId(), "poll").get("taskType")));
        long httpAttempts = attempts(conductor, run.workflowId(), "get_es_1");
        check("the HTTP call was retried three times before its failure reached the code (" + httpAttempts + " attempts)", httpAttempts == 4);

        if (export && System.getenv("KITCHENSINK_EXPORT") != null) {
            Map<String, Object> execution = conductor.client().execute(
                    ConductorClientRequest.builder()
                            .method(ConductorClientRequest.Method.GET)
                            .path("/workflow/" + run.workflowId())
                            .addQueryParam("includeTasks", true)
                            .build(),
                    new TypeReference<Map<String, Object>>() {}).getData();
            Path out = Path.of(System.getenv("KITCHENSINK_EXPORT"));
            Files.createDirectories(out.getParent());
            Files.writeString(out, new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(execution));
            System.out.println("exported execution to " + out);
        }
        return result;
    }

    /**
     * With {@code KITCHENSINK_ANSWER_DELAY_MS} (the failover bench), waits until the task is
     * waiting, then that long before answering it, as a person or another system would: the
     * execution sits on it long enough for its worker to fail meanwhile.
     */
    private static void takeTime(Conductor conductor, String workflowId, String ref) throws InterruptedException {
        long delay = Long.parseLong(System.getenv().getOrDefault("KITCHENSINK_ANSWER_DELAY_MS", "0"));
        if (delay <= 0) {
            return;
        }
        long deadline = System.currentTimeMillis() + Duration.ofMinutes(10).toMillis();
        while (!"IN_PROGRESS".equals(taskNamed(conductor, workflowId, ref).get("status"))
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(500);
        }
        Thread.sleep(delay);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> taskNamed(Conductor conductor, String workflowId, String ref) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        return ((List<Map<String, Object>>) wf.get("tasks")).stream()
                .filter(t -> ref.equals(t.get("referenceTaskName"))).findFirst().orElse(Map.of());
    }

    /** The SWITCH tasks that ran, by reference name, in the order they ran. */
    @SuppressWarnings("unchecked")
    private static List<String> switches(Conductor conductor, String workflowId) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        return ((List<Map<String, Object>>) wf.get("tasks")).stream()
                .filter(t -> "SWITCH".equals(t.get("taskType")))
                .map(t -> String.valueOf(t.get("referenceTaskName")))
                .toList();
    }

    /** Every loop any task that ran is tagged with. */
    @SuppressWarnings("unchecked")
    private static Set<String> loopTags(Conductor conductor, String workflowId) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        Set<String> out = new java.util.TreeSet<>();
        for (Map<String, Object> t : (List<Map<String, Object>>) wf.get("tasks")) {
            if (t.get("workflowTask") instanceof Map<?, ?> e && e.get("metadata") instanceof Map<?, ?> m
                    && m.get("loops") instanceof List<?> loops) {
                loops.forEach(l -> out.add(String.valueOf(l)));
            }
        }
        return out;
    }

    /** How many tasks are tagged with the given loop. */
    @SuppressWarnings("unchecked")
    private static long taggedWith(Conductor conductor, String workflowId, String loop) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        return ((List<Map<String, Object>>) wf.get("tasks")).stream()
                .map(t -> (Map<String, Object>) t.get("workflowTask"))
                .filter(e -> e != null && e.get("metadata") instanceof Map<?, ?> m && m.get("loops") instanceof List<?> loops
                        && loops.contains(loop))
                .count();
    }

    private static long startOf(Conductor conductor, String workflowId, String ref) {
        return ((Number) taskNamed(conductor, workflowId, ref).getOrDefault("scheduledTime", -1)).longValue();
    }

    private static long endOf(Conductor conductor, String workflowId, String ref) {
        return ((Number) taskNamed(conductor, workflowId, ref).getOrDefault("endTime", Long.MAX_VALUE)).longValue();
    }

    private static Object field(Conductor conductor, String workflowId, String name) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", false).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        return wf.get(name);
    }

    @SuppressWarnings("unchecked")
    private static long attempts(Conductor conductor, String workflowId, String ref) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        return ((List<Map<String, Object>>) wf.get("tasks")).stream().filter(t -> ref.equals(t.get("referenceTaskName"))).count();
    }

    /** The case a SWITCH task took ({@code selectedCase}), or null when it has not run. */
    @SuppressWarnings("unchecked")
    private static String caseTaken(Conductor conductor, String workflowId, String ref) {
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + workflowId)
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        for (Map<String, Object> t : (List<Map<String, Object>>) wf.get("tasks")) {
            if (ref.equals(t.get("referenceTaskName")) && t.get("outputData") instanceof Map<?, ?> out
                    && out.get("selectedCase") != null) {
                return String.valueOf(out.get("selectedCase"));
            }
        }
        return null;
    }

    private static void check(String what, boolean ok) {
        String named = PATH.get() + what;
        System.out.println((ok ? "  PASS  " : "  FAIL  ") + named);
        if (!ok) {
            failures.add(named);
        }
    }
}
