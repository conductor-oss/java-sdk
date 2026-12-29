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
package org.conductoross.conductor.sdk;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.function.ToLongFunction;

import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.GraphShape;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.JsonSchemas;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.Replayer;
import org.conductoross.conductor.sdk.internal.StartedDefinition;
import org.conductoross.conductor.sdk.internal.TaskStubs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.netflix.conductor.client.exception.ConductorClientException;
import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import tools.jackson.core.type.TypeReference;

/** Registers skeleton workflow definitions and task definitions from annotations. */
final class Registration {

    private static final Logger LOGGER = LoggerFactory.getLogger(Registration.class);
    /** The owner of task definitions this SDK created; any other owner's are left alone. */
    private static final String NATIVE_OWNER = "native@conductor.local";

    private Registration() {}

    /** @param continuationTimeoutSeconds each workflow's continuation lease, in seconds */
    static void register(ConductorClient client, Collection<WorkflowSpec> specs, List<Object> taskObjects,
            ToLongFunction<WorkflowSpec> continuationTimeoutSeconds, ToIntFunction<WorkflowSpec> continuationBatch,
            boolean discover) {
        register(client, specs, taskObjects, continuationTimeoutSeconds, continuationBatch, discover, Map.of());
    }

    /**
     * Registers as above; a workflow in {@code compiled} is registered with its compiled definition
     * instead of the native one. Compiling a name and version the server has as a native workflow is
     * refused: a native execution restarted later would run the compiled definition.
     */
    static void register(ConductorClient client, Collection<WorkflowSpec> specs, List<Object> taskObjects,
            ToLongFunction<WorkflowSpec> continuationTimeoutSeconds, ToIntFunction<WorkflowSpec> continuationBatch,
            boolean discover, Map<WorkflowSpec, Map<String, Object>> compiled) {
        Schemas schemas = new Schemas(client);
        // each task's input and output schema references, by task name
        Map<String, Map<String, Object>> taskSchemas = new LinkedHashMap<>();
        List<Map<String, Object>> taskDefs = new ArrayList<>();
        Map<String, Method> workers = new LinkedHashMap<>();
        for (Object o : taskObjects) {
            TaskStubs.workerMethods(o.getClass()).forEach(workers::putIfAbsent);
        }
        if (!workers.isEmpty()) {
            // a task another team already defined keeps its definition and its schemas: its
            // retries and timeouts are theirs, and this process just becomes one more worker of it
            for (Map<String, Object> existing : client.get("/metadata/taskdefs", null, new TypeReference<List<Map<String, Object>>>() {})) {
                if (!NATIVE_OWNER.equals(existing.get("ownerEmail"))) {
                    workers.remove(String.valueOf(existing.get("name")));
                }
            }
        }
        for (Map.Entry<String, Method> e : workers.entrySet()) {
            WorkerTask wt = e.getValue().getAnnotation(WorkerTask.class);
            Map<String, Object> refs = schemas.refs(
                    e.getKey(),
                    JsonSchemas.taskInput(e.getValue()),
                    JsonSchemas.taskOutput(e.getValue()));
            taskSchemas.put(e.getKey(), refs);
            Map<String, Object> def = new LinkedHashMap<>();
            def.putAll(refs);
            def.put("name", e.getKey());
            // as a task of any Conductor workflow: three retries, a fixed 60 seconds apart
            def.put("retryCount", wt.retryCount() >= 0 ? wt.retryCount() : 3);
            def.put("retryLogic", "FIXED");
            def.put("retryDelaySeconds", wt.retryDelaySeconds() >= 0 ? wt.retryDelaySeconds() : 60);
            def.put("timeoutSeconds", 0);
            def.put("responseTimeoutSeconds", wt.responseTimeoutSeconds() > 0 ? wt.responseTimeoutSeconds() : 120);
            // a worker that dies holding a task: the response timeout reschedules it
            def.put("timeoutPolicy", "RETRY");
            def.put("ownerEmail", NATIVE_OWNER);
            taskDefs.add(def);
        }
        List<Map<String, Object>> workflowDefs = new ArrayList<>();
        List<WorkflowSpec> defined = new ArrayList<>();
        List<String> refused = new ArrayList<>();
        for (WorkflowSpec spec : specs) {
            Map<String, Object> compiledDef = compiled.get(spec);
            if (compiledDef != null) {
                // only a compiled workflow pays for this read: native registration is as it was
                String kindChange = kindChange(client, spec);
                if (kindChange != null) {
                    refused.add(kindChange);
                    continue;
                }
            }
            Map<String, Object> def = compiledDef != null ? new LinkedHashMap<>(compiledDef)
                    : skeleton(spec, continuationTimeoutSeconds.applyAsLong(spec), continuationBatch.applyAsInt(spec), discover);
            def.putAll(schemas.refs(
                    spec.name,
                    JsonSchemas.workflowInput(spec.method),
                    JsonSchemas.workflowOutput(spec.method)));
            @SuppressWarnings("unchecked") // skeleton builds "tasks" as a list of entry maps
            List<Map<String, Object>> tasks = (List<Map<String, Object>>) def.get("tasks");
            withTaskSchemas(tasks, taskSchemas);
            workflowDefs.add(def);
            defined.add(spec);
        }
        if (!taskDefs.isEmpty()) {
            client.post("/metadata/taskdefs", taskDefs, new TypeReference<String>() {});
        }
        Map<Map<String, Object>, String> notAccepted =
                workflowDefs.isEmpty() ? Map.of() : putEach(client, workflowDefs);
        refused.addAll(notAccepted.values());
        // the schedules of each workflow the server has: one it refused is not left without them
        List<WorkflowSpec> accepted = new ArrayList<>();
        for (int i = 0; i < defined.size(); i++) {
            if (!notAccepted.containsKey(workflowDefs.get(i))) {
                accepted.add(defined.get(i));
            }
        }
        registerSchedules(client, accepted);
        if (!refused.isEmpty()) {
            throw new Refused("the server refused " + refused.size() + " definition(s), which are not registered: "
                    + String.join("; ", refused));
        }
    }

    /**
     * Definitions the server refuses (a 4xx): no retry registers them. The others are registered;
     * this names those refused, and why.
     */
    static final class Refused extends RuntimeException {
        Refused(String message) {
            super(message);
        }
    }

    /**
     * Registers the definitions together; when the server refuses the batch, one by one, so that
     * a definition it refuses does not keep the others from being registered. Returns those it
     * refused, each with why; an outage or other failure worth retrying is thrown.
     */
    private static Map<Map<String, Object>, String> putEach(ConductorClient client, List<Map<String, Object>> workflowDefs) {
        try {
            client.put("/metadata/workflow", workflowDefs);
            return Map.of();
        } catch (RuntimeException e) {
            if (!ConductorClient.isRefusal(e)) {
                throw e;
            }
        }
        Map<Map<String, Object>, String> refused = new java.util.IdentityHashMap<>();
        for (Map<String, Object> def : workflowDefs) {
            try {
                client.put("/metadata/workflow", List.of(def));
            } catch (RuntimeException e) {
                if (!ConductorClient.isRefusal(e)) {
                    throw e;
                }
                String why = e instanceof com.netflix.conductor.client.exception.ConductorClientException ce
                        && ce.getValidationErrors() != null && !ce.getValidationErrors().isEmpty()
                        ? ce.getValidationErrors().toString() : e.getMessage();
                refused.put(def, def.get("name") + " v" + def.get("version") + ": " + why);
            }
        }
        return refused;
    }

    /**
     * Why a compiled workflow is not registered over a native definition at the same version, or
     * null when it may be: a native execution restarted or rerun reloads its definition from the
     * registry, and would then run the compiled one. No retry changes the answer, so it is a
     * refusal of that one workflow; the others are registered.
     */
    private static String kindChange(ConductorClient client, WorkflowSpec spec) {
        Map<String, Object> existing = registered(client, spec);
        if (existing != null && existing.get("metadata") instanceof Map<?, ?> meta && meta.containsKey("native")) {
            return spec.name + " v" + spec.version + ": registered as a native workflow; register the compiled one as"
                    + " a new version, so executions already running keep the definition they started with";
        }
        return null;
    }

    /** The registered definition of a workflow's version; null only when the server has none. */
    private static Map<String, Object> registered(ConductorClient client, WorkflowSpec spec) {
        try {
            return client.get("/metadata/workflow/" + spec.name, Map.of("version", String.valueOf(spec.version)),
                    new TypeReference<Map<String, Object>>() {});
        } catch (RuntimeException e) {
            if (e instanceof ConductorClientException answered && answered.getStatus() == 404) {
                return null;
            }
            // an outage is not an answer: the registration is retried, and the check with it
            throw e;
        }
    }

    /** The input of each {@code @Schedule} on a workflow method, as JSON objects; fails on one that is not. */
    @SuppressWarnings("unchecked")
    static List<Map<String, Object>> scheduleInputs(WorkflowSpec spec) {
        List<Map<String, Object>> inputs = new ArrayList<>();
        for (Schedule s : spec.schedules) {
            try {
                inputs.add(Json.MAPPER.readValue(s.input(), Map.class));
            } catch (Exception e) {
                throw new IllegalArgumentException("@Schedule input of " + spec.name + " is not a JSON object: " + s.input(), e);
            }
        }
        return inputs;
    }

    /** Creates or updates a scheduler entry for each {@code @Schedule} on a workflow method. */
    @SuppressWarnings("unchecked")
    static void registerSchedules(ConductorClient client, Collection<WorkflowSpec> specs) {
        for (WorkflowSpec spec : specs) {
            int n = 0;
            for (Schedule s : spec.schedules) {
                n++;
                String name = !s.name().isBlank() ? s.name() : spec.name + "_schedule" + (n > 1 ? "_" + n : "");
                Map<String, Object> start = new LinkedHashMap<>();
                start.put("name", spec.name);
                start.put("version", spec.version);
                try {
                    start.put("input", Json.MAPPER.readValue(s.input(), Map.class));
                } catch (Exception e) {
                    throw new IllegalArgumentException("@Schedule input of " + spec.name + " is not a JSON object: " + s.input(), e);
                }
                Map<String, Object> schedule = new LinkedHashMap<>();
                schedule.put("name", name);
                schedule.put("cronExpression", s.cron());
                schedule.put("zoneId", s.zone());
                schedule.put("paused", s.paused());
                schedule.put("description", s.description().isBlank() ? "Schedule of native workflow " + spec.name : s.description());
                schedule.put("startWorkflowRequest", start);
                try {
                    client.post("/scheduler/schedules", schedule, new TypeReference<Map<String, Object>>() {});
                } catch (RuntimeException e) {
                    LOGGER.warn("Could not register schedule {} (is conductor.scheduler.enabled=true?): {}", name, e.toString());
                }
            }
        }
    }

    /**
     * The registered definition: the graph discovered from the code, and the native metadata the
     * engine needs to run the first continuation of the workflow method (and the handler lane,
     * when the class has handlers). The execution's own copy starts empty and grows from there,
     * one fragment per continuation.
     */
    static Map<String, Object> skeleton(WorkflowSpec spec, long continuationTimeoutSeconds, int continuationBatch,
            boolean discover) {
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", spec.name);
        def.put("version", spec.version);
        def.put("description", spec.description.isBlank() ? "Native workflow " + spec.type.getSimpleName() + "." + spec.method.getName() : spec.description);
        def.put("schemaVersion", 2);
        def.put("ownerEmail", spec.ownerEmail);
        if (spec.timeoutSeconds > 0) {
            def.put("timeoutSeconds", spec.timeoutSeconds);
            def.put("timeoutPolicy", "TIME_OUT_WF");
        }
        if (!spec.failureWorkflow.isBlank()) {
            def.put("failureWorkflow", spec.failureWorkflow);
            if (spec.failureWorkflowVersion > 0) {
                def.put("failureWorkflowVersion", spec.failureWorkflowVersion);
            }
        }
        // the code the definition is generated from; the server polls `<name>.v<version>.code`
        Map<String, Object> nativeMeta = new LinkedHashMap<>();
        nativeMeta.put("class", spec.type.getName());
        nativeMeta.put("method", spec.method.getName());
        // where the code is, as this language names it; the UI shows it as is. Every SDK sets it
        // in its own notation (Python `module:function`, TypeScript `file#export`).
        String className = spec.type.getCanonicalName() != null ? spec.type.getCanonicalName() : spec.type.getName();
        nativeMeta.put("source", className + "#" + spec.method.getName());
        // how long the server waits for a continuation it handed to a worker before handing it
        // to another (the lease)
        nativeMeta.put("continuationTimeoutSeconds", continuationTimeoutSeconds);
        nativeMeta.put("handlers", spec.hasHandlers());
        // how many of an execution's continuations a host takes in one offer: the server offers
        // those runnable at once together, and they complete together (Workers.continueMembers)
        nativeMeta.put("batch", continuationBatch);
        // The graph discovered from the code, for the definition view and inventory. An
        // execution's own copy of the tasks starts empty and grows with what the code calls.
        List<Map<String, Object>> discovered;
        try {
            // in the shape of any definition: what the execution diagram draws
            discovered = discover ? GraphShape.withLoops(Replayer.discover(spec)) : List.of();
            if (discover) {
                // kept by each execution as it started, to tell later that the code has changed
                StartedDefinition.put(nativeMeta, discovered);
            }
        } catch (RuntimeException e) {
            discovered = List.of();
            LOGGER.warn("Could not discover the graph of workflow {}: {}", spec.name, e.getMessage());
        }
        inlineTaskDefinitions(discovered);
        def.put("metadata", Map.of("native", nativeMeta));
        def.put("inputParameters", inputParameters(spec));
        def.put("tasks", discovered);
        return def;
    }


    /** The workflow method's parameter names (a single record's components), for the definition. */
    static List<String> inputParameters(WorkflowSpec spec) {
        Method m = spec.method;
        if (m.getParameterCount() == 0) {
            return List.of();
        }
        if (m.getParameterCount() == 1 && !Json.isWrapped(m.getGenericParameterTypes()[0])) {
            Class<?> type = m.getParameterTypes()[0];
            if (type.isRecord()) {
                List<String> names = new ArrayList<>();
                for (var c : type.getRecordComponents()) {
                    names.add(c.getName());
                }
                return names;
            }
            return List.of();
        }
        return List.of(MethodRefs.parameterNames(m));
    }

    /** The inline definitions of the discovered tasks reference their tasks' schemas, for the editor. */
    @SuppressWarnings("unchecked")
    private static void withTaskSchemas(List<Map<String, Object>> entries, Map<String, Map<String, Object>> schemas) {
        Entries.forEachEntry(entries, e -> {
            if (e.get("taskDefinition") instanceof Map<?, ?> td && schemas.containsKey(String.valueOf(e.get("name")))) {
                ((Map<String, Object>) td).putAll(schemas.get(String.valueOf(e.get("name"))));
            }
        });
    }

    /**
     * Schemas registered by name ({@code <task or workflow>_input}, {@code _output}), versioned by
     * content: a schema identical to a registered version reuses it, any other is the next version.
     * Old executions keep the version they ran with, and builds running side by side each keep
     * theirs. They document the data and are not enforced: the code decides what it accepts.
     */
    static final class Schemas {
        private final ConductorClient client;
        private Map<String, List<Map<String, Object>>> byName;

        Schemas(ConductorClient client) {
            this.client = client;
        }

        /** {@code inputSchema}, {@code outputSchema} and {@code enforceSchema: false}, for a definition. */
        Map<String, Object> refs(String name, Map<String, Object> input, Map<String, Object> output) {
            Map<String, Object> refs = new LinkedHashMap<>();
            Map<String, Object> in = input == null ? null : ref(name + "_input", input);
            Map<String, Object> out = output == null ? null : ref(name + "_output", output);
            if (in != null) {
                refs.put("inputSchema", in);
            }
            if (out != null) {
                refs.put("outputSchema", out);
            }
            if (!refs.isEmpty()) {
                refs.put("enforceSchema", false);
            }
            return refs;
        }

        private Map<String, Object> ref(String name, Map<String, Object> data) {
            try {
                List<Map<String, Object>> versions = registered().getOrDefault(name, new ArrayList<>());
                var wanted = Json.MAPPER.valueToTree(data);
                int version = 0;
                int highest = 0;
                for (Map<String, Object> v : versions) {
                    int n = v.get("version") instanceof Number num ? num.intValue() : 0;
                    highest = Math.max(highest, n);
                    if (wanted.equals(Json.MAPPER.valueToTree(v.get("data")))) {
                        version = n;
                    }
                }
                if (version == 0) {
                    version = highest + 1;
                    Map<String, Object> schema = new LinkedHashMap<>();
                    schema.put("name", name);
                    schema.put("version", version);
                    schema.put("type", "JSON");
                    schema.put("data", data);
                    client.post("/schema", List.of(schema), new TypeReference<Object>() {});
                    versions.add(schema);
                    byName.put(name, versions);
                }
                Map<String, Object> ref = new LinkedHashMap<>();
                ref.put("name", name);
                ref.put("version", version);
                ref.put("type", "JSON");
                return ref;
            } catch (RuntimeException e) {
                LOGGER.warn("Could not register schema {} (does the server have a schema registry?): {}", name, e.toString());
                return null;
            }
        }

        private Map<String, List<Map<String, Object>>> registered() {
            if (byName == null) {
                byName = new LinkedHashMap<>();
                for (Map<String, Object> s : client.get("/schema", null, new TypeReference<List<Map<String, Object>>>() {})) {
                    byName.computeIfAbsent(String.valueOf(s.get("name")), k -> new ArrayList<>()).add(s);
                }
            }
            return byName;
        }
    }

    /** Discovered SIMPLE tasks carry an inline definition, so registration validates without one. */
    private static void inlineTaskDefinitions(List<Map<String, Object>> entries) {
        Entries.forEachEntry(entries, e -> {
            if ("SIMPLE".equals(e.get("type")) && !e.containsKey("taskDefinition")) {
                Map<String, Object> td = new LinkedHashMap<>();
                td.put("name", e.get("name"));
                td.put("retryCount", 3);
                td.put("timeoutSeconds", 0);
                td.put("responseTimeoutSeconds", 120);
                td.put("timeoutPolicy", "RETRY");
                td.put("ownerEmail", NATIVE_OWNER);
                e.put("taskDefinition", td);
            }
        });
    }
}
