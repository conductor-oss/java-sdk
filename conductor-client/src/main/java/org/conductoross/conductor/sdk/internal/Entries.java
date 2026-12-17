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
package org.conductoross.conductor.sdk.internal;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/** Builds workflow task definitions, as JSON maps, from commands. */
public final class Entries {

    /** Metadata flag on a human task whose wait a condition can end ({@code awaitUnless}). */
    public static final String UNTIL = "until";
    /** Output key of a human task its condition closed, and its value; namespaced, as conductor.failedStatus is, so no answer collides with it. */
    public static final String ENDED_BY = "conductor.endedBy";
    public static final String ENDED_BY_CONDITION = "condition";
    /** Metadata key of a native call: the lane of the code that made it. The server reads it as native code. */
    public static final String LANE = "lane";
    /**
     * Metadata key, and its value, on a compiled workflow's call to a {@code @WorkerTask} method
     * ({@link Command#argumentsByName}): the input holds each argument under its parameter's name,
     * so the worker binds each parameter from that key, never from the whole input. A native call
     * says the same with its {@link #LANE}, which a compiled definition must not carry. Namespaced,
     * as {@link #ENDED_BY} is, so that metadata a user writes cannot collide with it.
     */
    public static final String ARGUMENTS = "conductor.arguments";
    public static final String BY_NAME = "byName";

    private static final StackWalker WALKER = StackWalker.getInstance();

    private Entries() {}

    /** The entry of a call the code makes now, at the call site on the stack. */
    public static Map<String, Object> of(Command c, String ref, String lane) {
        return of(c, ref, lane, site());
    }

    public static Map<String, Object> of(Command c, String ref, String lane, String site) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", c.name);
        e.put("taskReferenceName", ref);
        e.put("type", type(c.kind));
        e.put("inputParameters", escape(c.input));
        e.putAll(c.fields);
        // Optional, so that once its retries are exhausted a failure continues to the lane's next
        // continuation, where the code receives it as TaskFailure, instead of failing the
        // workflow. The server then completes the task with errors (COMPLETED_WITH_ERRORS) and
        // keeps how it really ended (FAILED, TIMED_OUT) in its output's conductor.failedStatus,
        // which Execution.TaskView reads back as its status.
        e.putIfAbsent("optional", true);
        e.put("metadata", metadata(lane, site));
        return e;
    }

    /** An entry's metadata for the code making a call now, at the call site on the stack. */
    public static Map<String, Object> metadata(String lane) {
        return metadata(lane, site());
    }

    public static Map<String, Object> metadata(String lane, String site) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put(LANE, lane);
        if (site != null) {
            m.put("site", site);
        }
        return m;
    }

    /**
     * Marks {@code entry} as the task the code paused on: when it finishes, the server runs
     * continuation {@code n} of the entry's lane, which appends what the code does next after it.
     */
    @SuppressWarnings("unchecked")
    public static Map<String, Object> continuation(Map<String, Object> entry, int n) {
        // the n-th continuation of the entry's own lane runs when this task ends
        ((Map<String, Object>) entry.get("metadata")).put("continuation", n);
        return entry;
    }

    /** A retry count as the developer gave it: 0 is no retries. */
    public static int retryCount(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("retries must be 0 or more, not " + count);
        }
        return count;
    }

    /**
     * A retry count for an AI step (LLM, MCP, agent). The server retries one at least once: it
     * turns a count below 1 into 3 retries ({@code AIModelTaskMapper}), so such a count is refused
     * here rather than silently changed there.
     */
    public static int aiRetryCount(int count) {
        if (count < 1) {
            throw new IllegalArgumentException("retries of an AI call must be 1 or more, not " + count
                    + ": the server retries a failed AI task at least once and would retry it 3 times instead");
        }
        return count;
    }

    /**
     * A retry delay in the server's whole seconds, rounded up so that no retry comes sooner than
     * asked; zero retries at once.
     */
    public static long retryDelaySeconds(Duration delay) {
        if (delay == null || delay.isNegative()) {
            throw new IllegalArgumentException("the retry delay must be zero or more, not " + delay);
        }
        long seconds = delay.toSeconds() + (delay.getNano() == 0 ? 0 : 1);
        if (seconds > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("the retry delay is too long: " + delay);
        }
        return seconds;
    }

    /**
     * An inline task definition with a retry policy, for server steps such as HTTP and LLM calls
     * that have no registered definition: retried like any Conductor task, with exponential
     * backoff, before the failure reaches the code.
     */
    public static Map<String, Object> retryingDefinition(String name, int retryCount, long delaySeconds) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", name);
        def.put("retryCount", retryCount);
        def.put("retryLogic", "EXPONENTIAL_BACKOFF");
        def.put("retryDelaySeconds", delaySeconds);
        def.put("timeoutSeconds", 0);
        def.put("responseTimeoutSeconds", 0);
        def.put("timeoutPolicy", "RETRY");
        def.put("ownerEmail", "native@conductor.local");
        return def;
    }

    /** A duration in the server's WAIT format; never zero, since a zero WAIT waits forever. */
    public static String duration(Duration d) {
        return Math.max(1, d.toSeconds()) + "s";
    }

    private static String type(Command.Kind kind) {
        return switch (kind) {
            case LLM -> "LLM_CHAT_COMPLETE";
            case MCP_LIST -> "LIST_MCP_TOOLS";
            case MCP_CALL -> "CALL_MCP_TOOL";
            case INDEX_TEXT -> "LLM_INDEX_TEXT";
            case SEARCH_INDEX -> "LLM_SEARCH_INDEX";
            default -> kind.name();
        };
    }

    /** Whether a stack frame's class is workflow code: not the SDK, the JDK, or a task stub. */
    static boolean isWorkflowCode(String className) {
        return !className.startsWith("org.conductoross.conductor.sdk.") && !className.startsWith("java.")
                && !className.startsWith("jdk.") && !className.startsWith("sun.") && !TaskStubs.isGenerated(className);
    }

    /**
     * Where workflow code made the call, and what it called there: {@link #site()} and the name of
     * the method the code invoked ({@code Class.method:line/invoked}), so calls of different
     * methods on one line are different sites. Not the bytecode index: an agent that instruments
     * classes (coverage, monitoring) moves it, and keeps the lines.
     */
    public static String callSite() {
        return WALKER.walk(frames -> {
            StackWalker.StackFrame callee = null;
            for (java.util.Iterator<StackWalker.StackFrame> it = frames.iterator(); it.hasNext(); ) {
                StackWalker.StackFrame f = it.next();
                if (isWorkflowCode(f.getClassName())) {
                    String c = f.getClassName();
                    return c.substring(c.lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber() + "/"
                            + (callee == null ? "?" : callee.getMethodName());
                }
                callee = f;
            }
            return null;
        });
    }

    /** The first stack frame outside the SDK and the JDK: where workflow code made the call. */
    public static String site() {
        return WALKER.walk(
                frames ->
                        frames.filter(f -> isWorkflowCode(f.getClassName()))
                                .findFirst()
                                .map(f -> {
                                    String c = f.getClassName();
                                    return c.substring(c.lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber();
                                })
                                .orElse(null));
    }

    /**
     * Makes data safe to place in task input: the server treats {@code ${...}} as an expression, so
     * every literal {@code ${} in a string is written as {@code $${}.
     */
    @SuppressWarnings("unchecked")
    public static <T> T escape(T value) {
        if (value instanceof String s) {
            return (T) s.replace("${", "$${");
        }
        if (value instanceof Map<?, ?> m) {
            Map<String, Object> out = new LinkedHashMap<>();
            m.forEach((k, v) -> out.put(String.valueOf(k), escape(v)));
            return (T) out;
        }
        if (value instanceof List<?> l) {
            List<Object> out = new ArrayList<>();
            l.forEach(v -> out.add(escape(v)));
            return (T) out;
        }
        return value;
    }

    /**
     * Each entry of a list, at any depth: an entry, then the entries in its fork branches, switch
     * cases and loop body.
     */
    @SuppressWarnings("unchecked")
    public static void forEachEntry(List<Map<String, Object>> entries, Consumer<Map<String, Object>> action) {
        if (entries == null) {
            return;
        }
        for (Map<String, Object> e : entries) {
            action.accept(e);
            if (e.get("forkTasks") instanceof List<?> branches) {
                branches.forEach(b -> forEachEntry((List<Map<String, Object>>) b, action));
            }
            if (e.get("decisionCases") instanceof Map<?, ?> cases) {
                cases.values().forEach(c -> forEachEntry((List<Map<String, Object>>) c, action));
            }
            if (e.get("defaultCase") instanceof List<?> d) {
                forEachEntry((List<Map<String, Object>>) d, action);
            }
            if (e.get("loopOver") instanceof List<?> l) {
                forEachEntry((List<Map<String, Object>>) l, action);
            }
        }
    }
}
