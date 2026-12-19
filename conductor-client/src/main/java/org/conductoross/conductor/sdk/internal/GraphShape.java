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
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The graph read from the code, in the shape of any workflow definition, and where in it each
 * entry the running code emits belongs.
 *
 * <p>The graph is what the execution diagram draws: {@code metadata.native.graph} of the definition
 * an execution started with, and the {@code tasks} of the registered definition. A Java loop or
 * {@code doWhile} is a DO_WHILE whose {@code loopOver} holds the steps of one pass, so the graph
 * draws as any definition does.
 *
 * <p>Each entry the code emits as it runs says which entry of that graph it runs, in {@code
 * metadata.graphRef}; with {@code metadata.passes}, the pass of each loop it ran in, that places
 * every task the execution ran on the graph.
 */
public final class GraphShape {

    /** The metadata key of the graph entry a run entry runs. */
    public static final String GRAPH_REF = "graphRef";

    /** Entries named after their reference, which a repeat numbers: their place is their site. */
    private static final Set<String> NAMED_BY_REFERENCE =
            Set.of("SWITCH", "FORK_JOIN", "FORK_JOIN_DYNAMIC", "JOIN", "DO_WHILE", "TERMINATE");

    private GraphShape() {}

    // ------------------------------------------------------------------ loops as DO_WHILE

    /**
     * The graph with its Java loops as DO_WHILE entries: consecutive entries in a loop become one
     * DO_WHILE named after it, holding them; an inner loop is a DO_WHILE inside its outer one. A
     * loop drawn again later (a helper with a loop, called twice) gets a reference of its own.
     */
    public static List<Map<String, Object>> withLoops(List<Map<String, Object>> entries) {
        List<Map<String, Object>> graph = group(entries, 0, new HashMap<>());
        Set<String> waitedLater = new HashSet<>();
        waitedFor(graph, waitedLater);
        dropJoinsInLoops(graph, waitedLater, false);
        Map<String, Map<String, Object>> byRef = new HashMap<>();
        index(graph, byRef);
        joinOnBranchEnds(graph, byRef);
        complete(graph);
        return graph;
    }

    /** The forks a JOIN after them waits for: the code joins their lanes there. */
    @SuppressWarnings("unchecked")
    private static void waitedFor(List<Map<String, Object>> entries, Set<String> out) {
        for (Map<String, Object> e : entries) {
            if (e.get("metadata") instanceof Map<?, ?> m && m.get("waitForFork") instanceof String fork) {
                out.add(fork);
            }
            children(e).forEach(c -> waitedFor(c, out));
        }
    }

    /**
     * A fork in a loop whose lanes the code joins after the loop has no JOIN in the loop: the
     * code's join after it is its JOIN, as the code reads.
     */
    private static void dropJoinsInLoops(List<Map<String, Object>> entries, Set<String> waitedLater, boolean inLoop) {
        for (int i = entries.size() - 1; i >= 0; i--) {
            Map<String, Object> e = entries.get(i);
            if (inLoop && i > 0 && "JOIN".equals(e.get("type"))
                    && e.get("metadata") instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("detached"))
                    && "FORK_JOIN".equals(entries.get(i - 1).get("type"))
                    && waitedLater.contains(String.valueOf(entries.get(i - 1).get("taskReferenceName")))) {
                entries.remove(i);
                continue;
            }
            boolean loop = "DO_WHILE".equals(e.get("type"));
            children(e).forEach(c -> dropJoinsInLoops(c, waitedLater, inLoop || loop));
        }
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

    // ------------------------------------------------------------------ run entries on the graph

    /** A graph's entries by where they are in the code, to tell which one an entry the code emits runs. */
    public static final class Index {
        private final Map<String, List<Placed>> byPlace = new HashMap<>();
        private final Map<String, Map<String, Object>> byRef = new HashMap<>();

        /** A graph entry, and the loops around it, outermost first. */
        private record Placed(Map<String, Object> entry, List<String> loops) {}

        private Index() {}

        /** The index of the graph in a definition's {@code metadata.native}; empty when it has none. */
        @SuppressWarnings("unchecked")
        public static Index of(Map<String, Object> definition) {
            Index index = new Index();
            if (definition != null
                    && definition.get("metadata") instanceof Map<?, ?> metadata
                    && metadata.get("native") instanceof Map<?, ?> nativeMeta
                    && nativeMeta.get("graph") instanceof List<?> graph) {
                index.add((List<Map<String, Object>>) graph, List.of());
            }
            return index;
        }

        @SuppressWarnings("unchecked")
        private void add(List<Map<String, Object>> entries, List<String> loops) {
            for (Map<String, Object> e : entries) {
                byRef.put(String.valueOf(e.get("taskReferenceName")), e);
                byPlace.computeIfAbsent(place(e), k -> new ArrayList<>()).add(new Placed(e, loops));
                if (e.get("forkTasks") instanceof List<?> branches) {
                    branches.forEach(b -> add((List<Map<String, Object>>) b, loops));
                }
                if (e.get("decisionCases") instanceof Map<?, ?> cases) {
                    cases.values().forEach(c -> add((List<Map<String, Object>>) c, loops));
                }
                if (e.get("defaultCase") instanceof List<?> otherwise) {
                    add((List<Map<String, Object>>) otherwise, loops);
                }
                if (e.get("loopOver") instanceof List<?> body) {
                    List<String> inside = loops;
                    if (e.get("metadata") instanceof Map<?, ?> m && m.get("loop") != null) {
                        inside = new ArrayList<>(loops);
                        inside.add(String.valueOf(m.get("loop")));
                    }
                    add((List<Map<String, Object>>) body, inside);
                }
            }
        }

        /** Where an entry is in the code: its site, type and, for a task, its name. */
        private static String place(Map<String, Object> e) {
            Object site = e.get("metadata") instanceof Map<?, ?> m ? m.get("site") : null;
            String type = String.valueOf(e.get("type"));
            // a fanOut runs as a dynamic fork and is drawn as a fork of the branch every item runs
            String kind = "FORK_JOIN_DYNAMIC".equals(type) ? "FORK_JOIN" : type;
            return site + "|" + kind + "|" + (NAMED_BY_REFERENCE.contains(type) ? "" : e.get("name"));
        }

        /** Whether the graph has an entry of this reference. */
        public boolean has(String ref) {
            return byRef.containsKey(ref);
        }

        /** Whether the graph has a JOIN of this reference that waits: one the code's join runs. */
        public boolean waits(String ref) {
            Map<String, Object> e = byRef.get(ref);
            return e != null && "JOIN".equals(e.get("type")) && !isDetached(e);
        }

        private static boolean isDetached(Map<String, Object> e) {
            return e.get("metadata") instanceof Map<?, ?> m && Boolean.TRUE.equals(m.get("detached"));
        }

        /**
         * Marks an entry the code emits, and those it holds, with the graph entry each runs, when
         * the graph has one at that place in the code. Of two at one place, the one in the same
         * loops; a preview is never run, and is not marked.
         */
        public void mark(Map<String, Object> entry) {
            mark(entry, null);
        }

        /**
         * As {@link #mark(Map)}, within the graph entry {@code within} that the entry holding this
         * one runs, when there is one: there an entry the code calls from elsewhere (a method
         * reference, a body the server runs) is found by its type and task.
         */
        @SuppressWarnings("unchecked")
        private void mark(Map<String, Object> entry, Map<String, Object> within) {
            if (byPlace.isEmpty() || !(entry.get("metadata") instanceof Map<?, ?> m)) {
                return;
            }
            Map<String, Object> metadata = (Map<String, Object>) m;
            if (Boolean.TRUE.equals(metadata.get("preview"))) {
                return;
            }
            if (!metadata.containsKey(GRAPH_REF)) {
                List<Placed> candidates = byPlace.getOrDefault(place(entry), List.of());
                Placed found = null;
                for (Placed p : candidates) {
                    if (p.loops().equals(loopsOf(entry))) {
                        found = p;
                        break;
                    }
                }
                if (found == null && candidates.size() == 1) {
                    found = candidates.get(0);
                }
                Map<String, Object> graphEntry = found != null ? found.entry() : within == null ? null : byKind(within, entry);
                // a JOIN that does not wait runs no JOIN the graph draws waiting: the code's join runs that
                if (graphEntry != null && !(isDetached(entry) && !isDetached(graphEntry))) {
                    metadata.put(GRAPH_REF, graphEntry.get("taskReferenceName"));
                }
            }
            Map<String, Object> runs = byRef.get(String.valueOf(metadata.get(GRAPH_REF)));
            for (List<Map<String, Object>> child : children(entry)) {
                child.forEach(c -> mark(c, runs != null ? runs : within));
            }
        }

        /** The one entry under {@code within} of the type and task of {@code entry}, or null. */
        private static Map<String, Object> byKind(Map<String, Object> within, Map<String, Object> entry) {
            List<Map<String, Object>> same = new ArrayList<>();
            for (List<Map<String, Object>> child : children(within)) {
                collect(child, entry, same);
            }
            return same.size() == 1 ? same.get(0) : null;
        }

        private static void collect(List<Map<String, Object>> entries, Map<String, Object> like, List<Map<String, Object>> out) {
            for (Map<String, Object> e : entries) {
                if (String.valueOf(e.get("type")).equals(String.valueOf(like.get("type")))
                        && String.valueOf(e.get("name")).equals(String.valueOf(like.get("name")))) {
                    out.add(e);
                }
                for (List<Map<String, Object>> child : children(e)) {
                    collect(child, like, out);
                }
            }
        }
    }
}
