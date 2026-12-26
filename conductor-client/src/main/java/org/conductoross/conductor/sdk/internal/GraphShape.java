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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The graph read from the code, in the shape of any workflow definition: {@code metadata.native.graph}
 * of the definition an execution started with, and the {@code tasks} of the registered definition.
 * A {@code doWhile}, or a {@code forEach} whose body is code, is a DO_WHILE whose {@code loopOver}
 * holds the steps of one pass, so the graph draws as any definition does.
 */
public final class GraphShape {

    private GraphShape() {}

    // ------------------------------------------------------------------ loops as DO_WHILE

    /**
     * The graph with its loops of the code as DO_WHILE entries: consecutive entries in a loop
     * become one DO_WHILE named after it, holding them; an inner loop is a DO_WHILE inside its
     * outer one. A loop drawn again later (a helper with a loop, called twice) gets a reference of
     * its own.
     */
    public static List<Map<String, Object>> withLoops(List<Map<String, Object>> entries) {
        List<Map<String, Object>> graph = group(entries, 0, new HashMap<>());
        Map<String, Map<String, Object>> byRef = new HashMap<>();
        index(graph, byRef);
        joinOnBranchEnds(graph, byRef);
        complete(graph);
        return graph;
    }

    /**
     * Gives each entry what a definition's entry of its type has, so that whatever reads a
     * definition reads the graph: its input, and for a script the script. The code's values are
     * known only when it runs, so they are left out.
     */
    @SuppressWarnings("unchecked")
    private static void complete(List<Map<String, Object>> entries) {
        for (Map<String, Object> e : entries) {
            Map<String, Object> input = (Map<String, Object>) e.computeIfAbsent("inputParameters", k -> new LinkedHashMap<>());
            if ("INLINE".equals(e.get("type"))) {
                input.putIfAbsent("evaluatorType", "graaljs");
                input.putIfAbsent("expression", "");
            }
            children(e).forEach(GraphShape::complete);
        }
    }

    /**
     * Gives each JOIN that waits for the fork before it the last entry of each branch as its
     * {@code joinOn}, as a JSON definition has it; one that does not wait ({@code detached}) keeps
     * none, which on a server completes at once.
     */
    @SuppressWarnings("unchecked")
    private static void joinOnBranchEnds(List<Map<String, Object>> entries, Map<String, Map<String, Object>> byRef) {
        for (int i = 0; i < entries.size(); i++) {
            Map<String, Object> e = entries.get(i);
            if ("JOIN".equals(e.get("type")) && e.get("metadata") instanceof Map<?, ?> m) {
                // the fork it waits for: the one right before it, or an earlier one it names
                Map<String, Object> fork = m.get("waitForFork") != null
                        ? byRef.get(String.valueOf(m.get("waitForFork")))
                        : i > 0 && !Boolean.TRUE.equals(m.get("detached")) ? entries.get(i - 1) : null;
                if (fork != null && "FORK_JOIN".equals(fork.get("type"))) {
                    e.put("joinOn", branchEnds(fork));
                }
            }
            for (List<Map<String, Object>> child : children(e)) {
                joinOnBranchEnds(child, byRef);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static List<String> branchEnds(Map<String, Object> fork) {
        List<String> ends = new ArrayList<>();
        for (Object b : (List<?>) fork.getOrDefault("forkTasks", List.of())) {
            List<Map<String, Object>> branch = (List<Map<String, Object>>) b;
            if (!branch.isEmpty()) {
                ends.add(String.valueOf(branch.get(branch.size() - 1).get("taskReferenceName")));
            }
        }
        return ends;
    }

    private static void index(List<Map<String, Object>> entries, Map<String, Map<String, Object>> byRef) {
        for (Map<String, Object> e : entries) {
            byRef.put(String.valueOf(e.get("taskReferenceName")), e);
            children(e).forEach(c -> index(c, byRef));
        }
    }

    /** The lists an entry holds: its branches, cases and loop body. */
    @SuppressWarnings("unchecked")
    private static List<List<Map<String, Object>>> children(Map<String, Object> e) {
        List<List<Map<String, Object>>> out = new ArrayList<>();
        if (e.get("forkTasks") instanceof List<?> branches) {
            branches.forEach(b -> out.add((List<Map<String, Object>>) b));
        }
        if (e.get("decisionCases") instanceof Map<?, ?> cases) {
            cases.values().forEach(c -> out.add((List<Map<String, Object>>) c));
        }
        if (e.get("defaultCase") instanceof List<?> otherwise) {
            out.add((List<Map<String, Object>>) otherwise);
        }
        if (e.get("loopOver") instanceof List<?> body) {
            out.add((List<Map<String, Object>>) body);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<String> loopsOf(Map<String, Object> entry) {
        return entry.get("metadata") instanceof Map<?, ?> m && m.get("loops") instanceof List<?> l
                ? (List<String>) l
                : List.of();
    }

    private static List<Map<String, Object>> group(
            List<Map<String, Object>> entries, int depth, Map<String, Integer> seen) {
        List<Map<String, Object>> out = new ArrayList<>();
        String current = null;
        List<Map<String, Object>> members = new ArrayList<>();
        for (Map<String, Object> entry : entries) {
            List<String> loops = loopsOf(entry);
            String loop = depth < loops.size() ? loops.get(depth) : null;
            if (loop != null && loop.equals(current)) {
                members.add(entry);
                continue;
            }
            if (current != null) {
                out.add(loopEntry(current, members, depth, seen));
                members = new ArrayList<>();
            }
            current = loop;
            if (loop == null) {
                out.add(withGroupedChildren(entry, depth, seen));
            } else {
                members.add(entry);
            }
        }
        if (current != null) {
            out.add(loopEntry(current, members, depth, seen));
        }
        return out;
    }

    private static Map<String, Object> loopEntry(
            String loop, List<Map<String, Object>> members, int depth, Map<String, Integer> seen) {
        int times = seen.merge(loop, 1, Integer::sum);
        String ref = times == 1 ? loop : loop + "_" + times;
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("name", ref);
        entry.put("taskReferenceName", ref);
        entry.put("type", "DO_WHILE");
        entry.put("inputParameters", new LinkedHashMap<>());
        // the code decides whether it goes round again, as it decides its ifs
        entry.put("loopCondition", "false");
        Map<String, Object> metadata = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> first = (Map<String, Object>) members.get(0).get("metadata");
        metadata.put(Entries.LANE, first.get(Entries.LANE));
        if (first.get("site") != null) {
            metadata.put("site", first.get("site"));
        }
        metadata.put("loop", loop);
        if (depth > 0) {
            metadata.put("loops", loopsOf(members.get(0)).subList(0, depth));
        }
        entry.put("metadata", metadata);
        entry.put("loopOver", group(members, depth + 1, seen));
        return entry;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> withGroupedChildren(
            Map<String, Object> entry, int depth, Map<String, Integer> seen) {
        Map<String, Object> copy = new LinkedHashMap<>(entry);
        if (entry.get("forkTasks") instanceof List<?> branches) {
            List<List<Map<String, Object>>> grouped = new ArrayList<>();
            for (Object b : branches) {
                grouped.add(group((List<Map<String, Object>>) b, depth, seen));
            }
            copy.put("forkTasks", grouped);
        }
        if (entry.get("decisionCases") instanceof Map<?, ?> cases) {
            Map<String, Object> grouped = new LinkedHashMap<>();
            cases.forEach((k, v) -> grouped.put(String.valueOf(k), group((List<Map<String, Object>>) v, depth, seen)));
            copy.put("decisionCases", grouped);
        }
        if (entry.get("defaultCase") instanceof List<?> otherwise) {
            copy.put("defaultCase", group((List<Map<String, Object>>) otherwise, depth, seen));
        }
        if (entry.get("loopOver") instanceof List<?> body) {
            copy.put("loopOver", group((List<Map<String, Object>>) body, depth, seen));
        }
        return copy;
    }

}
