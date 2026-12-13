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
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.TreeSet;

import org.conductoross.conductor.sdk.internal.CodeReader;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refusal;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.FieldVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

/**
 * Compiles a {@code @Workflow} method into a regular workflow definition, which the server runs
 * with no code host: the method's calls are its tasks, its decisions SWITCHes, and what only Java
 * can compute runs in glue tasks on a host with this code. See {@code design/native-workflows/compiled.md}.
 */
public final class Compiler {

    /** Changes when what the compiler writes changes: part of the code's hash. */
    static final String VERSION = "3";

    /** How long a glue task waits for a host with its build to poll it before it times out. */
    static final int GLUE_POLL_TIMEOUT_SECONDS = 300;

    private Compiler() {}

    /** A compiled workflow: the definition, and what a host needs to run its glue tasks. */
    public static final class Compiled {
        public final WorkflowSpec spec;
        public final Map<String, Object> definition;
        public final String hash;
        public final String glueType;
        public final List<String> notes;
        final Map<String, Evaluator.GluePoint> gluePoints;
        final Map<String, List<String>> siteRefs;
        final Map<String, org.conductoross.conductor.sdk.internal.Command> checks;

        Compiled(WorkflowSpec spec, Map<String, Object> definition, String hash, String glueType, List<String> notes,
                Map<String, Evaluator.GluePoint> gluePoints, Map<String, List<String>> siteRefs,
                Map<String, org.conductoross.conductor.sdk.internal.Command> checks) {
            this.spec = spec;
            this.definition = definition;
            this.hash = hash;
            this.glueType = glueType;
            this.notes = List.copyOf(notes);
            this.gluePoints = gluePoints;
            this.siteRefs = siteRefs;
            this.checks = checks;
        }

        /** Whether the definition has glue tasks, so a host with this code must poll for them. */
        public boolean hasGlue() {
            return !gluePoints.isEmpty() || !checks.isEmpty();
        }
    }

    /** Compiles, or throws {@link CompileRefusal} with every place that has no graph form yet. */
    public static Compiled compile(WorkflowSpec spec) {
        List<Refusal> refusals = preflight(spec);
        if (!refusals.isEmpty()) {
            throw new CompileRefusal(spec.name, refusals);
        }
        String hash = hash(spec);
        String glueType = spec.name + ".v" + spec.version + ".glue." + hash.substring(0, 8);
        Evaluator ev = new Evaluator(spec, spec.newInstance(), glueType);
        List<Map<String, Object>> tasks;
        try {
            tasks = ev.compile();
        } catch (Refused r) {
            throw new CompileRefusal(spec.name, List.of(r.refusal));
        }
        inlineGlueDefinitions(tasks, glueType);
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
        meta.put("glueTask", glueType);
        // the native engine numbers a ref by the calls of the run (base, base_2, ...), the graph by
        // all of its arms: a failure is told with the run's own numbering
        meta.put("refs", ev.nativeBases);
        def.put("metadata", Map.of("compiled", meta));
        def.put("inputParameters", inputParameters(spec));
        def.put("tasks", tasks);
        def.put("outputParameters", ev.outputParameters == null ? new LinkedHashMap<>() : ev.outputParameters);
        return new Compiled(spec, def, hash, glueType, ev.notes, ev.gluePoints, ev.siteRefs, ev.checks);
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
                case CodeReader.Loop l -> out.add(new Refusal(site, "forEach and repeatUntil are not compiled yet", "keep this workflow native"));
                case CodeReader.Fork f -> out.add(new Refusal(site, "async is not compiled yet", "keep this workflow native"));
                case CodeReader.FanOut f -> out.add(new Refusal(site, "fanOut is not compiled yet", "keep this workflow native"));
                case CodeReader.Wait w -> out.add(new Refusal(site, "join on async lanes is not compiled yet", "keep this workflow native"));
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

    /**
     * The code's identity: the compiler's version, the method, and the bytecode of every class its glue can run. That
     * is the workflow class with its superclasses, and each class they reach that is built with them: helpers,
     * records, nested classes and task classes. A change to any of these gives a new glue type, so a run started on
     * one build is never served by another.
     */
    static String hash(WorkflowSpec spec) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(VERSION.getBytes(StandardCharsets.UTF_8));
            for (Map.Entry<String, byte[]> c : code(spec).entrySet()) {
                md.update(c.getKey().getBytes(StandardCharsets.UTF_8));
                md.update(c.getValue());
            }
            md.update(spec.method.getName().getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The JDK's classes: never part of the workflow's build, even when a jar ships them. */
    private static final List<String> JDK = List.of("java/", "javax/", "jdk/", "sun/", "com/sun/");

    /**
     * The workflow class, its superclasses, and the classes they reach in the jar or directory the workflow class
     * comes from, by internal name in sorted order. Libraries, the SDK among them, come from jars of their own.
     */
    private static SortedMap<String, byte[]> code(WorkflowSpec spec) {
        ClassLoader loader = spec.type.getClassLoader() == null
                ? ClassLoader.getSystemClassLoader()
                : spec.type.getClassLoader();
        String home = root(loader, internalName(spec.type));
        SortedMap<String, byte[]> out = new TreeMap<>();
        Set<String> seen = new HashSet<>();
        Deque<String> next = new ArrayDeque<>();
        for (Class<?> c = spec.type; c != null && c != Object.class; c = c.getSuperclass()) {
            next.add(internalName(c));
        }
        next.add(internalName(spec.method.getDeclaringClass()));
        int seeds = next.size();
        while (!next.isEmpty()) {
            String name = next.poll();
            boolean own = seeds-- > 0;
            if (!seen.add(name) || (!own && !followed(loader, home, name))) {
                continue;
            }
            byte[] b = bytes(loader, name);
            out.put(name, b);
            if (b.length > 0) {
                next.addAll(references(b));
            }
        }
        return out;
    }

    private static boolean followed(ClassLoader loader, String home, String name) {
        for (String jdk : JDK) {
            if (name.startsWith(jdk)) {
                return false;
            }
        }
        return home != null && home.equals(root(loader, name));
    }

    /** The jar or directory a class's bytecode comes from, or null when the loader has none. */
    private static String root(ClassLoader loader, String name) {
        String resource = name + ".class";
        URL url = loader.getResource(resource);
        if (url == null) {
            return null;
        }
        String s = url.toString();
        return s.endsWith(resource) ? s.substring(0, s.length() - resource.length()) : s;
    }

    private static String internalName(Class<?> c) {
        return c.getName().replace('.', '/');
    }

    /** The classes a class's code names: its supertypes, member types, and what its methods use. */
    private static Set<String> references(byte[] bytes) {
        Set<String> out = new TreeSet<>();
        new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String signature, String superName,
                    String[] interfaces) {
                add(superName);
                if (interfaces != null) {
                    for (String i : interfaces) {
                        add(i);
                    }
                }
            }

            @Override
            public FieldVisitor visitField(int access, String name, String descriptor, String signature, Object value) {
                type(Type.getType(descriptor));
                return null;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature,
                    String[] exceptions) {
                type(Type.getMethodType(descriptor));
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        add(type);
                    }

                    @Override
                    public void visitFieldInsn(int opcode, String owner, String name, String descriptor) {
                        add(owner);
                        type(Type.getType(descriptor));
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String name, String descriptor,
                            boolean isInterface) {
                        add(owner);
                        type(Type.getMethodType(descriptor));
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String name, String descriptor, Handle bsm, Object... args) {
                        type(Type.getMethodType(descriptor));
                        constant(bsm);
                        for (Object a : args) {
                            constant(a);
                        }
                    }

                    @Override
                    public void visitLdcInsn(Object value) {
                        constant(value);
                    }

                    @Override
                    public void visitMultiANewArrayInsn(String descriptor, int dims) {
                        type(Type.getType(descriptor));
                    }

                    @Override
                    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                        add(type);
                    }
                };
            }

            private void constant(Object value) {
                if (value instanceof Type t) {
                    type(t);
                } else if (value instanceof Handle h) {
                    add(h.getOwner());
                    type(h.getDesc().startsWith("(") ? Type.getMethodType(h.getDesc()) : Type.getType(h.getDesc()));
                }
            }

            private void type(Type t) {
                switch (t.getSort()) {
                    case Type.ARRAY -> type(t.getElementType());
                    case Type.OBJECT -> add(t.getInternalName());
                    case Type.METHOD -> {
                        type(t.getReturnType());
                        for (Type a : t.getArgumentTypes()) {
                            type(a);
                        }
                    }
                    default -> {}
                }
            }

            private void add(String name) {
                if (name != null) {
                    out.add(name.startsWith("[") ? Type.getType(name).getElementType().getInternalName() : name);
                }
            }
        }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        return out;
    }

    private static byte[] bytes(ClassLoader loader, String name) {
        try (InputStream in = loader.getResourceAsStream(name + ".class")) {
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

    /** Glue tasks carry their definition: retried when a host dies, never when the Java throws. */
    private static void inlineGlueDefinitions(List<Map<String, Object>> tasks, String glueType) {
        Entries.forEachEntry(tasks, e -> {
            if (glueType.equals(e.get("name")) && !e.containsKey("taskDefinition")) {
                Map<String, Object> td = new LinkedHashMap<>();
                td.put("name", glueType);
                td.put("retryCount", 3);
                td.put("retryLogic", "EXPONENTIAL_BACKOFF");
                td.put("retryDelaySeconds", 1);
                td.put("timeoutSeconds", 0);
                td.put("responseTimeoutSeconds", 120);
                // a run whose build no host runs any more: its glue task times out instead of waiting forever
                td.put("pollTimeoutSeconds", GLUE_POLL_TIMEOUT_SECONDS);
                td.put("timeoutPolicy", "RETRY");
                td.put("ownerEmail", "native@conductor.local");
                e.put("taskDefinition", td);
            }
        });
    }
}
