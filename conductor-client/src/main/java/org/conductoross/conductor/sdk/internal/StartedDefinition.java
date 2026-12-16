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

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The definition an execution started with: the graph read from the compiled workflow method
 * ({@link Replayer#discover}), which registration puts in {@code metadata.native} of the
 * definition. The server copies a definition into each execution it starts and leaves the copy's
 * metadata as it is, so the graph stays what the code was at the start, whatever is registered
 * later. The copy's {@code tasks} are another thing: they start empty and list what the code did.
 *
 * <p>Before a host replays an execution, it compares that graph with the one of its own code. Replay
 * alone finds a change only where the code reaches it, and not every change: a call added or
 * removed next to calls of the same task can take the result recorded for another.
 *
 * <p>Compared are the calls and their structure: each entry's reference name, type and task, the
 * branches, cases and loops it is in, and the name and version of a child workflow. Not compared
 * are line numbers, inputs, options such as timeouts and retries, the name of a plain if or switch,
 * and code that calls nothing.
 */
public final class StartedDefinition {

    private static final Logger LOGGER = LoggerFactory.getLogger(StartedDefinition.class);

    /** The graph in {@code metadata.native}. */
    private static final String GRAPH = "graph";

    /**
     * How this SDK draws code, in {@code metadata.native}. Raise it when {@link CodeReader} or
     * {@link Replayer#discover} draws the same code differently: graphs drawn in different ways
     * say nothing about the code, so they are not compared.
     */
    private static final String DRAWING = "graphDrawing";

    static final int DRAWING_VERSION = 1;

    private StartedDefinition() {}

    /** Adds the graph to the {@code metadata.native} of a definition to register. */
    public static void put(Map<String, Object> nativeMetadata, List<Map<String, Object>> graph) {
        nativeMetadata.put(GRAPH, Json.plain(graph)); // a copy: registration adds to the entries it registers
        nativeMetadata.put(DRAWING, DRAWING_VERSION);
    }

    /**
     * How the code of {@code spec} differs from the definition the execution started with, as the
     * message to hold it with; null when it does not, or when that cannot be told: an execution
     * without a graph, one drawn by an SDK that draws differently, or code that cannot be read.
     */
    @SuppressWarnings("unchecked")
    public static String difference(WorkflowSpec spec, Execution exec) {
        if (!(exec.definition.get("metadata") instanceof Map<?, ?> metadata)
                || !(metadata.get("native") instanceof Map<?, ?> meta)
                || !(meta.get(GRAPH) instanceof List<?> graph)
                || !(meta.get(DRAWING) instanceof Number drawing)
                || drawing.intValue() != DRAWING_VERSION) {
            return null;
        }
        List<Step> code;
        try {
            code = spec.graph();
        } catch (RuntimeException e) {
            LOGGER.warn("Execution {} was not compared with the code of {}, which cannot be read: {}",
                    exec.workflowId, spec.name, e.toString());
            return null;
        }
        List<Step> started = steps((List<Map<String, Object>>) graph);
        for (int i = 0; i < Math.max(started.size(), code.size()); i++) {
            Step was = i < started.size() ? started.get(i) : null;
            Step is = i < code.size() ? code.get(i) : null;
            if (was == null || is == null || !was.text().equals(is.text())) {
                return "The running code differs from the definition this execution started with: "
                        + (was == null ? "the definition ends" : "the definition has " + was.text() + " (" + was.site() + ")")
                        + " where the code " + (is == null ? "ends" : "has " + is.text() + " (" + is.site() + ")")
                        + ". Run it with the build it started on, and give the changed code a new @Workflow version."
                        + " To let running executions go on with changed code where replay allows it, set"
                        + " conductor.workflow." + spec.name + ".strictDefinition=false.";
            }
        }
        return null;
    }

    /** One entry of a graph: what is compared, and the line it was read from. */
    record Step(String text, String site) {}

    /** The entries of a graph in order, each with where it is in the structure. */
    static List<Step> steps(List<Map<String, Object>> graph) {
        List<Step> steps = new ArrayList<>();
        add(graph, "", steps);
        return steps;
    }

    @SuppressWarnings("unchecked")
    private static void add(List<Map<String, Object>> entries, String in, List<Step> steps) {
        for (Map<String, Object> e : entries) {
            Map<?, ?> metadata = e.get("metadata") instanceof Map<?, ?> m ? m : Map.of();
            // a plain if or switch is named after what it tests, which a renamed variable changes
            boolean plain = Boolean.TRUE.equals(metadata.get("plain"));
            String ref = plain ? "an if or switch" : String.valueOf(e.get("taskReferenceName"));
            StringBuilder text = new StringBuilder(ref).append(" [").append(e.get("type"));
            if (!plain && e.get("name") != null && !ref.equals(e.get("name"))) {
                text.append(' ').append(e.get("name"));
            }
            if (e.get("subWorkflowParam") instanceof Map<?, ?> child) {
                text.append(' ').append(child.get("name")).append(" v").append(child.get("version"));
            }
            // plain Java loops are named by their line, which moves: how many there are does not
            if (metadata.get("loops") instanceof List<?> loops && !loops.isEmpty()) {
                text.append(", in ").append(loops.size()).append(loops.size() == 1 ? " loop" : " loops");
            }
            text.append(']').append(in);
            steps.add(new Step(text.toString(), metadata.get("site") == null ? "no line" : String.valueOf(metadata.get("site"))));
            if (e.get("forkTasks") instanceof List<?> branches) {
                for (int b = 0; b < branches.size(); b++) {
                    add((List<Map<String, Object>>) branches.get(b), " in branch " + (b + 1) + " of " + ref, steps);
                }
            }
            if (e.get("decisionCases") instanceof Map<?, ?> cases) {
                // by key: a JSON object has no order
                new TreeMap<>((Map<String, Object>) cases).forEach((key, body) ->
                        add((List<Map<String, Object>>) body, " in case " + key + " of " + ref, steps));
            }
            if (e.get("defaultCase") instanceof List<?> body) {
                add((List<Map<String, Object>>) body, " in the default case of " + ref, steps);
            }
            if (e.get("loopOver") instanceof List<?> body) {
                add((List<Map<String, Object>>) body, " in " + ref, steps);
            }
        }
    }
}
