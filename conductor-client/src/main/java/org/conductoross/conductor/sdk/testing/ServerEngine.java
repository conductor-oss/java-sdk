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
package org.conductoross.conductor.sdk.testing;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.internal.Json;

import com.netflix.conductor.sdk.workflow.executor.task.NonRetryableException;

/**
 * The native-workflow side of the in-memory server: executions, their grown definitions, their
 * tasks, and the continuation protocol (specs/native-workflows/02-protocol.md) as the Conductor
 * server implements it ({@code NativeContinuationService}, {@code NativeDriver}, {@code Join}).
 * Runs on the server's one engine thread only, so it takes no locks.
 */
final class ServerEngine {

    static final String MAIN = "main";
    static final String HANDLERS = "handlers";
    private static final String FAILED_STATUS = "conductor.failedStatus";
    private static final int MAX_BATCH = 100;
    private static final int HANDLER_BATCH = 10;
    private static final Pattern PIN_DOMAIN = Pattern.compile("[A-Za-z0-9_.-]{1,100}");
    private static final Pattern REF_EXPRESSION = Pattern.compile("^\\$\\{([A-Za-z0-9_]+)\\.output\\.([A-Za-z0-9_]+)}$");
    private static final Pattern REPEAT_CONDITION = Pattern.compile(
            "\\$\\.([A-Za-z0-9_]+)((?:\\['[^']+'])+) != true && \\$\\.([A-Za-z0-9_]+)\\['iteration'] < (\\d+)");
    private static final Pattern CONDITION_KEY = Pattern.compile("\\['([^']+)']");
    private static final Pattern BACKOFF = Pattern.compile(
            "Math\\.round\\(([0-9.]+) \\* Math\\.pow\\(([0-9.]+), i - 1\\)\\); return Math\\.max\\(1, Math\\.min\\(s, ([0-9.]+)\\)\\)");
    private static final Set<String> TERMINAL = Set.of(
            "COMPLETED", "COMPLETED_WITH_ERRORS", "SKIPPED", "FAILED", "FAILED_WITH_TERMINAL_ERROR", "TIMED_OUT", "CANCELED");
    private static final Set<String> SUCCESS = Set.of("COMPLETED", "COMPLETED_WITH_ERRORS", "SKIPPED");

    /** A refusal, answered with this HTTP status. */
    static final class HttpError extends RuntimeException {
        final int status;

        HttpError(int status, String message) {
            super(message);
            this.status = status;
        }
    }

    // ------------------------------------------------------------------ state

    static final class Marker {
        boolean leased;
        int retryCount;
        long endTime;
        boolean done;
        Map<String, Object> recorded = new LinkedHashMap<>();
        Map<String, Object> resumedWith = new LinkedHashMap<>();
        Integer n;
        String holder;
        List<String> members = new ArrayList<>();

        static Marker handlerRun(int n) {
            Marker m = new Marker();
            m.n = n;
            return m;
        }

        boolean applied() {
            return endTime > 0;
        }

        /** The marker of a task's next attempt: offered again, nothing applied. */
        Marker reset() {
            Marker m = new Marker();
            m.retryCount = retryCount + 1;
            m.n = n;
            return m;
        }

        Map<String, Object> json() {
            Map<String, Object> m = new LinkedHashMap<>();
            if (done) {
                m.put("done", true);
            }
            if (endTime > 0) {
                m.put("endTime", endTime);
            }
            if (holder != null) {
                m.put("holder", holder);
            }
            if (leased) {
                m.put("leased", true);
            }
            if (!members.isEmpty()) {
                m.put("members", new ArrayList<>(members));
            }
            if (n != null) {
                m.put("n", n);
            }
            if (!recorded.isEmpty()) {
                m.put("recorded", recorded);
            }
            if (!resumedWith.isEmpty()) {
                m.put("resumedWith", resumedWith);
            }
            if (retryCount > 0) {
                m.put("retryCount", retryCount);
            }
            return m;
        }
    }

    static final class Row {
        String taskId;
        String ref;
        String type;
        String name;
        int seq;
        int retryCount;
        int iteration;
        int pollCount;
        String retriedTaskId;
        boolean retried;
        String status = "SCHEDULED";
        Map<String, Object> input = new LinkedHashMap<>();
        Map<String, Object> output = new LinkedHashMap<>();
        String reason;
        Map<String, Object> entry;
        long scheduledTime;
        long startTime;
        long endTime;
        String workerId;
        String queue;
        String subWorkflowId;
        /** Bumped whenever the row changes state, so a timer set for an earlier state does nothing. */
        int version;

        boolean terminal() {
            return TERMINAL.contains(status);
        }

        boolean successful() {
            return SUCCESS.contains(status);
        }
    }

    static final class Run {
        String id;
        String name;
        int version;
        String status = "RUNNING";
        Map<String, Object> input;
        Map<String, Object> output = new LinkedHashMap<>();
        Map<String, Object> variables = new LinkedHashMap<>();
        String reason;
        String failedTaskId;
        String correlationId;
        String parentId;
        String parentTaskId;
        Map<String, String> taskToDomain = new HashMap<>();
        Map<String, Object> def;
        final List<Row> rows = new ArrayList<>();
        final Map<String, Row> latest = new HashMap<>();
        final Map<String, Marker> markers = new HashMap<>();
        Marker bootstrap;
        Marker handlers;
        Map<String, Object> replies = new LinkedHashMap<>();
        String pinnedTo;
        String stamp;
        final Deque<Map<String, Object>> messages = new ArrayDeque<>();
        final Map<Integer, List<Map<String, Object>>> claimed = new HashMap<>();
        long createTime;
        long endTime;
        int seq;

        boolean terminal() {
            return !"RUNNING".equals(status) && !paused();
        }

        boolean paused() {
            return "PAUSED".equals(status);
        }

        Row latest(String ref) {
            return latest.get(ref);
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> top() {
            return (List<Map<String, Object>>) def.get("tasks");
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> nativeMeta() {
            Object meta = def.get("metadata");
            Object n = meta instanceof Map<?, ?> m ? m.get("native") : null;
            return n instanceof Map<?, ?> nm ? (Map<String, Object>) nm : null;
        }

        String codeType() {
            return name + ".v" + version + ".code";
        }
    }

    // ------------------------------------------------------------------ engine

    private final InMemoryServer server;
    /**
     * Whether a release's {@code status: SKIPPED} ends a HUMAN or WAIT task SKIPPED. A server that
     * does not honour it completes every released task; this one does that too, unless a test sets this.
     */
    volatile boolean honoursReleaseStatus;
    private final DurableTestEnvironment env;
    final Map<String, Map<Integer, Map<String, Object>>> defs = new HashMap<>();
    final Map<String, Map<String, Object>> taskDefs = new LinkedHashMap<>();
    final Map<String, Run> runs = new LinkedHashMap<>();
    private final Map<String, Row> rowsById = new HashMap<>();
    private final Map<String, Run> runOfTask = new HashMap<>();
    private final Set<String> codeTypes = new HashSet<>();
    /** What the server could not do for a test (a missing stub, an unsupported step): for diagnostics. */
    final List<String> problems = new ArrayList<>();
    /** What happened to continuations, in server time: for tests of handover and fencing. */
    final List<Event> events = new ArrayList<>();

    /**
     * A continuation's message offered ({@code offer}: to {@code queue}, visible at {@code at}),
     * handed out ({@code lease}), applied, deferred, or refused as stale ({@code refused}).
     */
    record Event(long at, String kind, String workflowId, String messageId, String queue, String workerId) {}

    ServerEngine(InMemoryServer server, DurableTestEnvironment env) {
        this.server = server;
        this.env = env;
    }

    // ------------------------------------------------------------------ metadata

    @SuppressWarnings("unchecked")
    void putWorkflowDefs(Object body) {
        List<Object> list = body instanceof List<?> l ? (List<Object>) l : List.of(body);
        for (Object o : list) {
            Map<String, Object> def = copy((Map<String, Object>) o);
            String name = String.valueOf(def.get("name"));
            int version = def.get("version") instanceof Number v ? v.intValue() : 1;
            defs.computeIfAbsent(name, k -> new HashMap<>()).put(version, def);
            if (def.get("metadata") instanceof Map<?, ?> m && m.get("native") != null) {
                codeTypes.add(name + ".v" + version + ".code");
            }
        }
    }

    @SuppressWarnings("unchecked")
    void putTaskDefs(Object body) {
        List<Object> list = body instanceof List<?> l ? (List<Object>) l : List.of(body);
        for (Object o : list) {
            Map<String, Object> def = copy((Map<String, Object>) o);
            taskDefs.put(String.valueOf(def.get("name")), def);
        }
    }

    boolean isCodeType(String type) {
        return codeTypes.contains(type);
    }

    // ------------------------------------------------------------------ start

    @SuppressWarnings("unchecked")
    String start(Map<String, Object> request) {
        // as Conductor's start: the idempotency key is not used to find an execution
        Integer version = request.get("version") instanceof Number v ? v.intValue() : null;
        Run run = startRun(
                String.valueOf(request.get("name")),
                version,
                request.get("input") instanceof Map<?, ?> in ? copy((Map<String, Object>) in) : new LinkedHashMap<>(),
                (String) request.get("correlationId"),
                request.get("taskToDomain") instanceof Map<?, ?> d ? (Map<String, String>) d : Map.of(),
                null,
                null);
        return run.id;
    }

    private Run startRun(String name, Integer version, Map<String, Object> input, String correlationId,
                         Map<String, String> taskToDomain, String parentId, String parentTaskId) {
        Map<Integer, Map<String, Object>> versions = defs.get(name);
        if (versions == null || versions.isEmpty()) {
            throw new HttpError(404, "no workflow named " + name + " is registered with the in-memory server;"
                    + " list its class with env.workflows(...)");
        }
        int v = version != null ? version : versions.keySet().stream().max(Integer::compare).orElseThrow();
        Map<String, Object> registered = versions.get(v);
        if (registered == null) {
            throw new HttpError(404, "no version " + v + " of workflow " + name);
        }
        Run run = new Run();
        run.id = UUID.randomUUID().toString();
        run.name = name;
        run.version = v;
        run.input = input;
        run.correlationId = correlationId;
        run.taskToDomain = new HashMap<>(taskToDomain);
        run.parentId = parentId;
        run.parentTaskId = parentTaskId;
        run.def = copy(registered);
        run.createTime = server.now();
        Map<String, Object> nat = run.nativeMeta();
        if (nat == null) {
            throw new HttpError(400, "the in-memory server runs native workflows only, and " + name + " is not one");
        }
        run.def.put("tasks", new ArrayList<>()); // an execution holds only what its code calls
        run.bootstrap = new Marker();
        if (Boolean.TRUE.equals(nat.get("handlers"))) {
            run.handlers = Marker.handlerRun(1);
        }
        runs.put(run.id, run);
        decide(run);
        return run;
    }

    // ------------------------------------------------------------------ decide

    /** Schedules what can run, ends what is ready, completes the run, and offers the slot. */
    void decide(Run run) {
        if (run.terminal() || run.paused()) {
            return; // the decide of a resume goes on from here
        }
        for (int pass = 0; pass < 10_000; pass++) {
            if (!walk(run, run.top(), "") || run.terminal()) {
                break;
            }
        }
        if (run.terminal()) {
            return;
        }
        addMarkers(run);
        if (isComplete(run)) {
            endRun(run, "COMPLETED", null, null);
            return;
        }
        repairAndWake(run);
    }

    /**
     * Schedules the entries of a list one after another: each once the one before it has ended.
     * Fork branches run side by side, a switch runs its chosen case, a loop its body. Returns
     * whether anything changed.
     */
    private boolean walk(Run run, List<Map<String, Object>> list, String suffix) {
        boolean changed = false;
        for (Map<String, Object> e : list) {
            if (isPreview(e)) {
                continue;
            }
            String type = type(e);
            String ref = ref(e) + suffix;
            Row row = run.latest(ref);
            if (row == null) {
                if ("TERMINATE".equals(type)) {
                    return changed; // where the code threw: never scheduled
                }
                row = schedule(run, e, ref, suffix);
                changed = true;
                if (run.terminal()) {
                    return true;
                }
            }
            switch (type) {
                case "FORK_JOIN" -> {
                    for (List<Map<String, Object>> branch : forkTasks(e)) {
                        changed |= walk(run, branch, suffix);
                    }
                }
                case "SWITCH" -> {
                    List<Map<String, Object>> taken = takenCase(e);
                    changed |= walk(run, taken, suffix);
                    if (!listDone(run, taken, suffix)) {
                        return changed;
                    }
                }
                case "JOIN" -> {
                    if (!row.terminal()) {
                        if (!joinReady(run, row)) {
                            return changed;
                        }
                        end(run, row, "COMPLETED", new LinkedHashMap<>(), null);
                        changed = true;
                    }
                }
                case "DO_WHILE" -> {
                    if (!row.terminal()) {
                        changed |= loop(run, row, e, suffix);
                        if (!row.terminal()) {
                            return changed;
                        }
                    }
                }
                default -> {
                    if (!row.terminal()) {
                        return changed;
                    }
                }
            }
        }
        return changed;
    }

    /** Whether every entry of a list ran to its end (a switch: its chosen case too). */
    private boolean listDone(Run run, List<Map<String, Object>> list, String suffix) {
        for (Map<String, Object> e : list) {
            if (isPreview(e)) {
                continue;
            }
            Row row = run.latest(ref(e) + suffix);
            if (row == null || !row.terminal()) {
                return false;
            }
            if ("SWITCH".equals(type(e)) && !listDone(run, takenCase(e), suffix)) {
                return false;
            }
        }
        return true;
    }

    private Row schedule(Run run, Map<String, Object> e, String ref, String suffix) {
        Row row = new Row();
        row.taskId = UUID.randomUUID().toString();
        row.ref = ref;
        row.entry = e;
        row.name = name(e);
        row.type = "SIMPLE".equals(type(e)) ? row.name : type(e);
        row.seq = ++run.seq;
        row.iteration = iterationOf(suffix);
        row.scheduledTime = server.now();
        row.input = resolve(run, inputParameters(e), suffix);
        add(run, row);
        dispatch(run, row, suffix);
        return row;
    }

    private void add(Run run, Row row) {
        run.rows.add(row);
        run.latest.put(row.ref, row);
        rowsById.put(row.taskId, row);
        runOfTask.put(row.taskId, run);
    }

    /** Starts a task: to its worker's queue, or run here for a server step or a stubbed task. */
    @SuppressWarnings("unchecked")
    private void dispatch(Run run, Row row, String suffix) {
        Map<String, Object> e = row.entry;
        switch (type(e)) {
            case "SIMPLE" -> {
                DurableTestEnvironment.TaskStub stub = stubFor(row);
                if (stub != null) {
                    start(row);
                    try {
                        stub.requireAnswer();
                        end(run, row, "COMPLETED", Json.encodeOutput(stub.answer(new LinkedHashMap<>(row.input))), null);
                    } catch (NonRetryableException ex) {
                        end(run, row, "FAILED_WITH_TERMINAL_ERROR", null, messageOf(ex));
                    } catch (DurableTestEnvironment.SetupError ex) {
                        problems.add(ex.getMessage());
                        end(run, row, "FAILED_WITH_TERMINAL_ERROR", null, ex.getMessage());
                    } catch (RuntimeException ex) {
                        end(run, row, "FAILED", null, messageOf(ex));
                    }
                } else {
                    String domain = run.taskToDomain.getOrDefault(row.name, run.taskToDomain.get("*"));
                    row.queue = domain == null ? row.name : domain + ":" + row.name;
                    server.push(row.queue, row.taskId, 0);
                }
            }
            case "WAIT" -> {
                start(row);
                DurableTestEnvironment.Answer a = answer("external:", row);
                if (a != null && !a.timeout && a.value != null) {
                    end(run, row, "COMPLETED", Json.encodeOutput(a.value), null);
                    return;
                }
                Long due = waitDue(row.input);
                if (due != null) {
                    int version = row.version;
                    server.at(due, () -> {
                        if (row.version == version && !row.terminal() && !run.terminal()) {
                            end(run, row, "COMPLETED", new LinkedHashMap<>(), null);
                            decide(run);
                        }
                    });
                }
            }
            case "HUMAN" -> {
                start(row);
                DurableTestEnvironment.Answer a = answer("human:", row);
                if (a != null && !a.timeout) {
                    end(run, row, "COMPLETED", Json.encodeOutput(a.value), null);
                    return;
                }
                Object def = e.get("taskDefinition");
                if (def instanceof Map<?, ?> d && d.get("timeoutSeconds") instanceof Number t && t.longValue() > 0) {
                    int version = row.version;
                    server.at(server.now() + t.longValue() * 1000, () -> {
                        if (row.version == version && !row.terminal() && !run.terminal()) {
                            end(run, row, "TIMED_OUT", null, "Task timed out after " + t + " seconds");
                            decide(run);
                        }
                    });
                }
            }
            case "HTTP" -> {
                start(row);
                DurableTestEnvironment.Answer a = answer("http:", row);
                if (a == null || a.failure != null) {
                    end(run, row, "FAILED", null, a == null ? missing("http stub", "env.http(\"" + row.name + "\")", row) : a.failure);
                } else {
                    Map<String, Object> response = new LinkedHashMap<>();
                    response.put("body", Waits.parse(String.valueOf(a.value)));
                    response.put("statusCode", 200);
                    response.put("headers", Map.of());
                    response.put("reasonPhrase", "OK");
                    end(run, row, "COMPLETED", new LinkedHashMap<>(Map.of("response", response)), null);
                }
            }
            case "LLM_CHAT_COMPLETE" -> {
                start(row);
                DurableTestEnvironment.Answer a = answer("llm:", row);
                if (a == null || a.failure != null) {
                    end(run, row, "FAILED", null, a == null ? missing("llm stub", "env.llm(\"" + row.name + "\")", row) : a.failure);
                } else {
                    end(run, row, "COMPLETED", DurableTestEnvironment.llmOutput(a.value, row.input), null);
                }
            }
            case "LLM_INDEX_TEXT" -> {
                start(row);
                end(run, row, "COMPLETED", new LinkedHashMap<>(), null); // embedded and stored
            }
            case "LLM_SEARCH_INDEX" -> {
                start(row);
                DurableTestEnvironment.Answer a = answer("search:", row);
                if (a == null || a.failure != null) {
                    end(run, row, "FAILED", null, a == null ? missing("search stub", "env.search(\"" + row.name + "\")", row) : a.failure);
                } else {
                    end(run, row, "COMPLETED", new LinkedHashMap<>(Map.of("result", Json.plain(a.value))), null);
                }
            }
            case "LIST_MCP_TOOLS", "CALL_MCP_TOOL", "AGENT" -> {
                start(row);
                String kind = "AGENT".equals(type(e)) ? "agent:" : "mcp:";
                DurableTestEnvironment.Answer a = answer(kind, row);
                if (a == null || a.failure != null) {
                    end(run, row, "FAILED", null, a == null
                            ? missing(kind.replace(":", "") + " stub", "env." + kind.replace(":", "") + "(\"" + row.name + "\")", row)
                            : a.failure);
                } else if ("LIST_MCP_TOOLS".equals(type(e))) {
                    end(run, row, "COMPLETED", new LinkedHashMap<>(Map.of("tools", Json.plain(a.value))), null);
                } else {
                    end(run, row, "COMPLETED", Json.encodeOutput(a.value), null);
                }
            }
            case "EVENT", "FORK_JOIN" -> end(run, row, "COMPLETED", new LinkedHashMap<>(), null);
            case "SWITCH" -> {
                Object value = row.input.get("switchCaseValue");
                Map<String, Object> out = new LinkedHashMap<>();
                out.put("selectedCase", value);
                out.put("evaluationResult", List.of(String.valueOf(value)));
                end(run, row, "COMPLETED", out, null);
            }
            case "JOIN" -> {
                start(row);
                if (meta(e).get("detached") != null && Boolean.TRUE.equals(meta(e).get("detached"))) {
                    end(run, row, "COMPLETED", new LinkedHashMap<>(), null); // lanes nothing waits for yet
                }
            }
            case "DO_WHILE" -> {
                start(row);
                row.iteration = 1;
                row.output.put("iteration", 1);
                if (row.input.get("_items") instanceof List<?> items && !items.isEmpty()) {
                    row.output.put("loopItem", items.get(0));
                }
            }
            case "INLINE" -> {
                Matcher m = BACKOFF.matcher(String.valueOf(row.input.get("expression")));
                if (!m.find()) {
                    end(run, row, "FAILED", null, unsupported("an INLINE expression", row));
                    return;
                }
                int i = row.input.get("iteration") instanceof Number n ? Math.max(1, n.intValue()) : 1;
                long s = Math.round(Double.parseDouble(m.group(1)) * Math.pow(Double.parseDouble(m.group(2)), i - 1));
                long seconds = Math.max(1, Math.min(s, (long) Double.parseDouble(m.group(3))));
                end(run, row, "COMPLETED", new LinkedHashMap<>(Map.of("result", seconds + "s")), null);
            }
            case "START_WORKFLOW" -> {
                Map<String, Object> sw = row.input.get("startWorkflow") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m : Map.of();
                try {
                    Run started = startRun(String.valueOf(sw.get("name")),
                            sw.get("version") instanceof Number v ? v.intValue() : null,
                            sw.get("input") instanceof Map<?, ?> in ? copy((Map<String, Object>) in) : new LinkedHashMap<>(),
                            (String) sw.get("correlationId"), run.taskToDomain, null, null);
                    end(run, row, "COMPLETED", new LinkedHashMap<>(Map.of("workflowId", started.id)), null);
                } catch (HttpError ex) {
                    end(run, row, "FAILED", null, ex.getMessage());
                }
            }
            case "SUB_WORKFLOW" -> {
                start(row);
                Map<String, Object> param = e.get("subWorkflowParam") instanceof Map<?, ?> m
                        ? (Map<String, Object>) m : Map.of();
                DurableTestEnvironment.Answer stub = answer("child:", row);
                if (stub != null) {
                    // a child that is not a workflow of this environment, answered as given
                    end(run, row, stub.failure != null ? "FAILED" : "COMPLETED",
                            stub.failure != null ? null : Json.encodeOutput(stub.value), stub.failure);
                    break;
                }
                if (param.get("workflowDefinition") != null) {
                    end(run, row, "FAILED", null, missing("child stub", "env.child(\"" + row.name + "\")", row));
                    break;
                }
                try {
                    Run child = startRun(String.valueOf(param.get("name")),
                            param.get("version") instanceof Number v ? v.intValue() : null,
                            copy(row.input), run.correlationId, run.taskToDomain, run.id, row.taskId);
                    row.subWorkflowId = child.id;
                    row.output.put("subWorkflowId", child.id);
                    if (child.terminal()) {
                        childEnded(child);
                    }
                } catch (HttpError ex) {
                    end(run, row, "FAILED", null, ex.getMessage());
                }
            }
            default -> end(run, row, "FAILED", null, unsupported("task type " + type(e), row));
        }
    }

    private static void start(Row row) {
        row.status = "IN_PROGRESS";
        row.version++;
    }

    private String missing(String what, String how, Row row) {
        String message = "no " + what + " for " + row.ref + "; give one with " + how;
        problems.add(message);
        return message;
    }

    private String unsupported(String what, Row row) {
        String message = "the in-memory server does not run " + what + " (" + row.ref + ")";
        problems.add(message);
        return message;
    }

    /** The stub for a server step: given for its numbered reference name, else its name in the code. */
    private DurableTestEnvironment.Answer answer(String kind, Row row) {
        DurableTestEnvironment.Answer a = env.answers.get(kind + row.ref);
        return a != null ? a : env.answers.get(kind + row.name);
    }

    /** When a WAIT ends by itself: after its {@code duration}, or at its {@code until}; null when it never does. */
    private Long waitDue(Map<String, Object> input) {
        Duration duration = Waits.duration(input);
        if (duration != null) {
            return server.now() + duration.toMillis();
        }
        Instant until = Waits.until(input);
        return until == null ? null : until.toEpochMilli();
    }

    /**
     * Ends a task with a status, as a worker's result or a server step does: a failure with retries
     * left becomes a new attempt; an optional task that failed for good is completed with errors (its
     * real status kept in its output, as the native driver keeps it); a required one fails the run.
     */
    private void end(Run run, Row row, String status, Map<String, Object> output, String reason) {
        row.status = status;
        row.version++;
        if (output != null) {
            row.output.putAll(output);
        }
        row.reason = reason;
        row.endTime = server.now();
        if (row.startTime == 0) {
            row.startTime = row.endTime;
        }
        if (row.successful()) {
            return;
        }
        Map<String, Object> def = taskDefinition(row);
        int retries = def.get("retryCount") instanceof Number n ? n.intValue() : 0;
        boolean retryable = ("FAILED".equals(status) || "TIMED_OUT".equals(status)) && row.retryCount < retries;
        if (retryable) {
            retry(run, row, def);
            return;
        }
        if ("CANCELED".equals(status)) {
            return;
        }
        if (Boolean.TRUE.equals(row.entry.get("optional"))) {
            row.output.put(FAILED_STATUS, status);
            row.status = "COMPLETED_WITH_ERRORS";
            return;
        }
        failRun(run, "Task " + row.ref + " failed: " + reason, row);
    }

    private void retry(Run run, Row failed, Map<String, Object> def) {
        failed.retried = true;
        Row next = new Row();
        next.taskId = UUID.randomUUID().toString();
        next.ref = failed.ref;
        next.type = failed.type;
        next.name = failed.name;
        next.entry = failed.entry;
        next.iteration = failed.iteration;
        next.input = new LinkedHashMap<>(failed.input);
        next.retryCount = failed.retryCount + 1;
        next.retriedTaskId = failed.taskId;
        next.seq = ++run.seq;
        next.scheduledTime = server.now();
        add(run, next);
        long delay = retryDelayMillis(def, failed.retryCount);
        String suffix = suffixOf(failed);
        if ("SIMPLE".equals(type(next.entry)) && stubFor(next) == null) {
            String domain = run.taskToDomain.getOrDefault(next.name, run.taskToDomain.get("*"));
            next.queue = domain == null ? next.name : domain + ":" + next.name;
            server.push(next.queue, next.taskId, delay);
            return;
        }
        server.at(server.now() + delay, () -> {
            if (!run.terminal() && "SCHEDULED".equals(next.status)) {
                dispatch(run, next, suffix);
                decide(run);
            }
        });
    }

    private static long retryDelayMillis(Map<String, Object> def, int retryCount) {
        long delay = def.get("retryDelaySeconds") instanceof Number d ? d.longValue() : 1;
        String logic = String.valueOf(def.getOrDefault("retryLogic", "FIXED"));
        long seconds = switch (logic) {
            case "EXPONENTIAL_BACKOFF" -> delay * (long) Math.pow(2, retryCount);
            case "LINEAR_BACKOFF" -> delay * (def.get("backoffScaleFactor") instanceof Number f ? f.longValue() : 1) * (retryCount + 1);
            default -> delay;
        };
        return seconds * 1000;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> taskDefinition(Row row) {
        if (row.entry.get("taskDefinition") instanceof Map<?, ?> inline) {
            return (Map<String, Object>) inline;
        }
        if ("SIMPLE".equals(type(row.entry))) {
            Map<String, Object> registered = taskDefs.get(row.name);
            // a task with no definition gets the defaults registration gives one (02 §2)
            return registered != null ? registered : Map.of("retryCount", 3, "retryLogic", "FIXED", "retryDelaySeconds", 1);
        }
        return Map.of();
    }

    /** A loop's body, pass after pass, until its condition no longer holds. */
    private boolean loop(Run run, Row row, Map<String, Object> e, String suffix) {
        List<Map<String, Object>> body = loopOver(e);
        String passSuffix = suffix + "__" + row.iteration;
        boolean changed = walk(run, body, passSuffix);
        if (run.terminal() || !listDone(run, body, passSuffix)) {
            return changed;
        }
        Boolean again = loopAgain(run, row, e, passSuffix);
        if (again == null) {
            end(run, row, "FAILED", null, unsupported("the loop condition " + e.get("loopCondition"), row));
            return true;
        }
        if (again) {
            row.iteration++;
            row.output.put("iteration", row.iteration);
            if (row.input.get("_items") instanceof List<?> items) {
                row.output.put("loopItem", items.get(row.iteration - 1));
            }
            walk(run, body, suffix + "__" + row.iteration);
        } else {
            end(run, row, "COMPLETED", null, null);
        }
        return true;
    }

    /** The loop conditions the SDK writes: a forEach over its items, or a repeatUntil's check. */
    private Boolean loopAgain(Run run, Row loop, Map<String, Object> e, String passSuffix) {
        if (loop.input.get("_items") instanceof List<?> items) {
            return loop.iteration < items.size();
        }
        String condition = String.valueOf(e.get("loopCondition"));
        if ("false".equals(condition)) {
            return false;
        }
        Matcher m = REPEAT_CONDITION.matcher(condition.replace("(", "").replace(" || {})", ""));
        if (!m.find()) {
            return null;
        }
        Row check = run.latest(m.group(1) + passSuffix);
        Object done = check == null ? null : check.output;
        Matcher key = CONDITION_KEY.matcher(m.group(2));
        while (key.find()) {
            done = done instanceof Map<?, ?> map ? map.get(key.group(1)) : null;
        }
        return !Boolean.TRUE.equals(done) && loop.iteration < Integer.parseInt(m.group(4));
    }

    // ------------------------------------------------------------------ joins

    /** Whether a native JOIN can end: every lane it waits for has ended, its code included. */
    private boolean joinReady(Run run, Row join) {
        List<String> targets = joinTargets(run, join);
        return targets != null && lanesSettled(run, targets);
    }

    /** What the JOIN waits for, read now: the named lanes' ends, or those of the fork before it. */
    private List<String> joinTargets(Run run, Row join) {
        Set<String> targets = new LinkedHashSet<>();
        if (meta(join.entry).get("waitFor") instanceof List<?> lanes) {
            Set<Object> found = new HashSet<>();
            forEachEntry(run.top(), entry -> {
                if ("FORK_JOIN".equals(type(entry))) {
                    for (List<Map<String, Object>> branch : forkTasks(entry)) {
                        Object lane = branch.isEmpty() ? null : meta(branch.get(0)).get("lane");
                        if (lane != null && lanes.contains(lane)) {
                            found.add(lane);
                            addBranchTargets(run, branch, targets);
                        }
                    }
                }
            });
            return found.size() == lanes.size() ? new ArrayList<>(targets) : null;
        }
        Map<String, Object> fork = previous(run.top(), ref(join.entry));
        if (fork == null || !"FORK_JOIN".equals(type(fork))) {
            return List.of();
        }
        for (List<Map<String, Object>> branch : forkTasks(fork)) {
            addBranchTargets(run, branch, targets);
        }
        return new ArrayList<>(targets);
    }

    private void addBranchTargets(Run run, List<Map<String, Object>> branch, Set<String> targets) {
        if (branch.isEmpty()) {
            return;
        }
        for (Map<String, Object> e : branch) {
            addForksStartedBy(run, e, targets);
        }
        targets.add(lastRef(run, branch));
    }

    private void addForksStartedBy(Run run, Map<String, Object> e, Set<String> targets) {
        for (List<Map<String, Object>> inner : forkTasks(e)) {
            addBranchTargets(run, inner, targets);
        }
        for (Map<String, Object> inCase : chosenCase(run, e)) {
            addForksStartedBy(run, inCase, targets);
        }
    }

    private List<Map<String, Object>> chosenCase(Run run, Map<String, Object> e) {
        if (!"SWITCH".equals(type(e))) {
            return List.of();
        }
        Row taken = run.latest(ref(e));
        return taken == null || !taken.terminal() ? List.of() : takenCase(e);
    }

    private String lastRef(Run run, List<Map<String, Object>> list) {
        Map<String, Object> last = list.get(list.size() - 1);
        List<Map<String, Object>> inCase = chosenCase(run, last);
        return inCase.isEmpty() ? ref(last) : lastRef(run, inCase);
    }

    /** Each target ended, and the code of its lane has run after it and returned. */
    private boolean lanesSettled(Run run, List<String> targets) {
        for (String ref : targets) {
            Row row = run.latest(ref);
            if (row == null || !row.terminal()) {
                return false;
            }
            Marker marker = run.markers.get(row.taskId);
            if (marker == null ? awaited(row) : !(marker.applied() && marker.done)) {
                return false;
            }
        }
        return true;
    }

    // ------------------------------------------------------------------ continuations

    /** Gives every task the code waits on its marker: new, or the previous attempt's, reset. */
    private void addMarkers(Run run) {
        for (Row row : run.rows) {
            if (!awaited(row) || run.markers.containsKey(row.taskId)) {
                continue;
            }
            Marker before = row.retriedTaskId == null ? null : run.markers.get(row.retriedTaskId);
            run.markers.put(row.taskId, before != null ? before.reset() : new Marker());
        }
    }

    /**
     * The stub for a task, as the in-memory engine finds it: given for its numbered reference name
     * ({@code charge_eu_2}), else for the reference name in the code ({@code charge_eu}), else for
     * its name. A loop's pass ({@code __3}) is not part of either.
     */
    private DurableTestEnvironment.TaskStub stubFor(Row row) {
        String ref = row.ref;
        int pass = ref.indexOf("__");
        if (pass >= 0) {
            ref = ref.substring(0, pass);
        }
        return env.taskStub(ref, ref.replaceFirst("_\\d+$", ""), row.name);
    }

    /** Offers the execution's slot, as {@code NativeContinuationService.repairAndWake}. */
    private void repairAndWake(Run run) {
        List<Row> latest = new ArrayList<>(run.latest.values()); // the latest attempt of each task
        releaseOrphans(run, latest);
        String holder = holder(run, latest);
        if (holder != null) {
            server.push(run.codeType(), holder, 0); // repairs a lost message; idempotent
            return;
        }
        if (hasQueuedMessages(run)) {
            offer(run, run.handlers, run.id + "|" + HANDLERS, 0);
        } else if (run.bootstrap != null && !run.bootstrap.applied()) {
            offer(run, run.bootstrap, run.id + "|" + MAIN, 0);
        } else {
            List<Row> runnable = new ArrayList<>();
            for (Row row : latest) {
                if (runnable(run, row)) {
                    runnable.add(row);
                }
            }
            runnable.sort(Comparator.comparingLong((Row r) -> r.endTime).thenComparingInt(r -> r.seq));
            if (!runnable.isEmpty()) {
                Row first = runnable.get(0);
                Marker marker = run.markers.get(first.taskId);
                List<String> members = new ArrayList<>();
                for (Row member : runnable.subList(1, Math.min(runnable.size(), batchLimit(run)))) {
                    Marker m = run.markers.get(member.taskId);
                    m.leased = true;
                    m.holder = first.taskId;
                    members.add(member.taskId);
                }
                marker.members = members;
                offer(run, marker, first.taskId, 0);
            }
        }
    }

    private boolean runnable(Run run, Row row) {
        Marker marker = run.markers.get(row.taskId);
        return marker != null && !marker.applied() && !marker.leased && row.terminal();
    }

    private int batchLimit(Run run) {
        Object sdk = run.nativeMeta().get("batch");
        int limit = sdk instanceof Number n ? n.intValue() : 1;
        return Math.max(1, Math.min(limit, MAX_BATCH));
    }

    private static void releaseOrphans(Run run, List<Row> latest) {
        for (Row row : latest) {
            Marker member = run.markers.get(row.taskId);
            if (member == null || member.holder == null) {
                continue;
            }
            Marker holder = run.markers.get(member.holder);
            if (holder == null || !holder.leased || !holder.members.contains(row.taskId)) {
                member.leased = false;
                member.holder = null;
            }
        }
    }

    private static void releaseMembers(Run run, String holderId, Marker holder) {
        for (String id : holder.members) {
            Marker member = run.markers.get(id);
            if (member != null && holderId.equals(member.holder)) {
                member.leased = false;
                member.holder = null;
            }
        }
        holder.members = new ArrayList<>();
    }

    private static String holder(Run run, List<Row> latest) {
        for (Row row : latest) {
            Marker marker = run.markers.get(row.taskId);
            if (marker != null && marker.leased && marker.holder == null) {
                return row.taskId;
            }
        }
        if (run.bootstrap != null && run.bootstrap.leased) {
            return run.id + "|" + MAIN;
        }
        if (run.handlers != null && run.handlers.leased) {
            return run.id + "|" + HANDLERS;
        }
        return null;
    }

    private boolean hasQueuedMessages(Run run) {
        return run.handlers != null
                && (!run.messages.isEmpty() || !run.claimed.getOrDefault(run.handlers.n, List.of()).isEmpty());
    }

    /** Leases a marker (the slot) and pushes its message: to the pinned worker first, when one is pinned and polls. */
    private void offer(Run run, Marker marker, String messageId, long delayMillis) {
        marker.leased = true;
        String shared = run.codeType();
        String pinned = pinnedQueue(run);
        if (pinned == null || !server.polledLately(run.codeType(), run.pinnedTo)) {
            server.push(shared, messageId, delayMillis);
            events.add(new Event(server.now() + delayMillis, "offer", run.id, messageId, shared, null));
            return;
        }
        server.push(pinned, messageId, delayMillis);
        server.push(shared, messageId, delayMillis + server.pinTimeoutMillis());
        events.add(new Event(server.now() + delayMillis, "offer", run.id, messageId, pinned, null));
    }

    private static String pinnedQueue(Run run) {
        return run.pinnedTo == null ? null : run.pinnedTo + ":" + run.codeType();
    }

    private static long continuationTimeoutMillis(Run run) {
        Object seconds = run.nativeMeta().get("continuationTimeoutSeconds");
        return (seconds instanceof Number t ? t.longValue() : 30) * 1000L;
    }

    // ------------------------------------------------------------------ poll

    /**
     * Hands out what a popped message names: a continuation as {@code NativeContinuationService.lease}
     * does, or a worker's task. Null for a stale message, which is removed.
     */
    Map<String, Object> lease(String queue, String messageId, String type, String workerId) {
        if (isCodeType(type)) {
            return leaseContinuation(queue, messageId, workerId);
        }
        Row row = rowsById.get(messageId);
        Run run = runOfTask.get(messageId);
        if (row == null || run == null || run.terminal() || row.terminal()) {
            server.remove(queue, messageId);
            return null;
        }
        row.status = "IN_PROGRESS";
        row.version++;
        row.pollCount++;
        row.workerId = workerId;
        row.startTime = server.now();
        Map<String, Object> def = taskDefinition(row);
        long responseTimeout = def.get("responseTimeoutSeconds") instanceof Number t && t.longValue() > 0
                ? t.longValue() * 1000 : 3_600_000L;
        server.setUnackTimeout(queue, messageId, responseTimeout);
        return taskJson(run, row);
    }

    private Map<String, Object> leaseContinuation(String queue, String messageId, String workerId) {
        boolean synthetic = messageId.contains("|");
        Row row = synthetic ? null : rowsById.get(messageId);
        Run run = synthetic ? runs.get(messageId.substring(0, messageId.indexOf('|'))) : runOfTask.get(messageId);
        if (run == null || run.terminal()) {
            server.remove(queue, messageId);
            return null;
        }
        String lane = synthetic ? messageId.substring(messageId.indexOf('|') + 1) : null;
        Marker marker = synthetic ? (MAIN.equals(lane) ? run.bootstrap : run.handlers) : run.markers.get(messageId);
        String shared = run.codeType();
        String pinned = pinnedQueue(run);
        if (marker == null || !marker.leased || !(queue.equals(shared) || queue.equals(pinned))) {
            server.remove(queue, messageId); // not what was offered: a stale wake-up
            return null;
        }
        if (run.paused()) {
            server.remove(queue, messageId); // the marker keeps the slot, and the resume pushes it again
            return null;
        }
        long timeout = continuationTimeoutMillis(run);
        server.setUnackTimeout(queue, messageId, timeout);
        if (pinned != null && queue.equals(pinned)) {
            server.setUnackTimeout(shared, messageId, Math.min(timeout, server.pinTimeoutMillis()));
        } else if (pinned != null) {
            server.remove(pinned, messageId);
        }
        events.add(new Event(server.now(), "lease", run.id, messageId, queue, workerId));
        Map<String, Object> task = synthetic ? syntheticTask(run, marker, lane, messageId, workerId) : taskJson(run, row);
        Map<String, Object> handedOut = marker.json();
        handedOut.put("variables", copy(run.variables));
        if (run.stamp != null) {
            handedOut.put("stamp", run.stamp);
        }
        if (!marker.members.isEmpty()) {
            handedOut.put("batch", membersHandedOut(run, marker));
        }
        task.put("continuation", handedOut);
        return task;
    }

    private List<Map<String, Object>> membersHandedOut(Run run, Marker holder) {
        List<Map<String, Object>> members = new ArrayList<>();
        for (String id : holder.members) {
            Row row = rowsById.get(id);
            Marker member = row == null ? null : run.markers.get(id);
            if (member == null || !awaited(row)) {
                break;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("taskId", id);
            item.put("referenceTaskName", row.ref);
            item.put("lane", lane(row.entry));
            item.put("n", continuationNumber(row.entry));
            item.put("retryCount", member.retryCount);
            item.put("status", row.status);
            item.put("outputData", copy(row.output));
            item.put("reasonForIncompletion", row.reason);
            members.add(item);
        }
        return members;
    }

    private Map<String, Object> syntheticTask(Run run, Marker marker, String lane, String messageId, String workerId) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", run.codeType());
        entry.put("taskReferenceName", lane);
        entry.put("type", run.codeType());
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("lane", lane);
        meta.put("continuation", MAIN.equals(lane) ? 1 : marker.n);
        entry.put("metadata", meta);
        Map<String, Object> input = new LinkedHashMap<>();
        if (HANDLERS.equals(lane)) {
            List<Map<String, Object>> claimed = run.claimed.computeIfAbsent(marker.n, n -> {
                List<Map<String, Object>> taken = new ArrayList<>();
                while (!run.messages.isEmpty() && taken.size() < HANDLER_BATCH) {
                    taken.add(run.messages.poll());
                }
                return taken;
            });
            input.put("messages", copy(claimed));
        }
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", messageId);
        t.put("taskType", run.codeType());
        t.put("taskDefName", run.codeType());
        t.put("referenceTaskName", lane);
        t.put("workflowInstanceId", run.id);
        t.put("workflowType", run.name);
        t.put("correlationId", run.correlationId);
        t.put("status", "IN_PROGRESS");
        t.put("scheduledTime", server.now());
        t.put("startTime", server.now());
        t.put("workerId", workerId);
        t.put("inputData", input);
        t.put("outputData", new LinkedHashMap<>());
        t.put("workflowTask", entry);
        return t;
    }

    // ------------------------------------------------------------------ updates

    /** A task result: a continuation's completion, or a worker's result for its task. */
    @SuppressWarnings("unchecked")
    void update(Map<String, Object> result) {
        String taskId = String.valueOf(result.get("taskId"));
        Map<String, Object> out = result.get("outputData") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
        String status = String.valueOf(result.get("status"));
        if (taskId.contains("|")) {
            Run run = runs.get(taskId.substring(0, taskId.indexOf('|')));
            if (run == null) {
                throw new HttpError(404, "no execution for " + taskId);
            }
            if (!run.terminal()) {
                completeContinuation(run, null, taskId, result, out, status);
            }
            return;
        }
        Row row = rowsById.get(taskId);
        Run run = runOfTask.get(taskId);
        if (row == null || run == null) {
            throw new HttpError(404, "no task " + taskId);
        }
        if (run.terminal()) {
            return; // one for a workflow that has already ended is ignored
        }
        if (awaited(row) && out.containsKey("protocol") && row.terminal()) {
            completeContinuation(run, row, taskId, result, out, status);
            return;
        }
        if (row.terminal()) {
            return;
        }
        if (!TERMINAL.contains(status)) {
            row.output.putAll(out);
            long callback = result.get("callbackAfterSeconds") instanceof Number c ? c.longValue() : 0;
            if (row.queue != null) {
                server.setUnackTimeout(row.queue, row.taskId, callback * 1000);
            }
            return;
        }
        if (row.queue != null) {
            server.remove(row.queue, row.taskId);
        }
        row.workerId = (String) result.getOrDefault("workerId", row.workerId);
        end(run, row, status, out, (String) result.get("reasonForIncompletion"));
        decide(run);
    }

    /** {@code POST /tasks/{workflowId}/{ref}/{status}}: a pending task completed by its reference name. */
    void completeByRef(String workflowId, String ref, String status, Map<String, Object> output) {
        Run run = runs.get(workflowId);
        if (run == null) {
            throw new HttpError(404, "no execution " + workflowId);
        }
        Row row = run.latest(ref);
        if (row == null || row.terminal()) {
            throw new HttpError(404, "no pending task " + ref + " in " + workflowId);
        }
        if (row.queue != null) {
            server.remove(row.queue, row.taskId);
        }
        end(run, row, status, output, null);
        decide(run);
    }

    @SuppressWarnings("unchecked")
    private void completeContinuation(Run run, Row awaited, String messageId, Map<String, Object> result,
                                      Map<String, Object> out, String status) {
        String lane = awaited == null ? messageId.substring(messageId.indexOf('|') + 1) : lane(awaited.entry);
        Marker marker = awaited != null ? run.markers.get(awaited.taskId) : (MAIN.equals(lane) ? run.bootstrap : run.handlers);
        int id = awaited != null ? continuationNumber(awaited.entry) : (MAIN.equals(lane) ? 1 : run.handlers.n);
        int retryCount = out.get("retryCount") instanceof Number c ? c.intValue() : -1;
        int n = out.get("n") instanceof Number number ? number.intValue() : -1;
        if (marker == null || !marker.leased || id != n || marker.retryCount != retryCount) {
            events.add(new Event(server.now(), "refused", run.id, messageId, null, (String) result.get("workerId")));
            throw new HttpError(409, "Continuation " + lane + "#" + n + " of workflow " + run.id
                    + " is not leased at retry " + retryCount);
        }
        String ackQueue = run.codeType();
        String ackPinned = pinnedQueue(run);
        boolean main = MAIN.equals(lane);
        boolean finished = false;
        String reason = null;
        Row cause = null;
        boolean deferred = false;
        boolean rejected = false;
        boolean waitsForHandlers = false;
        long retryDelay = 0;
        if (run.paused()) {
            // what the code did while the pause arrived is not applied: it runs again after the resume
            defer(run, marker, messageId, run.reason);
            deferred = true;
        } else if (!"COMPLETED".equals(status)) {
            retryDelay = Math.min(1L << Math.min(marker.retryCount, 6), 60) * 1000;
            defer(run, marker, messageId, "FAILED_WITH_TERMINAL_ERROR".equals(status)
                    ? "diverged: " + result.get("reasonForIncompletion")
                    : "worker reported " + status);
            deferred = true;
        } else {
            try {
                if (!(out.get("protocol") instanceof Number p) || p.intValue() != 2) {
                    throw new Rejected("protocol", "protocol must be 2, was " + out.get("protocol"));
                }
                boolean done = Boolean.TRUE.equals(out.get("done"));
                Map<String, Object> error = out.get("error") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
                String pending = done && error == null && main ? pendingMessages(run) : null;
                if (pending != null) {
                    defer(run, marker, messageId, "waiting for handlers: " + pending);
                    deferred = true;
                    waitsForHandlers = true;
                } else {
                    apply(run, awaited, marker, lane, out);
                    if (done && error != null && main) {
                        finished = true;
                        reason = String.valueOf(error.get("message"));
                        run.reason = reason;
                        cause = causeTask(run, error.get("ref"), reason);
                    }
                    if (HANDLERS.equals(lane)) {
                        run.claimed.remove(run.handlers.n);
                        run.handlers = Marker.handlerRun(run.handlers.n + 1);
                    } else {
                        pin(run, out);
                    }
                    if (awaited != null && !finished) {
                        completeMembers(run, awaited, marker, out);
                    }
                }
            } catch (Rejected e) {
                rejected = true;
                problems.add("a completion was rejected (" + e.reason + "): " + e.getMessage());
                run.pinnedTo = null;
                run.stamp = null;
                marker.endTime = endTimeNow(run);
                marker.leased = false;
                marker.done = true;
                finished = true;
                reason = e.getMessage();
                run.reason = reason;
                if (awaited != null) {
                    releaseMembers(run, awaited.taskId, marker);
                }
            }
        }
        events.add(new Event(server.now(), rejected ? "rejected" : deferred ? "deferred" : "applied", run.id,
                messageId, null, (String) result.get("workerId")));
        server.remove(ackQueue, messageId);
        if (ackPinned != null) {
            server.remove(ackPinned, messageId);
        }
        if (finished) {
            failRun(run, reason, cause);
            return;
        }
        if (deferred && !waitsForHandlers) {
            offer(run, marker, messageId, retryDelay); // keeps its turn, after its backoff
        }
        decide(run);
    }

    /** A completion the server refuses to apply (02-protocol.md §8), with the spec's reason name. */
    private static final class Rejected extends RuntimeException {
        final String reason;

        Rejected(String reason, String message) {
            super(message);
            this.reason = reason;
        }
    }

    private void defer(Run run, Marker marker, String messageId, String why) {
        marker.leased = false;
        marker.retryCount++;
        releaseMembers(run, messageId, marker);
        run.reason = why;
    }

    private String pendingMessages(Run run) {
        if (run.handlers == null) {
            return null;
        }
        if (run.handlers.leased) {
            return "handler run " + run.handlers.n + " is leased";
        }
        int queued = run.messages.size() + run.claimed.getOrDefault(run.handlers.n, List.of()).size();
        return queued > 0 ? queued + " message(s) are queued for the handler lane" : null;
    }

    /** Applies a checked completion: its fragment, variables, replies, releases and marker. */
    @SuppressWarnings("unchecked")
    private void apply(Run run, Row awaited, Marker marker, String lane, Map<String, Object> out) {
        boolean done = Boolean.TRUE.equals(out.get("done"));
        Map<String, Object> error = out.get("error") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        List<Map<String, Object>> fragment = out.get("fragment") instanceof List<?> f
                ? copy((List<Map<String, Object>>) f) : List.of();
        Map<String, Object> variables = out.get("variables") instanceof Map<?, ?> v ? (Map<String, Object>) v : Map.of();
        String thrownRef = done && error != null && MAIN.equals(lane) && error.get("ref") != null
                ? String.valueOf(error.get("ref")) : null;
        List<Object[]> runsOf = runs(fragment, awaited);
        validate(run, fragment, runsOf, thrownRef);
        // which continuation appended each entry: a rerun undoes a continuation's entries
        String appendedBy = lane + "#" + (awaited != null ? continuationNumber(awaited.entry)
                : MAIN.equals(lane) ? 1 : run.handlers.n);
        for (Map<String, Object> entry : fragment) {
            ((Map<String, Object>) entry.computeIfAbsent("metadata", k -> new LinkedHashMap<String, Object>()))
                    .put("appendedBy", appendedBy);
        }
        for (Object[] r : runsOf) {
            String anchor = (String) r[0];
            List<Map<String, Object>> entries = (List<Map<String, Object>>) r[1];
            if (anchor == null) {
                run.top().addAll(entries);
            } else if (!insertAfter(run.top(), anchor, entries)) {
                throw new Rejected("fragment", "task " + anchor + " is not in the execution's definition");
            }
        }
        run.variables.putAll(copy(variables));
        if (out.get("replies") instanceof Map<?, ?> replies) {
            run.replies = copy((Map<String, Object>) replies);
        }
        if (out.get("releases") instanceof List<?> releases) {
            for (Object o : releases) {
                Map<String, Object> release = (Map<String, Object>) o;
                Row row = release.get("ref") == null ? null : run.latest(String.valueOf(release.get("ref")));
                if (row != null && !row.terminal()) {
                    // SKIPPED is honoured for a human task or a wait only, and only when asked to
                    boolean skip = honoursReleaseStatus && "SKIPPED".equals(release.get("status"))
                            && ("HUMAN".equals(row.type) || "WAIT".equals(row.type));
                    row.status = skip ? "SKIPPED" : "COMPLETED";
                    row.version++;
                    row.endTime = server.now();
                    if (release.get("output") instanceof Map<?, ?> o2) {
                        row.output.putAll((Map<String, Object>) o2);
                    }
                }
            }
        }
        marker.endTime = endTimeNow(run);
        marker.leased = false;
        marker.recorded = out.get("recorded") instanceof Map<?, ?> rec ? copy((Map<String, Object>) rec) : new LinkedHashMap<>();
        marker.resumedWith = out.get("resumedWith") instanceof Map<?, ?> rw ? copy((Map<String, Object>) rw) : new LinkedHashMap<>();
        marker.done = done;
        run.reason = null;
        if (done && error == null && MAIN.equals(lane)) {
            run.output = out.get("result") instanceof Map<?, ?> result ? copy((Map<String, Object>) result) : new LinkedHashMap<>();
        }
    }

    /** The runs a fragment is inserted as: after the awaited task, or after an entry's {@code metadata.after}. */
    private static List<Object[]> runs(List<Map<String, Object>> fragment, Row awaited) {
        List<Object[]> runs = new ArrayList<>();
        int start = 0;
        for (int i = 1; i <= fragment.size(); i++) {
            if (i < fragment.size() && after(fragment.get(i)) == null) {
                continue;
            }
            List<Map<String, Object>> run = new ArrayList<>(fragment.subList(start, i));
            String anchor = after(run.get(0));
            if (anchor == null && start == 0 && awaited != null) {
                anchor = ref(awaited.entry);
            }
            runs.add(new Object[] {anchor, run});
            start = i;
        }
        return runs;
    }

    private static String after(Map<String, Object> e) {
        Object a = meta(e).get("after");
        return a == null || a.toString().isBlank() ? null : a.toString();
    }

    /** The fragment rules the server checks before anything is written (02 §8). */
    private void validate(Run run, List<Map<String, Object>> fragment, List<Object[]> runsOf, String thrownRef) {
        Set<String> existing = new HashSet<>();
        forEachEntry(run.top(), e -> existing.add(ref(e)));
        Set<String> seen = new HashSet<>();
        Map<String, Integer> pauses = new HashMap<>();
        forEachEntry(fragment, e -> {
            String ref = ref(e);
            if (ref == null || ref.isBlank()) {
                throw new Rejected("reference", "an entry has no taskReferenceName");
            }
            if (existing.contains(ref) || !seen.add(ref)) {
                throw new Rejected("reference", "task reference name " + ref + " is already in use");
            }
            if (meta(e).get("lane") == null) {
                throw new Rejected("lane", "entry " + ref + " has no metadata.lane");
            }
            if ("TERMINATE".equals(type(e)) && !ref.equals(thrownRef)) {
                throw new Rejected("type", "TERMINATE is refused: a native workflow ends through its code (" + ref + ")");
            }
            if ("SWITCH".equals(type(e)) && !"native-code".equals(e.get("evaluatorType"))) {
                throw new Rejected("type", "a native SWITCH is decided by the code (" + ref + ")");
            }
            Object c = meta(e).get("continuation");
            if (c != null) {
                if (!(c instanceof Number)) {
                    throw new Rejected("continuation", "metadata.continuation of " + ref + " is not a number");
                }
                if (pauses.merge(String.valueOf(meta(e).get("lane")), 1, Integer::sum) > 1) {
                    throw new Rejected("continuation", "lane " + meta(e).get("lane") + " pauses twice in one fragment");
                }
            }
        });
        Set<String> drawn = new HashSet<>(existing);
        for (Object[] r : runsOf) {
            String anchor = (String) r[0];
            if (anchor != null && !drawn.contains(anchor)) {
                throw new Rejected("fragment", "task " + anchor + " is not in the execution's definition");
            }
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> entries = (List<Map<String, Object>>) r[1];
            forEachEntry(entries, e -> drawn.add(ref(e)));
        }
    }

    private void completeMembers(Run run, Row holderRow, Marker holder, Map<String, Object> out) {
        if (holder.members.isEmpty()) {
            return;
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> items = out.get("batch") instanceof List<?> l ? copy((List<Map<String, Object>>) l) : List.of();
        List<String> left = new ArrayList<>(holder.members);
        for (Map<String, Object> item : items) {
            String taskId = String.valueOf(item.get("taskId"));
            Row row = rowsById.get(taskId);
            Marker member = row == null ? null : run.markers.get(taskId);
            int n = item.get("n") instanceof Number number ? number.intValue() : -1;
            int retryCount = item.get("retryCount") instanceof Number c ? c.intValue() : -1;
            if (member == null || !left.contains(taskId) || !member.leased || !holderRow.taskId.equals(member.holder)
                    || continuationNumber(row.entry) != n || member.retryCount != retryCount) {
                break;
            }
            boolean done = Boolean.TRUE.equals(item.get("done"));
            boolean main = MAIN.equals(lane(row.entry));
            if (done && !(item.get("error") instanceof Map) && main && pendingMessages(run) != null) {
                break;
            }
            try {
                if (!(item.get("protocol") instanceof Number p) || p.intValue() != 2) {
                    throw new Rejected("protocol", "protocol must be 2");
                }
                apply(run, row, member, lane(row.entry), item);
                if (done && item.get("error") instanceof Map<?, ?> error && main) {
                    String reason = String.valueOf(error.get("message"));
                    run.reason = reason;
                    member.holder = null;
                    left.remove(taskId);
                    holder.members = left;
                    releaseMembers(run, holderRow.taskId, holder);
                    failRun(run, reason, causeTask(run, error.get("ref"), reason));
                    return;
                }
            } catch (Rejected e) {
                problems.add("a completion was rejected (" + e.reason + "): " + e.getMessage());
                member.endTime = endTimeNow(run);
                member.leased = false;
                member.done = true;
                run.reason = e.getMessage();
                member.holder = null;
                left.remove(taskId);
                holder.members = left;
                releaseMembers(run, holderRow.taskId, holder);
                failRun(run, e.getMessage(), null);
                return;
            }
            member.holder = null;
            left.remove(taskId);
        }
        if (!left.isEmpty()) {
            run.pinnedTo = null;
            run.stamp = null;
        }
        holder.members = left;
        releaseMembers(run, holderRow.taskId, holder);
    }


    @SuppressWarnings("unchecked")
    private void pin(Run run, Map<String, Object> out) {
        Map<String, Object> pin = out.get("pin") instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
        Object domain = pin == null ? null : pin.get("domain");
        Object stamp = pin == null ? null : pin.get("stamp");
        if (domain == null || stamp == null || !PIN_DOMAIN.matcher(domain.toString()).matches()) {
            run.pinnedTo = null;
            run.stamp = null;
            return;
        }
        run.pinnedTo = domain.toString();
        run.stamp = stamp.toString();
        server.polled(run.codeType(), run.pinnedTo); // its answer counts as a poll of its queue
    }

    /** Applies keep their order: each later than the run's last, the bootstrap's included. */
    private long endTimeNow(Run run) {
        long latest = run.bootstrap == null ? 0 : run.bootstrap.endTime;
        for (Marker m : run.markers.values()) {
            latest = Math.max(latest, m.endTime);
        }
        return Math.max(server.now(), latest + 1);
    }

    /** The task a failed run failed at: the failed task, or a FAILED task for the TERMINATE entry. */
    private Row causeTask(Run run, Object ref, String reason) {
        if (ref == null) {
            return null;
        }
        Row task = run.latest(ref.toString());
        if (task == null) {
            for (Row r : run.rows) {
                if (r.ref.startsWith(ref + "__") && !"COMPLETED".equals(r.status) && (task == null || r.seq > task.seq)) {
                    task = r;
                }
            }
        }
        if (task != null) {
            if ("COMPLETED_WITH_ERRORS".equals(task.status)) {
                Object failed = task.output.get(FAILED_STATUS);
                task.status = failed == null ? "FAILED" : failed.toString();
            }
            return task;
        }
        Map<String, Object> entry = find(run.top(), ref.toString());
        if (entry == null || !"TERMINATE".equals(type(entry))) {
            return null;
        }
        Row thrown = new Row();
        thrown.taskId = UUID.randomUUID().toString();
        thrown.ref = ref.toString();
        thrown.type = "TERMINATE";
        thrown.name = name(entry);
        thrown.entry = entry;
        thrown.seq = ++run.seq;
        thrown.input = new LinkedHashMap<>(inputParameters(entry));
        thrown.scheduledTime = thrown.startTime = thrown.endTime = server.now();
        thrown.status = "FAILED";
        thrown.reason = reason;
        add(run, thrown);
        return thrown;
    }

    // ------------------------------------------------------------------ messages

    void message(String workflowId, Map<String, Object> payload) {
        Run run = runs.get(workflowId);
        if (run == null) {
            throw new HttpError(404, "no execution " + workflowId);
        }
        if (run.terminal() || run.paused()) {
            throw new HttpError(409, "Workflow " + workflowId + " is not in RUNNING state (current: " + run.status + ")");
        }
        if (run.handlers == null) {
            throw new HttpError(400, "workflow " + run.name + " has no handlers");
        }
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("id", UUID.randomUUID().toString());
        message.put("workflowId", workflowId);
        message.put("payload", copy(payload));
        message.put("receivedAt", Instant.ofEpochMilli(server.now()).toString());
        run.messages.add(message);
        decide(run);
    }

    // ------------------------------------------------------------------ ending

    /** {@code DELETE /workflow/{id}}: the execution ends now, TERMINATED, its pending tasks canceled. */
    void terminate(String workflowId, String reason) {
        Run run = runs.get(workflowId);
        if (run == null) {
            throw new HttpError(404, "no execution " + workflowId);
        }
        endRun(run, "TERMINATED", reason, null);
    }

    void pause(String workflowId) {
        Run run = existing(workflowId);
        if (run.terminal()) {
            throw new HttpError(409, "workflow " + workflowId + " has ended, status cannot be updated.");
        }
        run.status = "PAUSED";
    }

    void resume(String workflowId) {
        Run run = existing(workflowId);
        if (run.terminal()) {
            throw new HttpError(409, "workflow " + workflowId + " is not PAUSED so cannot resume. Current status is "
                    + run.status);
        }
        run.status = "RUNNING";
        decide(run);
    }

    /** Puts an ended execution back at its start, with the definition registered now ({@code NativeDriver.startOver}). */
    void restart(String workflowId) {
        Run run = existing(workflowId);
        if (!run.terminal()) {
            throw new HttpError(409, "workflow " + workflowId + " is not in terminal state, unable to restart.");
        }
        run.def = copy(defs.get(run.name).get(run.version));
        run.def.put("tasks", new ArrayList<>());
        // the rows stay known by id, all ended: a late result for one of them is ignored
        run.rows.clear();
        run.latest.clear();
        run.markers.clear();
        run.variables = new LinkedHashMap<>();
        run.output = new LinkedHashMap<>();
        run.replies = new LinkedHashMap<>();
        run.messages.clear();
        run.claimed.clear();
        run.reason = null;
        run.failedTaskId = null;
        run.pinnedTo = null;
        run.stamp = null;
        // a retry of the marker, so that a completion of an offer made before the restart is refused
        run.bootstrap = run.bootstrap.reset();
        run.handlers = Boolean.TRUE.equals(run.nativeMeta().get("handlers"))
                ? (run.handlers == null ? Marker.handlerRun(1) : run.handlers.reset())
                : null;
        run.createTime = server.now();
        run.endTime = 0;
        run.status = "RUNNING";
        decide(run);
    }

    /**
     * Runs an ended execution again from one of its tasks, as {@code NativeRerunPlanner} plans it:
     * every continuation applied once the task had ended runs again, so the entries those appended go,
     * with their tasks; the tasks after the task in its own list are scheduled again; the variables
     * are those the earliest of these continuations started from. With no task, as a restart.
     *
     * <p>From a task in a fork or a loop it is refused: a Conductor server reopens the join or the
     * loop, and this one does not.
     */
    void rerun(String workflowId, String taskId) {
        if (taskId == null) {
            restart(workflowId);
            return;
        }
        Run run = existing(workflowId);
        if (!run.terminal()) {
            throw new HttpError(409, "workflow " + workflowId + " is not in terminal state, unable to rerun.");
        }
        Row given = rowsById.get(taskId);
        if (given == null || !run.rows.contains(given)) {
            throw new HttpError(400, "Task " + taskId + " not found");
        }
        Row from = given.retried ? run.latest(given.ref) : given; // an attempt stands for its task
        if (Set.of("SWITCH", "FORK_JOIN", "JOIN").contains(from.type)) {
            throw new HttpError(400, "Cannot rerun from task " + from.taskId + ": a " + from.type
                    + " belongs to the code. Rerun from a task before it, or from a task inside it.");
        }
        Set<String> following = new HashSet<>();
        boolean[] nested = {false};
        following(run.top(), from.ref, following, nested);
        if (nested[0] || from.ref.contains("__")) {
            throw new HttpError(400, "the in-memory server does not rerun from a task in a fork or a loop ("
                    + from.ref + "); test that against a Conductor server");
        }
        long cut = from.endTime > 0 ? from.endTime : Long.MAX_VALUE;
        Set<String> again = new HashSet<>();
        Marker earliest = null;
        for (Row row : run.rows) {
            Marker marker = run.markers.get(row.taskId);
            if (marker != null && marker.applied() && marker.endTime >= cut) {
                again.add(continuationKey(row));
                if (earliest == null || marker.endTime < earliest.endTime) {
                    earliest = marker;
                }
            }
        }
        Set<String> dropEntries = new HashSet<>();
        forEachEntry(run.top(), e -> {
            if (again.contains(meta(e).get("appendedBy"))) {
                forEachEntry(List.of(e), inner -> dropEntries.add(ref(inner)));
            }
        });
        Set<String> dropRefs = new HashSet<>(dropEntries);
        dropRefs.addAll(following);
        if (earliest != null && !earliest.resumedWith.isEmpty()) {
            run.variables = copy(earliest.resumedWith);
        }
        // the dropped rows stay known by id, all ended: a late result for one of them is ignored
        run.rows.removeIf(row -> row.seq > from.seq && dropRefs.contains(row.ref));
        run.latest.clear();
        run.rows.stream().sorted(Comparator.comparingInt(r -> r.seq)).forEach(row -> run.latest.put(row.ref, row));
        Set<String> kept = new HashSet<>();
        run.rows.forEach(row -> kept.add(row.taskId));
        run.markers.keySet().retainAll(kept);
        removeEntries(run.top(), dropEntries);

        List<Row> runAgain = new ArrayList<>();
        for (Row row : run.latest.values()) {
            Marker marker = run.markers.get(row.taskId);
            if (marker != null && (row == from || again.contains(continuationKey(row)))) {
                run.markers.put(row.taskId, marker.reset());
                runAgain.add(row);
            }
        }
        if (run.top().isEmpty()) {
            run.bootstrap = run.bootstrap.reset();
        }
        run.status = "RUNNING";
        run.reason = null;
        run.failedTaskId = null;
        run.endTime = 0;
        run.output = new LinkedHashMap<>();
        run.pinnedTo = null;
        run.stamp = null;
        for (Row row : new ArrayList<>(run.latest.values())) {
            boolean join = "JOIN".equals(row.type) && row != from && runAgain.contains(row)
                    && ("COMPLETED".equals(row.status) || "COMPLETED_WITH_ERRORS".equals(row.status));
            if (join) {
                row.status = "IN_PROGRESS"; // it waits again: the lanes it waited for may run again
                row.endTime = 0;
                row.output = new LinkedHashMap<>();
                row.version++;
            } else if (row == from || "CANCELED".equals(row.status)) {
                // the task itself, and what the end of the execution stopped
                row.status = "SCHEDULED";
                row.output = new LinkedHashMap<>();
                row.reason = null;
                row.startTime = 0;
                row.endTime = 0;
                row.pollCount = 0;
                row.workerId = null;
                row.queue = null;
                row.retried = false;
                row.scheduledTime = server.now();
                row.version++;
                dispatch(run, row, suffixOf(row));
            }
        }
        decide(run);
    }

    /**
     * Gives a failed execution another try, as {@code NativeDriver.retry}: from the task whose failure
     * ended it; or, when the code itself failed, by running the main lane's last continuation again,
     * without the mark of where it threw.
     */
    void retry(String workflowId) {
        Run run = existing(workflowId);
        if (!run.terminal()) {
            throw new HttpError(404, "Workflow is still running.  status=" + run.status);
        }
        if ("COMPLETED".equals(run.status)) {
            throw new HttpError(409, "Workflow " + workflowId
                    + " is COMPLETED and cannot be retried; rerun or restart it instead");
        }
        Row failed = run.failedTaskId == null ? null : rowsById.get(run.failedTaskId);
        if (failed != null && run.rows.contains(failed) && "TERMINATE".equals(failed.type)) {
            // where the code threw: the mark goes, with what the continuation that threw drew
            Row thrown = failed;
            run.rows.remove(thrown);
            run.latest.remove(thrown.ref);
            Object key = thrown.entry == null ? null : meta(thrown.entry).get("appendedBy");
            Set<String> refs = new HashSet<>();
            forEachEntry(run.top(), e -> {
                if (key != null && key.equals(meta(e).get("appendedBy"))) {
                    forEachEntry(List.of(e), inner -> refs.add(ref(inner)));
                }
            });
            if (run.rows.stream().anyMatch(row -> refs.contains(row.ref))) {
                refs.clear();
            }
            forEachEntry(run.top(), e -> {
                if (thrown.ref.equals(meta(e).get("previewAfter"))) {
                    refs.add(ref(e));
                }
            });
            refs.add(thrown.ref);
            removeEntries(run.top(), refs);
            run.failedTaskId = null;
            failed = null;
        }
        if (failed != null && run.rows.contains(failed)) {
            rerun(workflowId, failed.taskId);
            return;
        }
        Marker last = lastMain(run);
        if (last == null) {
            last = run.bootstrap;
        }
        last.endTime = 0;
        last.leased = false;
        last.retryCount++;
        last.done = false;
        run.pinnedTo = null;
        run.stamp = null;
        run.status = "RUNNING";
        run.reason = null;
        run.failedTaskId = null;
        run.endTime = 0;
        decide(run);
    }

    private static String continuationKey(Row row) {
        return lane(row.entry) + "#" + continuationNumber(row.entry);
    }

    /**
     * The entries after {@code ref} in the flow of its own list: those after it, and after a switch
     * that holds it. {@code nested} when a fork or a loop holds it. Returns whether the list has it.
     */
    private static boolean following(List<Map<String, Object>> list, String ref, Set<String> refs, boolean[] nested) {
        for (int i = 0; i < list.size(); i++) {
            Map<String, Object> e = list.get(i);
            boolean found = ref.equals(ref(e));
            for (List<Map<String, Object>> child : found ? List.<List<Map<String, Object>>>of() : children(e)) {
                if (following(child, ref, refs, nested)) {
                    found = true;
                    nested[0] |= !"SWITCH".equals(type(e));
                    break;
                }
            }
            if (found) {
                forEachEntry(list.subList(i + 1, list.size()), next -> refs.add(ref(next)));
                return true;
            }
        }
        return false;
    }

    private static void removeEntries(List<Map<String, Object>> list, Set<String> refs) {
        list.removeIf(e -> refs.contains(ref(e)));
        for (Map<String, Object> e : list) {
            children(e).forEach(child -> removeEntries(child, refs));
        }
    }

    private Run existing(String workflowId) {
        Run run = runs.get(workflowId);
        if (run == null) {
            throw new HttpError(404, "no execution " + workflowId);
        }
        return run;
    }

    // ------------------------------------------------------------------ search

    private static final Pattern CONDITION = Pattern.compile("^(\\w+)\\s*(=|>|<|IN)\\s*(.*)$");

    /** {@code GET /workflow/search}: the summaries of the executions that match, newest first. */
    Map<String, Object> search(String query, String freeText, int start, int size) {
        List<Run> found = new ArrayList<>(runs.values());
        Collections.reverse(found); // of two started in the same millisecond, the later one first
        found.sort(Comparator.comparingLong((Run r) -> r.createTime).reversed());
        if (query != null && !query.isBlank()) {
            for (String condition : query.split(" AND ")) {
                found.removeIf(run -> !matches(run, condition.trim()));
            }
        }
        if (freeText != null && !freeText.isBlank() && !freeText.equals("*")) {
            String text = freeText.toLowerCase(Locale.ROOT);
            found.removeIf(run -> !(run.input + " " + run.output).toLowerCase(Locale.ROOT).contains(text));
        }
        List<Map<String, Object>> results = new ArrayList<>();
        for (Run run : found.subList(Math.min(start, found.size()), Math.min(start + size, found.size()))) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("workflowId", run.id);
            summary.put("workflowType", run.name);
            summary.put("version", run.version);
            summary.put("status", run.status);
            summary.put("correlationId", run.correlationId);
            summary.put("startTime", Instant.ofEpochMilli(run.createTime).toString());
            summary.put("endTime", run.endTime == 0 ? null : Instant.ofEpochMilli(run.endTime).toString());
            summary.put("input", String.valueOf(run.input));
            summary.put("output", String.valueOf(run.output));
            summary.put("reasonForIncompletion", run.reason);
            results.add(summary);
        }
        return new LinkedHashMap<>(Map.of("totalHits", found.size(), "results", results));
    }

    private static boolean matches(Run run, String condition) {
        Matcher m = CONDITION.matcher(condition);
        if (!m.matches()) {
            throw new HttpError(400, "Incorrectly formatted query string: " + condition);
        }
        Object value = switch (m.group(1)) {
            case "workflowId" -> run.id;
            case "workflowType" -> run.name;
            case "status" -> run.status;
            case "correlationId" -> run.correlationId;
            case "startTime" -> run.createTime;
            case "endTime" -> run.endTime;
            // a Conductor server leaves the condition out, and answers with executions that do not match it
            default -> throw new HttpError(400, "executions cannot be searched by " + m.group(1));
        };
        List<String> wanted = List.of(m.group(3).replaceAll("[\"'()]", "").split(","));
        return switch (m.group(2)) {
            case ">" -> ((Number) value).longValue() > Long.parseLong(wanted.get(0));
            case "<" -> ((Number) value).longValue() < Long.parseLong(wanted.get(0));
            default -> wanted.contains(String.valueOf(value));
        };
    }

    /** Whether the code returned and everything it appended has run (as {@code NativeDriver.isComplete}). */
    private boolean isComplete(Run run) {
        Marker last = lastMain(run);
        if (last == null || !last.applied() || !last.done || run.reason != null) {
            return false;
        }
        for (Row row : run.latest.values()) {
            if (!row.terminal()) {
                return false;
            }
            Marker m = run.markers.get(row.taskId);
            if (m != null && !m.applied()) {
                return false;
            }
        }
        return true;
    }

    private Marker lastMain(Run run) {
        Row best = null;
        for (Row row : run.latest.values()) {
            if (run.markers.containsKey(row.taskId) && MAIN.equals(lane(row.entry))
                    && (best == null || continuationNumber(row.entry) > continuationNumber(best.entry))) {
                best = row;
            }
        }
        return best != null ? run.markers.get(best.taskId) : run.bootstrap;
    }

    private void failRun(Run run, String reason, Row cause) {
        if (cause != null) {
            run.failedTaskId = cause.taskId;
        }
        endRun(run, "FAILED", reason, cause);
    }

    private void endRun(Run run, String status, String reason, Row cause) {
        if (run.terminal()) {
            return;
        }
        run.status = status;
        if (reason != null) {
            run.reason = reason;
        }
        run.endTime = server.now();
        for (Row row : run.rows) {
            if (!row.terminal()) {
                row.status = "CANCELED";
                row.version++;
                if (row.queue != null) {
                    server.remove(row.queue, row.taskId);
                }
            }
        }
        if (run.parentId != null) {
            childEnded(run);
        }
    }

    private void childEnded(Run child) {
        Run parent = runs.get(child.parentId);
        Row row = child.parentTaskId == null ? null : rowsById.get(child.parentTaskId);
        if (parent == null || row == null || row.terminal() || parent.terminal()) {
            return;
        }
        if ("COMPLETED".equals(child.status)) {
            Map<String, Object> out = copy(child.output);
            out.put("subWorkflowId", child.id);
            end(parent, row, "COMPLETED", out, null);
        } else {
            end(parent, row, "FAILED", null, child.reason);
        }
        decide(parent);
    }

    // ------------------------------------------------------------------ JSON

    /** {@code GET /workflow/{id}}: the execution as the server's API shows it, markers on their tasks. */
    Map<String, Object> workflowJson(String workflowId, boolean includeTasks) {
        Run run = runs.get(workflowId);
        if (run == null) {
            throw new HttpError(404, "no execution " + workflowId);
        }
        Map<String, Object> w = new LinkedHashMap<>();
        w.put("workflowId", run.id);
        w.put("workflowName", run.name);
        w.put("workflowVersion", run.version);
        w.put("status", run.status);
        w.put("input", copy(run.input));
        w.put("output", copy(run.output));
        w.put("variables", copy(run.variables));
        w.put("correlationId", run.correlationId);
        w.put("reasonForIncompletion", run.reason);
        w.put("failedTaskId", run.failedTaskId);
        w.put("createTime", run.createTime);
        w.put("startTime", run.createTime);
        w.put("endTime", run.endTime);
        w.put("updateTime", server.now());
        w.put("parentWorkflowId", run.parentId);
        w.put("parentWorkflowTaskId", run.parentTaskId);
        w.put("taskToDomain", new LinkedHashMap<>(run.taskToDomain));
        w.put("workflowDefinition", copy(run.def));
        List<Map<String, Object>> tasks = new ArrayList<>();
        if (includeTasks) {
            List<Row> sorted = new ArrayList<>(run.rows);
            sorted.sort(Comparator.comparingInt(r -> r.seq));
            for (Row row : sorted) {
                tasks.add(taskJson(run, row));
            }
        }
        w.put("tasks", tasks);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("bootstrap", run.bootstrap.json());
        if (run.handlers != null) {
            state.put("handlers", run.handlers.json());
        }
        state.put("replies", copy(run.replies));
        if (run.pinnedTo != null) {
            state.put("pinnedTo", run.pinnedTo);
            state.put("stamp", run.stamp);
        }
        w.put("nativeState", state);
        return w;
    }

    private Map<String, Object> taskJson(Run run, Row row) {
        Map<String, Object> t = new LinkedHashMap<>();
        t.put("taskId", row.taskId);
        t.put("taskType", row.type);
        t.put("taskDefName", row.name);
        t.put("referenceTaskName", row.ref);
        t.put("status", row.status);
        t.put("inputData", copy(row.input));
        t.put("outputData", copy(row.output));
        t.put("reasonForIncompletion", row.reason);
        t.put("seq", row.seq);
        t.put("retryCount", row.retryCount);
        t.put("retried", row.retried);
        t.put("retriedTaskId", row.retriedTaskId);
        t.put("pollCount", row.pollCount);
        t.put("iteration", row.iteration);
        t.put("scheduledTime", row.scheduledTime);
        t.put("startTime", row.startTime);
        t.put("endTime", row.endTime);
        t.put("updateTime", server.now());
        t.put("workflowInstanceId", run.id);
        t.put("workflowType", run.name);
        t.put("correlationId", run.correlationId);
        t.put("workerId", row.workerId);
        t.put("executed", row.terminal());
        t.put("subWorkflowId", row.subWorkflowId);
        t.put("workflowTask", copy(row.entry));
        Marker marker = run.markers.get(row.taskId);
        if (marker != null) {
            t.put("continuation", marker.json());
        }
        return t;
    }

    // ------------------------------------------------------------------ entries

    private static boolean awaited(Row row) {
        return row.entry != null && lane(row.entry) != null && meta(row.entry).get("continuation") instanceof Number;
    }

    static String ref(Map<String, Object> e) {
        return (String) e.get("taskReferenceName");
    }

    static String type(Map<String, Object> e) {
        return String.valueOf(e.get("type"));
    }

    static String name(Map<String, Object> e) {
        Object n = e.get("name");
        return n == null ? ref(e) : n.toString();
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> meta(Map<String, Object> e) {
        return e.get("metadata") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    static String lane(Map<String, Object> e) {
        Object lane = meta(e).get("lane");
        return lane == null ? null : lane.toString();
    }

    static int continuationNumber(Map<String, Object> e) {
        return meta(e).get("continuation") instanceof Number n ? n.intValue() : 0;
    }

    private static boolean isPreview(Map<String, Object> e) {
        return Boolean.TRUE.equals(meta(e).get("preview"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> inputParameters(Map<String, Object> e) {
        return e.get("inputParameters") instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    static List<List<Map<String, Object>>> forkTasks(Map<String, Object> e) {
        return e.get("forkTasks") instanceof List<?> l ? (List<List<Map<String, Object>>>) l : List.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> loopOver(Map<String, Object> e) {
        return e.get("loopOver") instanceof List<?> l ? (List<Map<String, Object>>) l : List.of();
    }

    /** The case a native SWITCH took: the one its {@code switchCaseValue} names, else the default. */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> takenCase(Map<String, Object> e) {
        Object value = inputParameters(e).get("switchCaseValue");
        String key = value == null ? null : String.valueOf(value).replace("$${", "${");
        if (e.get("decisionCases") instanceof Map<?, ?> cases && key != null && cases.get(key) instanceof List<?> l) {
            return (List<Map<String, Object>>) l;
        }
        return e.get("defaultCase") instanceof List<?> d ? (List<Map<String, Object>>) d : List.of();
    }

    @SuppressWarnings("unchecked")
    private static List<List<Map<String, Object>>> children(Map<String, Object> e) {
        List<List<Map<String, Object>>> lists = new ArrayList<>();
        switch (type(e)) {
            case "SWITCH" -> {
                if (e.get("decisionCases") instanceof Map<?, ?> cases) {
                    for (Object c : cases.values()) {
                        lists.add((List<Map<String, Object>>) c);
                    }
                }
                if (e.get("defaultCase") instanceof List<?> d) {
                    lists.add((List<Map<String, Object>>) d);
                }
            }
            case "FORK_JOIN" -> lists.addAll(forkTasks(e));
            case "DO_WHILE" -> lists.add(loopOver(e));
            default -> {}
        }
        return lists;
    }

    static void forEachEntry(List<Map<String, Object>> list, Consumer<Map<String, Object>> action) {
        for (Map<String, Object> e : list) {
            action.accept(e);
            for (List<Map<String, Object>> child : children(e)) {
                forEachEntry(child, action);
            }
        }
    }

    private static boolean insertAfter(List<Map<String, Object>> list, String ref, List<Map<String, Object>> entries) {
        for (int i = 0; i < list.size(); i++) {
            if (ref.equals(ref(list.get(i)))) {
                list.addAll(i + 1, entries);
                return true;
            }
            for (List<Map<String, Object>> child : children(list.get(i))) {
                if (insertAfter(child, ref, entries)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The entry right before {@code ref} in the list that holds it; null when it is first. */
    private static Map<String, Object> previous(List<Map<String, Object>> list, String ref) {
        for (int i = 0; i < list.size(); i++) {
            if (ref.equals(ref(list.get(i)))) {
                return i == 0 ? null : list.get(i - 1);
            }
            for (List<Map<String, Object>> child : children(list.get(i))) {
                Map<String, Object> found = previous(child, ref);
                if (found != null) {
                    return found;
                }
                if (child.stream().anyMatch(t -> ref.equals(ref(t)))) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Map<String, Object> find(List<Map<String, Object>> list, String ref) {
        Map<String, Object>[] found = new Map[1];
        forEachEntry(list, e -> {
            if (found[0] == null && ref.equals(ref(e))) {
                found[0] = e;
            }
        });
        return found[0];
    }

    // ------------------------------------------------------------------ expressions

    /**
     * Task input as the server resolves it: the three expressions the SDK writes ({@code
     * ${loop.output.loopItem}}, {@code ${loop.output.iteration}}, {@code ${loop_backoff.output.result}})
     * read from the task in the same loop pass, else the loop; every other {@code $${} is a literal.
     */
    @SuppressWarnings("unchecked")
    private Object resolveValue(Run run, Object value, String suffix) {
        if (value instanceof String s) {
            Matcher m = REF_EXPRESSION.matcher(s);
            if (m.matches()) {
                Row row = run.latest(m.group(1) + suffix);
                if (row == null) {
                    row = run.latest(m.group(1) + stripLastPass(suffix));
                }
                if (row == null) {
                    row = run.latest(m.group(1));
                }
                return row == null ? null : row.output.get(m.group(2));
            }
            return s.replace("$${", "${");
        }
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), resolveValue(run, v, suffix)));
            return out;
        }
        if (value instanceof List<?> list) {
            List<Object> out = new ArrayList<>();
            list.forEach(v -> out.add(resolveValue(run, v, suffix)));
            return out;
        }
        return value;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> resolve(Run run, Map<String, Object> input, String suffix) {
        return (Map<String, Object>) resolveValue(run, input, suffix);
    }

    private static String stripLastPass(String suffix) {
        int i = suffix.lastIndexOf("__");
        return i < 0 ? suffix : suffix.substring(0, i);
    }

    private static int iterationOf(String suffix) {
        int i = suffix.lastIndexOf("__");
        return i < 0 ? 0 : Integer.parseInt(suffix.substring(i + 2));
    }

    private static String suffixOf(Row row) {
        int i = row.ref.indexOf("__");
        return i < 0 ? "" : row.ref.substring(i);
    }


    private static String messageOf(Throwable t) {
        return t.getMessage() == null ? t.toString() : t.getMessage();
    }

    @SuppressWarnings("unchecked")
    static <T> T copy(T value) {
        if (value == null) {
            return null;
        }
        try {
            return (T) Json.MAPPER.readValue(Json.MAPPER.writeValueAsBytes(value), Object.class);
        } catch (Exception e) {
            throw new IllegalStateException("cannot copy " + value.getClass(), e);
        }
    }
}
