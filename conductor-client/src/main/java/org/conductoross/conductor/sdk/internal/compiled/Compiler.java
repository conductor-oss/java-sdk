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

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.internal.CodeReader;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refusal;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;

/**
 * Compiles a {@code @Workflow} method into a regular workflow definition, which the server runs
 * with no code host: the method's calls are its tasks and its decisions SWITCHes. The language is
 * closed: a method that needs anything only Java could compute is refused, with the line and what
 * to do instead. See {@code docs/compiled-workflows.md} and {@code design/native-workflows/compiled.md}.
 */
public final class Compiler {

    /** Changes when what the compiler writes changes: part of the code's hash. */
    static final String VERSION = "4";

    private Compiler() {}

    /** A compiled workflow: its definition, which the server runs with no host of this code. */
    public static final class Compiled {
        public final WorkflowSpec spec;
        public final Map<String, Object> definition;
        public final String hash;
        /** The entries of the language's specification ({@link Language}) the workflow's code was admitted by. */
        public final Set<String> admittedBy;
        /** Of those, the JDK calls the compiler wrote for the server: made on run-time values, not computed on constants. */
        public final Set<String> translated;
        /** The constructs of the specification ({@link Spec}) the workflow is made of: those its entries are read as. */
        public final Set<String> reads;

        Compiled(WorkflowSpec spec, Map<String, Object> definition, String hash, Set<String> admittedBy, Set<String> translated,
                Set<String> reads) {
            this.spec = spec;
            this.definition = definition;
            this.hash = hash;
            this.admittedBy = admittedBy;
            this.translated = translated;
            this.reads = reads;
        }
    }

    /**
     * Compiles, or throws {@link CompileRefusal} with every place whose code is not in the compiled
     * workflow language: what its specification ({@link Language}) does not admit.
     */
    public static Compiled compile(WorkflowSpec spec) {
        return compile(spec, Language.get());
    }

    /** Compiles against a given specification: the compiler accepts what it admits, and nothing else. */
    public static Compiled compile(WorkflowSpec spec, Language language) {
        List<Refusal> refusals = preflight(spec);
        if (!refusals.isEmpty()) {
            throw new CompileRefusal(spec.name, refusals);
        }
        String hash = hash(spec);
        Evaluator ev = new Evaluator(spec, spec.newInstance(), language);
        List<Map<String, Object>> tasks;
        try {
            ev.admit(ev.language.form("program.method"), spec.type.getSimpleName() + "." + spec.method.getName(), "a compiled workflow");
            tasks = ev.compile();
        } catch (Refused r) {
            throw new CompileRefusal(spec.name, List.of(r.refusal));
        } catch (RuntimeException | StackOverflowError e) {
            Refused inside = Refused.within(e);
            if (inside != null) {
                throw new CompileRefusal(spec.name, List.of(inside.refusal));
            }
            // the compiler's own failure is a refusal too: the workflow is not hosted on a guess
            String self = spec.type.getSimpleName() + "." + spec.method.getName();
            CompileRefusal refusal = new CompileRefusal(spec.name, List.of(new Refusal(ev.siteNow() != null ? ev.siteNow() : self,
                    "the compiler could not read this code (an internal error: " + e + ")",
                    "keep this workflow native, and report it")));
            refusal.initCause(e); // the trace, for the report
            throw refusal;
        }
        Map<String, Object> def = new LinkedHashMap<>();
        def.put("name", spec.name);
        def.put("version", spec.version);
        def.put("description", spec.description.isBlank()
                ? "Compiled from " + spec.type.getSimpleName() + "." + spec.method.getName()
                : spec.description);
        def.put("schemaVersion", 2);
        def.put("ownerEmail", spec.ownerEmail);
        if (spec.timeoutSeconds > 0) {
            def.put("timeoutSeconds", spec.timeoutSeconds);
            def.put("timeoutPolicy", "TIME_OUT_WF");
        } else {
            def.put("timeoutSeconds", 0);
        }
        if (!spec.failureWorkflow.isBlank()) {
            def.put("failureWorkflow", spec.failureWorkflow);
            if (spec.failureWorkflowVersion > 0) {
                def.put("failureWorkflowVersion", spec.failureWorkflowVersion);
            }
        }
        Map<String, Object> meta = new LinkedHashMap<>();
        String className = spec.type.getCanonicalName() != null ? spec.type.getCanonicalName() : spec.type.getName();
        meta.put("class", spec.type.getName());
        meta.put("method", spec.method.getName());
        meta.put("source", className + "#" + spec.method.getName());
        meta.put("hash", hash);
        meta.put("language", language.version());
        // the specification, and the constructs of it the workflow is made of
        meta.put("spec", language.spec().version());
        meta.put("reads", List.copyOf(language.reads(ev.used)));
        // the native engine numbers a ref by the calls of the run (base, base_2, ...), the graph by
        // all of its arms: a failure is told with the run's own numbering
        meta.put("refs", ev.nativeBases);
        def.put("metadata", Map.of("compiled", meta));
        def.put("inputParameters", inputParameters(spec));
        def.put("tasks", tasks);
        def.put("outputParameters", ev.outputParameters == null ? new LinkedHashMap<>() : ev.outputParameters);
        return new Compiled(spec, def, hash, java.util.Collections.unmodifiableSet(ev.used),
                java.util.Collections.unmodifiableSet(ev.translated), java.util.Collections.unmodifiableSet(language.reads(ev.used)));
    }

    /** What has no graph form yet, read from the code before compiling. */
    static List<Refusal> preflight(WorkflowSpec spec) {
        List<Refusal> out = new ArrayList<>();
        String binary = spec.method.getDeclaringClass().getName();
        String self = binary.substring(binary.lastIndexOf('.') + 1) + "." + spec.method.getName();
        if (spec.hasHandlers()) {
            out.add(new Refusal(self, "signal, update and query handlers are not compiled yet", "keep this workflow native"));
        }
        if (!spec.variables.isEmpty()) {
            out.add(new Refusal(self, "@Variable fields are not compiled yet", "keep this workflow native"));
        }
        List<CodeReader.Step> steps;
        try {
            steps = CodeReader.read(spec.method);
        } catch (RuntimeException e) {
            out.add(new Refusal(self, "the code cannot be read: " + e.getMessage(), null));
            return out;
        }
        String method = spec.method.getName();
        for (CodeReader.Step step : flatten(steps)) {
            String site = step.site();
            switch (step) {
                case CodeReader.InLoops l -> out.add(new Refusal(site, "a loop that calls a task or the server is not compiled yet",
                        "keep this workflow native"));
                case CodeReader.Loop l -> {
                    if (!l.perItem()) {
                        out.add(new Refusal(site, "repeatUntil is not compiled yet", "keep this workflow native"));
                    }
                }
                case CodeReader.Call c -> {
                    String where = site == null ? "" : site.substring(site.indexOf('.') + 1, site.lastIndexOf(':'));
                    if (site != null && !where.equals(method) && !where.startsWith("lambda$")) {
                        out.add(new Refusal(site, "a helper method that calls a task or the server is not compiled yet",
                                "call the task from the workflow method"));
                    }
                }
                default -> {}
            }
        }
        for (CodeReader.RawSource raw : CodeReader.rawSources(spec.method)) {
            out.add(new Refusal(raw.site(), "reads " + raw.call() + ", which differs every time the code runs",
                    "use " + raw.replacement() + " in a native workflow, or pass the value as input"));
        }
        return out;
    }

    private static List<CodeReader.Step> flatten(List<CodeReader.Step> steps) {
        List<CodeReader.Step> out = new ArrayList<>();
        for (CodeReader.Step s : steps) {
            out.add(s);
            switch (s) {
                case CodeReader.Decision d -> {
                    d.cases().values().forEach(c -> out.addAll(flatten(c)));
                    out.addAll(flatten(d.otherwise()));
                }
                case CodeReader.InLoops l -> out.addAll(flatten(l.steps()));
                default -> {}
            }
        }
        return out;
    }

    /** The code's identity: the workflow class's bytecode and the compiler's version. */
    static String hash(WorkflowSpec spec) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(VERSION.getBytes(StandardCharsets.UTF_8));
            md.update(Language.get().version().getBytes(StandardCharsets.UTF_8));
            md.update(Spec.get().version().getBytes(StandardCharsets.UTF_8));
            for (Class<?> c = spec.type; c != null && c != Object.class; c = c.getSuperclass()) {
                md.update(bytes(c));
            }
            if (spec.method.getDeclaringClass() != spec.type) {
                md.update(bytes(spec.method.getDeclaringClass()));
            }
            md.update(spec.method.getName().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] bytes(Class<?> c) {
        String resource = c.getName().replace('.', '/') + ".class";
        ClassLoader loader = c.getClassLoader() == null ? ClassLoader.getSystemClassLoader() : c.getClassLoader();
        try (InputStream in = loader.getResourceAsStream(resource)) {
            return in == null ? new byte[0] : in.readAllBytes();
        } catch (IOException e) {
            return new byte[0];
        }
    }

    /** The workflow method's input names, as the native definition lists them. */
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

}
