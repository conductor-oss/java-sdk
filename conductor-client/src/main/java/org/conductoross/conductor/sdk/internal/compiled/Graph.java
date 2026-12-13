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
package org.conductoross.conductor.sdk.internal.compiled;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Entries;

/**
 * Builds the entries of a compiled definition. Reference names are unique across the whole
 * definition, every arm included: the server requires it.
 */
final class Graph {

    /**
     * Names a reference can't have: those the server reads as the start of a path ({@code
     * ${workflow.input}}, {@code ${env.x}}), and the names of cases ({@code ok}).
     */
    private final Set<String> used = new HashSet<>(Set.of("workflow", "env", "secrets", "throw", "return", "fail", "ok"));

    /** Starts of names the server gives out itself: the tasks of a dynamic fork, one per item. */
    private final Set<String> reserved = new HashSet<>();

    /**
     * A reference name from {@code base}: {@code base}, then {@code base_2}, {@code base_3}. Only
     * letters, digits and {@code _}: a dot would be read as a path inside {@code ${ref.output}}.
     */
    String alloc(String base) {
        String clean = base == null || base.isBlank() ? "step" : base.replaceAll("[^A-Za-z0-9_]", "_");
        String ref = clean;
        for (int n = 2; used.contains(ref) || reserved.stream().anyMatch(ref::startsWith); n++) {
            ref = clean + "_" + n;
        }
        used.add(ref);
        return ref;
    }

    /**
     * A name for a dynamic fork, whose tasks the server names {@code <ref><suffix><n>} as the
     * workflow runs: no other step has such a name, or is given one later.
     */
    String allocFork(String base, String suffix) {
        while (true) {
            String ref = alloc(base);
            String prefix = ref + suffix;
            if (used.stream().noneMatch(name -> name.startsWith(prefix))) {
                reserved.add(prefix);
                return ref;
            }
        }
    }

    /** Gives back a name allocated for a step that was not made. */
    void release(String ref) {
        used.remove(ref);
    }

    /** A task for a call. Not optional: a task that fails fails the workflow, as uncaught code does. */
    Map<String, Object> task(Command cmd, String ref, String site) {
        Map<String, Object> e = Entries.of(cmd, ref, "main", site);
        e.remove("optional");
        e.put("metadata", site(site));
        return e;
    }

    Map<String, Object> decision(String ref, String expression, Map<String, Object> bindings,
            Map<String, List<Map<String, Object>>> cases, List<Map<String, Object>> otherwise, String site) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", ref);
        e.put("taskReferenceName", ref);
        e.put("type", "SWITCH");
        e.put("evaluatorType", "graaljs");
        e.put("expression", expression);
        e.put("inputParameters", bindings);
        e.put("decisionCases", cases);
        e.put("defaultCase", otherwise);
        e.put("metadata", site(site));
        return e;
    }

    Map<String, Object> setVariable(String ref, Map<String, Object> values, String site) {
        Map<String, Object> e = system(ref, "SET_VARIABLE", site);
        e.put("inputParameters", values);
        return e;
    }

    Map<String, Object> completed(String ref, Object output, String site) {
        Map<String, Object> e = system(ref, "TERMINATE", site);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("terminationStatus", "COMPLETED");
        in.put("workflowOutput", output);
        e.put("inputParameters", in);
        return e;
    }

    Map<String, Object> failed(String ref, Object reason, String site) {
        Map<String, Object> e = system(ref, "TERMINATE", site);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("terminationStatus", "FAILED");
        in.put("terminationReason", reason);
        e.put("inputParameters", in);
        return e;
    }

    /** A JavaScript value: {@code output.result}. */
    Map<String, Object> inline(String ref, String expression, Map<String, Object> bindings, String site) {
        Map<String, Object> e = system(ref, "INLINE", site);
        Map<String, Object> in = new LinkedHashMap<>(bindings);
        in.put("evaluatorType", "graaljs");
        in.put("expression", expression);
        e.put("inputParameters", in);
        return e;
    }

    /** Holds a value exactly as it is (a jq identity), to be read later as {@code output.result}. */
    Map<String, Object> carry(String ref, Object value, String site) {
        Map<String, Object> e = system(ref, "JSON_JQ_TRANSFORM", site);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("queryExpression", ".v");
        in.put("v", value);
        e.put("inputParameters", in);
        return e;
    }

    /**
     * A record as the SDK's encoder writes it: the keys whose values are null left out. A jq step,
     * which hands every other value on exactly as it is (3.0 stays 3.0, a null inside a list stays).
     */
    Map<String, Object> withoutNulls(String ref, Object record, String site) {
        Map<String, Object> e = system(ref, "JSON_JQ_TRANSFORM", site);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("queryExpression", ".v | with_entries(select(.value != null))");
        in.put("v", record);
        e.put("inputParameters", in);
        return e;
    }

    /** A jq step over {@code input}: its answer is {@code output.result}, each value handed on as it is. */
    Map<String, Object> jq(String ref, String query, Map<String, Object> input, String site) {
        Map<String, Object> e = system(ref, "JSON_JQ_TRANSFORM", site);
        Map<String, Object> in = new LinkedHashMap<>(input);
        in.put("queryExpression", query);
        e.put("inputParameters", in);
        return e;
    }

    /** A loop over a list: one pass of {@code body} per item, which a pass reads as {@code ${ref.output.loopItem}}. */
    Map<String, Object> loop(String ref, Object items, List<Map<String, Object>> body, String site) {
        Map<String, Object> e = system(ref, "DO_WHILE", site);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("_items", items);
        e.put("inputParameters", in);
        e.put("loopCondition", "true");
        e.put("loopOver", body);
        return e;
    }

    /** Branches that run at once. A JOIN on each branch's last step follows it. */
    Map<String, Object> fork(String ref, List<List<Map<String, Object>>> branches, String site) {
        Map<String, Object> e = system(ref, "FORK_JOIN", site);
        e.put("forkTasks", branches);
        return e;
    }

    Map<String, Object> join(String ref, List<String> on, String site) {
        Map<String, Object> e = system(ref, "JOIN", site);
        e.put("joinOn", on);
        return e;
    }

    /** One branch per task of a list made as the workflow runs: the tasks, and each one's input by its reference. */
    Map<String, Object> dynamicFork(String ref, Object tasks, Object inputs, String site) {
        Map<String, Object> e = system(ref, "FORK_JOIN_DYNAMIC", site);
        Map<String, Object> in = new LinkedHashMap<>();
        in.put("dynamicTasks", tasks);
        in.put("dynamicTasksInput", inputs);
        e.put("inputParameters", in);
        e.put("dynamicForkTasksParam", "dynamicTasks");
        e.put("dynamicForkTasksInputParamName", "dynamicTasksInput");
        return e;
    }

    private static Map<String, Object> system(String ref, String type, String site) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", ref);
        e.put("taskReferenceName", ref);
        e.put("type", type);
        e.put("metadata", site(site));
        return e;
    }

    private static Map<String, Object> site(String site) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (site != null) {
            m.put("site", site);
        }
        return m;
    }
}
