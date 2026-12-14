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
package compiled.core;

import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.internal.Json;

/**
 * Replays a run a server recorded through the reference interpreter. A run is a function of its
 * program, its input and the answers to its steps: given the recorded input, and each recorded
 * answer when the program asks for that step, the interpreter must ask the steps the record has,
 * with the inputs it has, and end as the record ends. A run that does anything else shows that
 * the server (for a compiled run) or Java (for a native one) and the core language disagree.
 */
public final class Replay {

    private Replay() {}

    /** A step the server recorded: a task of a worker, a child workflow, a wait. */
    public record StepRecord(String kind, String name, String status, Object input, Object output, String reason, long at) {}

    public record Recorded(String id, String workflow, String status, String reason, Map<String, Object> input, Object output,
            List<StepRecord> steps) {}

    /**
     * How a replay compared: the same; the same but for a specified difference; different.
     * {@code ONE_OF_THE_FAILURES}: several steps done at once were answered with a failure before the
     * server ended the run, and the run's reason is that of one of them. Which one the server saw
     * first is not in the record.
     */
    public enum Verdict { SAME, SAME_BUT_LINE, SAME_BUT_SPELLING, ONE_OF_THE_FAILURES, NOT_COMPARED, DIFFERENT }

    public record Result(Verdict verdict, String detail) {}

    /** The tasks of the definition that are the server's own bookkeeping: no step of the program. */
    private static final Set<String> INTERNAL = Set.of("SWITCH", "DECISION", "SET_VARIABLE", "TERMINATE", "INLINE", "JSON_JQ_TRANSFORM",
            "FORK_JOIN", "FORK_JOIN_DYNAMIC", "FORK", "JOIN", "EXCLUSIVE_JOIN", "DO_WHILE", "NOOP");

    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @SuppressWarnings("unchecked")
    private static Map<String, Object> get(String url) {
        try {
            HttpResponse<String> response = HTTP.send(HttpRequest.newBuilder(URI.create(url)).GET().build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException(url + ": " + response.statusCode());
            }
            return Json.MAPPER.readValue(response.body(), Map.class);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** The ids of the ended runs of a workflow, newest first, with when each started. */
    @SuppressWarnings("unchecked")
    public static List<Map<String, Object>> runs(String base, String workflow, int most) {
        String query = URLEncoder.encode("workflowType=\"" + workflow + "\"", StandardCharsets.UTF_8);
        Map<String, Object> found = get(base + "/workflow/search?start=0&size=" + most + "&sort=startTime:DESC&query=" + query);
        return (List<Map<String, Object>>) found.getOrDefault("results", List.of());
    }

    /** When the workflow's definition was last registered, in milliseconds, or 0. */
    public static long registered(String base, String workflow) {
        try {
            Map<String, Object> def = get(base + "/metadata/workflow/" + URLEncoder.encode(workflow, StandardCharsets.UTF_8));
            Object at = def.get("updateTime") != null ? def.get("updateTime") : def.get("createTime");
            return at instanceof Number n ? n.longValue() : 0;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** The hash of the code the registered definition was compiled from, as the compiler wrote it there, or null. */
    public static String compiledFrom(String base, String workflow) {
        try {
            Map<String, Object> def = get(base + "/metadata/workflow/" + URLEncoder.encode(workflow, StandardCharsets.UTF_8));
            return def.get("metadata") instanceof Map<?, ?> meta && meta.get("compiled") instanceof Map<?, ?> compiled
                    && compiled.get("hash") != null ? String.valueOf(compiled.get("hash")) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public static Recorded fetch(String base, String id) {
        Map<String, Object> wf = get(base + "/workflow/" + id + "?includeTasks=true");
        List<StepRecord> steps = new ArrayList<>();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) wf.getOrDefault("tasks", List.of());
        // the history: the order the answers came in
        List<Map<String, Object>> answered = new ArrayList<>(tasks);
        answered.sort(java.util.Comparator.<Map<String, Object>>comparingLong(t -> number(t.get("endTime")))
                .thenComparingLong(t -> number(t.get("seq"))));
        for (Map<String, Object> t : tasks) {
            String type = String.valueOf(t.get("taskType"));
            if (INTERNAL.contains(type) || Boolean.TRUE.equals(t.get("retried"))) {
                continue;
            }
            Map<String, Object> in = t.get("inputData") == null ? null : new java.util.LinkedHashMap<>((Map<String, Object>) t.get("inputData"));
            if (in != null && t.get("workflowTask") instanceof Map<?, ?> made && "DYNAMIC".equals(made.get("type"))
                    && made.get("dynamicTaskNameParam") != null) {
                in.remove(made.get("dynamicTaskNameParam")); // where the definition keeps the task's name: no input of the step
            }
            String kind = switch (type) {
                case "SUB_WORKFLOW" -> "child";
                case "START_WORKFLOW" -> "start";
                case "WAIT" -> "sleep";
                case "HTTP" -> "http";
                case "LLM_CHAT_COMPLETE" -> "llm";
                default -> "task";
            };
            String name = String.valueOf(t.get("taskDefName"));
            Object input = in;
            if (kind.equals("child") && in != null) {
                name = String.valueOf(in.get("subWorkflowName"));
                input = in.get("workflowInput");
            } else if (kind.equals("start") && in != null && in.get("startWorkflow") instanceof Map<?, ?> start) {
                name = String.valueOf(start.get("name"));
                input = start.get("input");
            } else if (kind.equals("http") && in != null && in.get("http_request") instanceof Map<?, ?> request) {
                // the request the program wrote; how long the server waits for it is the server's setting
                Map<String, Object> asked = new java.util.LinkedHashMap<>();
                for (String key : List.of("method", "uri", "headers", "body")) {
                    if (request.get(key) != null) {
                        asked.put(key, request.get(key));
                    }
                }
                name = "http";
                input = asked;
            } else if (kind.equals("llm") && in != null) {
                Map<String, Object> asked = new java.util.LinkedHashMap<>();
                asked.put("model", in.get("llmProvider") == null ? in.get("model") : in.get("llmProvider") + "/" + in.get("model"));
                if (in.get("instructions") != null) {
                    asked.put("system", in.get("instructions"));
                }
                if (in.get("userInput") != null) {
                    asked.put("prompt", in.get("userInput"));
                }
                name = "llm";
                input = asked;
            }
            steps.add(new StepRecord(kind, name, String.valueOf(t.get("status")), input, t.get("outputData"),
                    t.get("reasonForIncompletion") == null ? null : String.valueOf(t.get("reasonForIncompletion")), 1 + answered.indexOf(t)));
        }
        return new Recorded(id, String.valueOf(wf.get("workflowName")), String.valueOf(wf.get("status")),
                wf.get("reasonForIncompletion") == null ? null : String.valueOf(wf.get("reasonForIncompletion")),
                (Map<String, Object>) wf.get("input"), wf.get("output"), steps);
    }

    private static long number(Object v) {
        return v instanceof Number n ? n.longValue() : 0;
    }

    private static final class Divergence extends RuntimeException {
        Divergence(String message) {
            super(message, null, false, false);
        }
    }

    /**
     * Replays the record through the program, as the record's host runs it ({@link Run.Host}):
     * the server for a compiled workflow, Java for a native one ({@code nativeRun}). A native run
     * given a value its type does not admit is not compared: Java's decoder converts the value,
     * which the language does not say how.
     */
    public static Result check(Core.Program program, Recorded record, boolean nativeRun) {
        return check(program, record, nativeRun, Run.Variant.RULES);
    }

    /** The replay, under a reading of the language that differs from its rules ({@link Run.Variant}). */
    public static Result check(Core.Program program, Recorded record, boolean nativeRun, Run.Variant variant) {
        return check(program, record, nativeRun, variant, nativeRun ? Run.Host.JAVA : Run.Host.SERVER);
    }

    /** The replay as a host runs the program: the record's own, or the language's rules with nothing a host departs in. */
    public static Result check(Core.Program program, Recorded record, boolean nativeRun, Run.Variant variant, Run.Host host) {
        if (!record.status().equals("COMPLETED") && !record.status().equals("FAILED")) {
            return new Result(Verdict.NOT_COMPARED, "the run ended " + record.status());
        }
        boolean[] consumed = new boolean[record.steps().size()];
        boolean[] spelling = {false};
        Run.World world = request -> {
            int first = -1;
            for (int n = 0; n < consumed.length; n++) {
                if (consumed[n]) {
                    continue;
                }
                if (first < 0) {
                    first = n;
                }
                StepRecord step = record.steps().get(n);
                boolean matches = step.kind().equals(request.kind()) && (step.name().equals(request.name()) || request.kind().equals("sleep"));
                Same same = !matches ? Same.DIFFERENT : request.kind().equals("sleep") ? Same.EQUAL : compare(request.input(), step.input());
                if (same != Same.DIFFERENT) {
                    consumed[n] = true;
                    spelling[0] |= same == Same.SPELLING;
                    return switch (step.status()) {
                        case "COMPLETED" -> Run.Answer.ok(step.output(), step.at());
                        case "FAILED", "FAILED_WITH_TERMINAL_ERROR", "TIMED_OUT", "COMPLETED_WITH_ERRORS" -> Run.Answer.failed(step.reason(), step.at());
                        default -> Run.Answer.none(); // asked, and the run ended before it was answered
                    };
                }
                if (request.inOrder()) {
                    break;
                }
            }
            if (!request.inOrder() && !record.status().equals("COMPLETED")) {
                return Run.Answer.none(); // one of several at once: the run ended before it was asked
            }
            throw new Divergence("the program asks " + request.kind() + " " + request.name() + " " + request.input() + "; the record's next step is "
                    + (first < 0 ? "none" : describe(record.steps().get(first))));
        };
        Run.Outcome outcome;
        try {
            outcome = Run.run(program, record.input(), world, record.id(), variant, host);
        } catch (Divergence d) {
            return new Result(Verdict.DIFFERENT, d.getMessage());
        }
        if (outcome.cause().equals("waiting")) {
            return new Result(Verdict.DIFFERENT, "the program waits for a step the record has no answer for; the record ended " + record.status()
                    + (record.reason() == null ? "" : ": " + record.reason()));
        }
        if (nativeRun && "mismatch".equals(outcome.cause())) {
            return new Result(Verdict.NOT_COMPARED, "a value its type does not admit, which Java's decoder converts: " + outcome.reason());
        }
        List<String> left = new ArrayList<>();
        for (int n = 0; n < consumed.length; n++) {
            if (!consumed[n]) {
                left.add(describe(record.steps().get(n)));
            }
        }
        if (!left.isEmpty()) {
            return new Result(Verdict.DIFFERENT, "the record has steps the program does not ask: " + left);
        }
        if (outcome.completed() != record.status().equals("COMPLETED")) {
            return new Result(Verdict.DIFFERENT, "the program " + (outcome.completed() ? "completes with " + outcome.output() : "fails: " + outcome.reason())
                    + "; the record " + (record.status().equals("COMPLETED") ? "completed with " + record.output() : "failed: " + record.reason()));
        }
        if (outcome.completed()) {
            Same same = compare(outcome.output(), record.output());
            if (same == Same.DIFFERENT) {
                return new Result(Verdict.DIFFERENT, "the program's output is " + outcome.output() + "; the record's is " + record.output());
            }
            return new Result(same == Same.SPELLING || spelling[0] ? Verdict.SAME_BUT_SPELLING : Verdict.SAME, null);
        }
        if (outcome.cause().equals("step")) {
            // the failure is the step's own: the record tells it in the server's words, around the step's reason
            String told = outcome.reason();
            if (told != null && !told.isEmpty() && !told.equals("null") && (record.reason() == null || !record.reason().contains(told))) {
                if (host == Run.Host.SERVER && record.reason() != null) {
                    for (String other : outcome.otherSteps()) {
                        if (other != null && !other.isEmpty() && record.reason().contains(other)) {
                            return new Result(Verdict.ONE_OF_THE_FAILURES, "steps failed with \"" + told + "\" and \"" + other
                                    + "\" before the server ended the run: " + record.reason());
                        }
                    }
                }
                return new Result(Verdict.DIFFERENT, "the program fails with the step that failed with: " + told + "; the record failed: " + record.reason());
            }
            return new Result(spelling[0] ? Verdict.SAME_BUT_SPELLING : Verdict.SAME, null);
        }
        Verdict reason = reasons(outcome.reason(), record.reason(), nativeRun);
        if (reason == Verdict.DIFFERENT) {
            return new Result(Verdict.DIFFERENT, "the program fails: " + outcome.reason() + "; the record failed: " + record.reason());
        }
        return new Result(reason == Verdict.SAME && spelling[0] ? Verdict.SAME_BUT_SPELLING : reason,
                reason == Verdict.SAME_BUT_LINE ? outcome.reason() + " / " + record.reason() : null);
    }

    private static String describe(StepRecord s) {
        return s.kind() + " " + s.name() + " " + s.input() + " (" + s.status() + ")";
    }

    // ------------------------------------------------------------------ reasons

    private static final Pattern SITED = Pattern.compile("(.*) \\(([\\w$]+)\\.([\\w$]+):(\\d+)\\)", Pattern.DOTALL);
    private static final Pattern MISMATCH = Pattern.compile("[^:]*: (expected .+, got (?:the number|\\S+(?: \\S+)?)).*", Pattern.DOTALL);

    /**
     * Whether two reasons are the same failure. The words of a fault are the binding's; the place
     * a server names in them (a task's reference, a path in the execution) is the translation's:
     * the kind of failure and what it says of the values are compared, and where the code is.
     */
    static Verdict reasons(String core, String recorded, boolean nativeRun) {
        if (recorded == null) {
            return Verdict.DIFFERENT;
        }
        if (core.equals(recorded)) {
            return Verdict.SAME;
        }
        Matcher c = SITED.matcher(core);
        Matcher r = SITED.matcher(recorded);
        String cb = c.matches() ? c.group(1) : core;
        String rb = r.matches() ? r.group(1) : recorded;
        if (!body(cb).equals(body(rb))) {
            if (nativeRun && c.matches()) {
                // the JVM's own exception has its own message, and no site
                String kind = cb.contains(":") ? cb.substring(0, cb.indexOf(':')) : cb;
                if (recorded.equals(kind) || recorded.startsWith(kind + ": ") || recorded.contains(kind)) {
                    return Verdict.SAME;
                }
            }
            return Verdict.DIFFERENT;
        }
        if (c.matches() && r.matches()) {
            return c.group(2).equals(r.group(2)) && c.group(4).equals(r.group(4)) ? Verdict.SAME : Verdict.SAME_BUT_LINE;
        }
        return Verdict.SAME;
    }

    private static String body(String reason) {
        if (reason.startsWith("NullPointerException: ") && reason.endsWith(" is null") || reason.equals("NullPointerException")) {
            return "NullPointerException";
        }
        Matcher m = MISMATCH.matcher(reason);
        return m.matches() ? m.group(1) : reason;
    }

    // ------------------------------------------------------------------ JSON

    /** Equal; equal as values but spelled otherwise (3 and 3.0, a key that is null and one that is absent); different. */
    enum Same { EQUAL, SPELLING, DIFFERENT;

        Same and(Same other) {
            return this == DIFFERENT || other == DIFFERENT ? DIFFERENT : this == SPELLING || other == SPELLING ? SPELLING : EQUAL;
        }
    }

    static Same compare(Object a, Object b) {
        if (a == null || b == null) {
            return a == b ? Same.EQUAL : Same.DIFFERENT;
        }
        if (a instanceof Map<?, ?> ma && b instanceof Map<?, ?> mb) {
            Same all = Same.EQUAL;
            for (Map.Entry<?, ?> e : ma.entrySet()) {
                Object other = mb.get(e.getKey());
                if (e.getValue() == null && other == null) {
                    all = all.and(mb.containsKey(e.getKey()) ? Same.EQUAL : Same.SPELLING);
                } else {
                    all = all.and(compare(e.getValue(), other));
                }
            }
            for (Map.Entry<?, ?> e : mb.entrySet()) {
                if (!ma.containsKey(e.getKey())) {
                    all = all.and(e.getValue() == null ? Same.SPELLING : Same.DIFFERENT);
                }
            }
            return all;
        }
        if (a instanceof List<?> la && b instanceof List<?> lb) {
            if (la.size() != lb.size()) {
                return Same.DIFFERENT;
            }
            Same all = Same.EQUAL;
            for (int n = 0; n < la.size(); n++) {
                all = all.and(compare(la.get(n), lb.get(n)));
            }
            return all;
        }
        if (a instanceof Number na && b instanceof Number nb) {
            if (new BigDecimal(na.toString()).compareTo(new BigDecimal(nb.toString())) != 0) {
                return Same.DIFFERENT;
            }
            boolean fa = na instanceof Double || na instanceof Float || na instanceof BigDecimal;
            boolean fb = nb instanceof Double || nb instanceof Float || nb instanceof BigDecimal;
            return fa == fb ? Same.EQUAL : Same.SPELLING;
        }
        if (a instanceof Character || b instanceof Character) {
            return String.valueOf(a).equals(String.valueOf(b)) ? Same.EQUAL : Same.DIFFERENT;
        }
        return a.equals(b) ? Same.EQUAL : Same.DIFFERENT;
    }
}
