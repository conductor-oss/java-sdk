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
     * ${workflow.input}}, {@code ${env.x}}), and the cases a glue step's SWITCH has besides its
     * calls ({@code throw}, {@code return}).
     */
    private final Set<String> used = new HashSet<>(Set.of("workflow", "env", "secrets", "throw", "return", "fail", "ok"));

    /**
     * A reference name from {@code base}: {@code base}, then {@code base_2}, {@code base_3}. Only
     * letters, digits and {@code _}: a dot would be read as a path inside {@code ${ref.output}}.
     */
    String alloc(String base) {
        String clean = base == null || base.isBlank() ? "step" : base.replaceAll("[^A-Za-z0-9_]", "_");
        String ref = clean;
        for (int n = 2; used.contains(ref); n++) {
            ref = clean + "_" + n;
        }
        used.add(ref);
        return ref;
    }

    /** Gives back a name allocated for a step that was not made. */
    void release(String ref) {
        used.remove(ref);
    }

    /**
     * A task for a call. Not optional: a task that fails fails the workflow, as uncaught code does.
     * Its metadata has no lane, which the server reads as native code, but says that the call sends
     * its arguments by name, so a worker binds each parameter as it does for the native call.
     */
    Map<String, Object> task(Command cmd, String ref, String site) {
        Map<String, Object> e = Entries.of(cmd, ref, "main", site);
        e.remove("optional");
        Map<String, Object> metadata = site(site);
        metadata.put(Entries.ARGUMENTS, Entries.BY_NAME);
        e.put("metadata", metadata);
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

    /** A SWITCH on a value as it is, with no script: the case whose key is the value's text. */
    Map<String, Object> byValue(String ref, String value, Map<String, List<Map<String, Object>>> cases, String site) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", ref);
        e.put("taskReferenceName", ref);
        e.put("type", "SWITCH");
        e.put("evaluatorType", "value-param");
        e.put("expression", "v");
        e.put("inputParameters", Map.of("v", value));
        e.put("decisionCases", cases);
        e.put("defaultCase", new java.util.ArrayList<>());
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

    /** A host task that runs the workflow's Java. */
    Map<String, Object> glue(String ref, String glueType, Map<String, Object> input, String site) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put("name", glueType);
        e.put("taskReferenceName", ref);
        e.put("type", "SIMPLE");
        e.put("inputParameters", input);
        e.put("metadata", site(site));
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
