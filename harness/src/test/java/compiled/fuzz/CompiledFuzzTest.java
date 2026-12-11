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
package compiled.fuzz;

import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal;
import org.conductoross.conductor.sdk.internal.compiled.Compiler;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.client.http.ConductorClientRequest;
import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import compiled.fuzz.FuzzTypes.In;
import servertest.LiveServer;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Differential fuzzing of compiled workflows: random programs, each run native and compiled with
 * the same inputs on a server, must end alike (the same result, or the same failure) having called
 * the same tasks with the same inputs, in the same order. The native run is the specification.
 *
 * <pre>
 *   ./gradlew :harness:compiledFuzz -PfuzzSeed=7 -PfuzzPrograms=80 -PfuzzInputs=4 -PfuzzRaw=2
 * </pre>
 *
 * Each program's source is written to {@code build/fuzz/seed-<seed>/}, with a report of what
 * compiled, what was refused and why, and every difference found.
 */
@Tag("fuzz")
class CompiledFuzzTest {

    private static final Duration WAIT = Duration.ofMinutes(2);
    private static final ObjectMapper MAPPER = Json.MAPPER; // the mapper workers decode with

    @Test
    void compiledRunsEndAsNativeRunsDo() throws Exception {
        long seed = Long.getLong("fuzz.seed", 1);
        int programs = Integer.getInteger("fuzz.programs", 40);
        int typed = Integer.getInteger("fuzz.inputs", 4);
        int raw = Integer.getInteger("fuzz.raw", 2);
        Path dir = Path.of("build", "fuzz", "seed-" + seed).toAbsolutePath();
        Path src = dir.resolve("src");
        Path out = dir.resolve("classes");
        Files.createDirectories(src.resolve("compiled/fuzz/gen"));
        Files.createDirectories(out);

        // 1. programs, compiled by javac
        Map<Integer, Generator> generators = new TreeMap<>();
        List<Path> files = new ArrayList<>();
        // -PfuzzOnly=3,17: only those programs of the seed, to look at one again
        String only = System.getProperty("fuzz.only");
        List<Integer> indexes = new ArrayList<>();
        if (only != null && !only.isBlank()) {
            for (String i : only.split(",")) {
                indexes.add(Integer.parseInt(i.trim()));
            }
        } else {
            for (int i = 0; i < programs; i++) {
                indexes.add(i);
            }
        }
        Files.createDirectories(dir.resolve("definitions"));
        for (int i : indexes) {
            Generator g = new Generator(seed, i);
            Path file = src.resolve("compiled/fuzz/gen/" + g.className() + ".java");
            Files.writeString(file, g.program());
            generators.put(i, g);
            files.add(file);
        }
        List<String> report = new ArrayList<>();
        javac(files, out, report);

        // 2. the SDK's compiler: compiled, refused (why), or crashed
        URLClassLoader loader = new URLClassLoader(new URL[] {out.toUri().toURL()}, getClass().getClassLoader());
        Map<Integer, Class<?>> accepted = new TreeMap<>();
        Map<String, Integer> refusals = new TreeMap<>();
        List<String> crashes = new ArrayList<>();
        for (Map.Entry<Integer, Generator> e : generators.entrySet()) {
            Class<?> type;
            try {
                type = Class.forName("compiled.fuzz.gen." + e.getValue().className(), true, loader);
            } catch (ClassNotFoundException notCompiled) {
                continue;
            }
            WorkflowSpec spec = WorkflowSpec.of(type).stream()
                    .filter(s -> s.name.equals(e.getValue().compiledName())).findFirst().orElseThrow();
            try {
                Compiler.Compiled c = Compiler.compile(spec);
                Files.writeString(dir.resolve("definitions/P" + e.getKey() + ".json"),
                        MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(c.definition));
                accepted.put(e.getKey(), type);
            } catch (CompileRefusal r) {
                String reason = String.valueOf(r.refusals().get(0)).replaceAll("^.*?:\\d+[: ]*", "")
                        .replaceAll("\\bv\\d+\\b", "v").replaceAll("\"[^\"]*\"", "\"…\"");
                refusals.merge(reason.length() > 140 ? reason.substring(0, 140) : reason, 1, Integer::sum);
            } catch (RuntimeException | Error crash) {
                crashes.add("P" + e.getKey() + ": " + crash);
                crash.printStackTrace();
            }
        }
        report.add("programs " + indexes.size() + ", compiled " + accepted.size() + ", crashed " + crashes.size());
        refusals.forEach((k, v) -> report.add(String.format("  refused %3d  %s", v, k)));
        crashes.forEach(c -> report.add("  CRASH " + c));

        // 3. each accepted program, native and compiled, with the same inputs
        List<String> differences = new ArrayList<>();
        int compared = 0;
        if (!accepted.isEmpty()) {
            LiveServer server = LiveServer.own();
            try (LiveServer.Hosted hosted = server.conductor()) {
                Conductor conductor = hosted.conductor();
                Class<?>[] types = accepted.values().toArray(Class<?>[]::new);
                conductor.workflows(types)
                        .settings(key -> key.endsWith(".threadCount") ? "2" : System.getProperty(key))
                        .tasks(new FuzzTypes.Tasks())
                        .start();
                hosted.awaitDefinitions(types);

                List<Object[]> runs = new ArrayList<>();
                for (Map.Entry<Integer, Class<?>> e : accepted.entrySet()) {
                    Class<?> type = e.getValue();
                    Generator g = generators.get(e.getKey());
                    for (In in : Generator.inputs(seed, e.getKey(), typed)) {
                        WorkflowHandle<?> n = (WorkflowHandle<?>) type.getMethod("startNative", Conductor.class, In.class)
                                .invoke(null, conductor, in);
                        WorkflowHandle<?> c = (WorkflowHandle<?>) type.getMethod("startCompiled", Conductor.class, In.class)
                                .invoke(null, conductor, in);
                        runs.add(new Object[] {e.getKey(), String.valueOf(in), n, c});
                    }
                    for (Map<String, Object> in : Generator.rawInputs(seed, e.getKey(), raw)) {
                        WorkflowHandle<?> n = (WorkflowHandle<?>) type.getMethod("attachNative", Conductor.class, String.class)
                                .invoke(null, conductor, startRaw(hosted, g.nativeName(), in));
                        WorkflowHandle<?> c = (WorkflowHandle<?>) type.getMethod("attachCompiled", Conductor.class, String.class)
                                .invoke(null, conductor, startRaw(hosted, g.compiledName(), in));
                        runs.add(new Object[] {e.getKey(), "raw " + in, n, c});
                    }
                }
                for (Object[] run : runs) {
                    WorkflowHandle<?> n = (WorkflowHandle<?>) run[2];
                    WorkflowHandle<?> c = (WorkflowHandle<?>) run[3];
                    String no = outcome(n);
                    String co = outcome(c);
                    List<String> nc = calls(hosted, n.workflowId());
                    List<String> cc = calls(hosted, c.workflowId());
                    if (no.startsWith("result ") && no.equals(co)) {
                        // and the output as the server holds it, which other clients read: Java
                        // reads a number 1 as true, another client does not
                        Object nr = rawOutput(hosted, n.workflowId());
                        Object cr = rawOutput(hosted, c.workflowId());
                        if (!java.util.Objects.equals(nr, cr)) {
                            no += "; output " + nr;
                            co += "; output " + cr;
                        }
                    }
                    compared++;
                    if (!no.equals(co) || !nc.equals(cc)) {
                        differences.add("P" + run[0] + " with " + run[1] + "\n  native   " + no + "\n  compiled " + co
                                + (nc.equals(cc) ? "" : "\n  native calls   " + nc + "\n  compiled calls " + cc)
                                + "\n  native " + n.workflowId() + ", compiled " + c.workflowId()
                                + "\n  compiled trace " + trace(hosted, c.workflowId()));
                    }
                }
            }
        }
        report.add("runs compared " + compared + ", different " + differences.size());
        report.addAll(differences);
        Files.writeString(dir.resolve("report.txt"), String.join("\n", report) + "\n");
        System.out.println(String.join("\n", report));
        assertTrue(crashes.isEmpty() && differences.isEmpty(), "see " + dir.resolve("report.txt"));
    }

    private static void javac(List<Path> files, Path out, List<String> report) throws IOException {
        JavaCompiler javac = ToolProvider.getSystemJavaCompiler();
        List<Path> remaining = new ArrayList<>(files);
        while (!remaining.isEmpty()) {
            DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
            try (StandardJavaFileManager fm = javac.getStandardFileManager(diagnostics, null, null)) {
                Iterable<? extends JavaFileObject> units = fm.getJavaFileObjectsFromPaths(remaining);
                boolean ok = javac.getTask(null, fm, diagnostics,
                        List.of("-d", out.toString(), "-cp", System.getProperty("java.class.path"), "-g", "-nowarn"), null,
                        units).call();
                if (ok) {
                    return;
                }
                List<Path> bad = new ArrayList<>();
                for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
                    if (d.getKind() == Diagnostic.Kind.ERROR && d.getSource() != null) {
                        Path p = Path.of(d.getSource().toUri());
                        if (!bad.contains(p)) {
                            bad.add(p);
                            report.add("  javac refused " + p.getFileName() + ":" + d.getLineNumber() + " " + d.getMessage(null));
                        }
                    }
                }
                if (bad.isEmpty()) {
                    throw new IllegalStateException("javac failed: " + diagnostics.getDiagnostics());
                }
                remaining.removeAll(bad);
            }
        }
    }

    private static String startRaw(LiveServer.Hosted hosted, String name, Map<String, Object> input) {
        return hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.POST)
                .path("/workflow/" + name).body(input).build(), new TypeReference<String>() {}).getData();
    }

    private static Object rawOutput(LiveServer.Hosted hosted, String workflowId) {
        return canonical(hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + workflowId).addQueryParam("includeTasks", "false").build(),
                new TypeReference<Map<String, Object>>() {}).getData().get("output"));
    }

    /**
     * A JSON value as two runs are compared on: keys in order, and no null entries in objects. The
     * native encoder leaves out null fields where the compiled graph writes them (compiled.md), and
     * an object's keys have no order; neither is a difference a client sees.
     */
    @SuppressWarnings("unchecked")
    private static Object canonical(Object v) {
        if (v instanceof Map<?, ?> m) {
            Map<String, Object> out = new java.util.TreeMap<>();
            m.forEach((k, x) -> {
                if (x != null) {
                    out.put(String.valueOf(k), canonical(x));
                }
            });
            return out;
        }
        if (v instanceof List<?> l) {
            return l.stream().map(CompiledFuzzTest::canonical).toList();
        }
        return v;
    }

    private static String outcome(WorkflowHandle<?> run) {
        try {
            return "result " + run.result(WAIT);
        } catch (RuntimeException e) {
            return "failed " + e.getMessage();
        }
    }

    /** Every task a run scheduled: ref, type, status, why it failed, and what a glue task answered. */
    @SuppressWarnings("unchecked")
    private static List<String> trace(LiveServer.Hosted hosted, String workflowId) {
        Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + workflowId).addQueryParam("includeTasks", "true").build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        List<String> out = new ArrayList<>();
        for (Map<String, Object> t : (List<Map<String, Object>>) wf.get("tasks")) {
            String line = t.get("referenceTaskName") + ":" + t.get("taskType") + ":" + t.get("status");
            if (t.get("reasonForIncompletion") != null) {
                line += "(" + t.get("reasonForIncompletion") + ")";
            }
            Map<String, Object> output = (Map<String, Object>) t.getOrDefault("outputData", Map.of());
            if (String.valueOf(t.get("referenceTaskName")).startsWith("glue") || output.containsKey("selectedCase")) {
                line += String.valueOf(output.containsKey("selectedCase") ? output.get("selectedCase") : output);
            }
            out.add(line.length() > 300 ? line.substring(0, 300) : line);
        }
        out.add("reason: " + wf.get("reasonForIncompletion"));
        return out;
    }

    private static final Map<String, Method> WORKERS = new HashMap<>();

    static {
        for (Method m : FuzzTypes.Tasks.class.getDeclaredMethods()) {
            WorkerTask w = m.getAnnotation(WorkerTask.class);
            if (w != null) {
                WORKERS.put(w.value(), m);
            }
        }
    }

    /** The worker calls of an execution, in order: each task's name, its inputs as its worker decodes them, how it ended. */
    @SuppressWarnings("unchecked")
    private static List<String> calls(LiveServer.Hosted hosted, String workflowId) {
        Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + workflowId).addQueryParam("includeTasks", "true").build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        List<String> out = new ArrayList<>();
        for (Map<String, Object> t : (List<Map<String, Object>>) wf.get("tasks")) {
            Method m = WORKERS.get(String.valueOf(t.get("taskDefName")));
            if (m == null) {
                continue;
            }
            Map<String, Object> input = (Map<String, Object>) t.getOrDefault("inputData", Map.of());
            Map<String, String> decoded = new LinkedHashMap<>();
            for (Parameter p : m.getParameters()) {
                String name = p.getAnnotation(InputParam.class).value();
                Object value = input.get(name);
                if (value == null && p.getType().isPrimitive()) {
                    value = p.getType() == boolean.class ? false : 0; // as the worker decodes a missing primitive
                }
                try {
                    decoded.put(name, MAPPER.writeValueAsString(canonical(MAPPER.convertValue(MAPPER.convertValue(value,
                            MAPPER.constructType(p.getParameterizedType())), Object.class))));
                } catch (IllegalArgumentException | tools.jackson.core.JacksonException e) {
                    decoded.put(name, "!undecodable " + value);
                }
            }
            out.add(t.get("taskDefName") + decoded.toString() + " " + t.get("status"));
        }
        return out;
    }
}
