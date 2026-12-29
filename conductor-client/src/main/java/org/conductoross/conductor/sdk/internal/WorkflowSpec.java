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

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Query;
import org.conductoross.conductor.sdk.Schedule;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Update;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workflow;

/** Everything the SDK reads from a class with a {@link Workflow} method. */
public final class WorkflowSpec {

    public final Class<?> type;
    public final Method method;
    public final String name;
    public final int version;
    public final String ownerEmail;
    public final String description;
    public final long timeoutSeconds;
    public final String failureWorkflow;
    public final int failureWorkflowVersion;
    public final List<Schedule> schedules = new ArrayList<>();
    public final Map<String, Field> variables = new LinkedHashMap<>();
    public final Map<String, Method> signals = new LinkedHashMap<>();
    public final Map<String, Method> updates = new LinkedHashMap<>();
    public final Map<String, Method> queries = new LinkedHashMap<>();
    private Supplier<Object> factory;
    private volatile List<StartedDefinition.Step> graph;

    /**
     * Whether this workflow runs compiled: its annotation, unless {@code
     * conductor.workflow.<name>.compiled}, else {@code conductor.workflow.all.compiled}, says
     * otherwise. One answer for the host, {@code Conductor.register}, {@code definitions} and tests.
     */
    public boolean compiled(Function<String, String> settings) {
        for (String key : List.of("conductor.workflow." + name + ".compiled", "conductor.workflow.all.compiled")) {
            String value = settings.apply(key);
            if (value != null && !value.isBlank()) {
                return Boolean.parseBoolean(value.trim());
            }
        }
        return method.getAnnotation(Workflow.class).compiled();
    }

    /**
     * @param type the workflow class: the one hosted and made, which may inherit {@code method}
     *     from a superclass
     */
    private WorkflowSpec(Class<?> type, Method method) {
        Workflow wf = method.getAnnotation(Workflow.class);
        this.type = type;
        this.method = method;
        method.setAccessible(true);
        this.name = nameOf(method);
        this.version = wf.version();
        this.ownerEmail = wf.ownerEmail();
        this.description = wf.description();
        this.timeoutSeconds = wf.timeout().isBlank() ? 0 : Duration.parse(wf.timeout()).toSeconds();
        this.failureWorkflow = wf.failureWorkflow();
        this.failureWorkflowVersion = wf.failureWorkflowVersion();
        schedules.addAll(List.of(method.getAnnotationsByType(Schedule.class)));
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                Variable v = f.getAnnotation(Variable.class);
                if (v != null) {
                    if (Modifier.isStatic(f.getModifiers()) || Modifier.isFinal(f.getModifiers())) {
                        throw new IllegalStateException(
                                "@Variable field " + f.getName() + " must be neither static nor final");
                    }
                    f.setAccessible(true);
                    variables.put(v.value().isBlank() ? f.getName() : v.value(), f);
                }
            }
        }
        // handlers of any visibility, the class's own before those it inherits
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                Signal s = m.getAnnotation(Signal.class);
                Update u = m.getAnnotation(Update.class);
                Query q = m.getAnnotation(Query.class);
                if (s != null || u != null || q != null) {
                    m.setAccessible(true);
                }
                if (s != null) {
                    signals.putIfAbsent(s.value().isBlank() ? m.getName() : s.value(), m);
                }
                if (u != null) {
                    updates.putIfAbsent(u.value().isBlank() ? m.getName() : u.value(), m);
                }
                if (q != null) {
                    queries.putIfAbsent(q.value().isBlank() ? m.getName() : q.value(), m);
                }
            }
        }
        // its no-argument constructor, or its only constructor with a task stub for each task class
        this.factory = () -> TaskStubs.newWorkflow(type, TaskStubs::unsupplied);
    }

    public static WorkflowSpec of(Method method) {
        if (method.getAnnotation(Workflow.class) == null) {
            throw new IllegalArgumentException(method + " is not annotated with @Workflow");
        }
        if (!Modifier.isPublic(method.getModifiers())) {
            throw notPublic(method);
        }
        return new WorkflowSpec(method.getDeclaringClass(), method);
    }

    private static IllegalArgumentException notPublic(Method method) {
        return new IllegalArgumentException(method.getDeclaringClass().getSimpleName() + "." + method.getName()
                + " is annotated @Workflow but is not public: make it public");
    }

    private static final Map<Method, WorkflowSpec> BY_METHOD = new ConcurrentHashMap<>();
    private static final Map<List<Object>, WorkflowSpec> BY_TYPE_AND_METHOD = new ConcurrentHashMap<>();

    /** The spec of a {@code @Workflow} method, made once per method. */
    public static WorkflowSpec forMethod(Method method) {
        return BY_METHOD.computeIfAbsent(method, WorkflowSpec::of);
    }

    /**
     * The spec of a {@code @Workflow} method as the class {@code type} has it: {@code type} itself,
     * or a subclass that inherits it. Made once per class and method.
     */
    public static WorkflowSpec forMethod(Class<?> type, Method method) {
        if (type == method.getDeclaringClass()) {
            return forMethod(method);
        }
        return BY_TYPE_AND_METHOD.computeIfAbsent(List.of(type, method), k -> {
            if (!method.getDeclaringClass().isAssignableFrom(type) || method.getAnnotation(Workflow.class) == null) {
                throw new IllegalArgumentException(type.getName() + " has no @Workflow method " + method.getName());
            }
            return new WorkflowSpec(type, method);
        });
    }

    /** All @Workflow methods of a class. */
    public static List<WorkflowSpec> of(Class<?> type) {
        // a @Workflow method that is not public is refused, not skipped: skipped, the class would
        // read as having no workflow, with the annotation right there
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getAnnotation(Workflow.class) != null && !Modifier.isPublic(m.getModifiers())) {
                    throw notPublic(m);
                }
            }
        }
        List<WorkflowSpec> specs = new ArrayList<>();
        for (Method m : type.getMethods()) {
            if (m.getAnnotation(Workflow.class) != null) {
                specs.add(new WorkflowSpec(type, m));
            }
        }
        if (specs.isEmpty()) {
            throw new IllegalArgumentException(type.getName() + " has no @Workflow method");
        }
        return specs;
    }

    /** The graph of this code, read once, as {@link StartedDefinition} compares it. */
    List<StartedDefinition.Step> graph() {
        if (graph == null) {
            graph = StartedDefinition.steps(GraphShape.withLoops(Replayer.discover(this)));
        }
        return graph;
    }

    /** The name a {@code @Workflow} method is registered with. */
    public static String nameOf(Method method) {
        Workflow workflow = method.getAnnotation(Workflow.class);
        if (workflow == null) {
            throw new IllegalArgumentException(method.getDeclaringClass().getSimpleName() + "." + method.getName()
                    + " is not a @Workflow method");
        }
        String value = workflow.value();
        String name = workflow.name();
        if (!value.isBlank() && !name.isBlank() && !value.equals(name)) {
            throw new IllegalArgumentException(method.getDeclaringClass().getSimpleName() + "." + method.getName()
                    + " names its workflow twice, as \"" + value + "\" and as name = \"" + name + "\": give one");
        }
        String given = !value.isBlank() ? value : name;
        return given.isBlank() ? snake(method.getName()) : given;
    }

    public void factory(Supplier<Object> factory) {
        this.factory = factory;
    }

    public Object newInstance() {
        Object instance = factory.get();
        TaskStubs.check(instance);
        return instance;
    }

    public String codeTaskName() {
        return name + ".v" + version + ".code";
    }

    public boolean hasHandlers() {
        return !signals.isEmpty() || !updates.isEmpty() || !queries.isEmpty();
    }

    public Method handler(String kind, String handlerName) {
        Map<String, Method> handlers =
                switch (kind) {
                    case "signal" -> signals;
                    case "update" -> updates;
                    case "query" -> queries;
                    default -> Map.of();
                };
        Method m = handlers.get(handlerName);
        if (m == null) {
            throw new IllegalArgumentException("no @" + kind + " handler named " + handlerName + " on " + type.getSimpleName());
        }
        return m;
    }

    // ------------------------------------------------------------------ input and variables

    /** Workflow input from method arguments: a single object parameter is the input itself. */
    public static Map<String, Object> encodeInput(Method method, Object[] args) {
        if (method.getParameterCount() == 1 && !Json.isWrapped(method.getGenericParameterTypes()[0])) {
            return Json.map(args[0]);
        }
        String[] names = MethodRefs.parameterNames(method);
        Map<String, Object> input = new LinkedHashMap<>();
        for (int i = 0; i < names.length; i++) {
            input.put(names[i], Json.plain(args[i]));
        }
        return input;
    }

    /**
     * The input of an execution of {@code method} called with {@code args}: by parameter name, or
     * the argument itself for a single object parameter. A missing single argument is an empty
     * input. The count must be the method's own, so a method reference cannot reach a method of
     * another arity.
     */
    public static Map<String, Object> startInput(Method method, Object[] args) {
        if (args.length != method.getParameterCount()) {
            throw new IllegalArgumentException(method.getDeclaringClass().getSimpleName() + "." + method.getName()
                    + " takes " + method.getParameterCount() + " argument(s), not " + args.length);
        }
        if (args.length == 0 || (args.length == 1 && args[0] == null)) {
            return new LinkedHashMap<>();
        }
        return encodeInput(method, args);
    }

    public static Object[] decodeInput(Method method, Map<String, Object> input) {
        if (method.getParameterCount() == 0) {
            return new Object[0];
        }
        if (method.getParameterCount() == 1 && !Json.isWrapped(method.getGenericParameterTypes()[0])) {
            return new Object[] {Json.convert(input == null ? Map.of() : input, method.getGenericParameterTypes()[0])};
        }
        String[] names = MethodRefs.parameterNames(method);
        Object[] args = new Object[names.length];
        for (int i = 0; i < names.length; i++) {
            Object v = input == null ? null : input.get(names[i]);
            args[i] = v == null && method.getParameterTypes()[i].isPrimitive()
                    ? Json.convert(0, method.getGenericParameterTypes()[i])
                    : Json.convert(v, method.getGenericParameterTypes()[i]);
        }
        return args;
    }

    public Map<String, Object> captureVariables(Object instance) {
        Map<String, Object> vars = new LinkedHashMap<>();
        variables.forEach(
                (n, f) -> {
                    try {
                        vars.put(n, Json.plain(f.get(instance)));
                    } catch (IllegalAccessException e) {
                        throw new IllegalStateException(e);
                    }
                });
        return vars;
    }

    /** Only the variables this class declares, from a map of workflow variables. */
    public Map<String, Object> captureVariablesOf(Map<String, Object> values) {
        Map<String, Object> vars = new LinkedHashMap<>();
        for (String n : variables.keySet()) {
            if (values.containsKey(n)) {
                vars.put(n, values.get(n));
            }
        }
        return vars;
    }

    /**
     * Sets each variable to its value in {@code values}, keeping the objects the code may hold.
     * Code paused in the middle of an expression has read its receiver already, as {@code
     * log.add(tasks.echo(..))} reads {@code log} before the task call, and its write must land in
     * the variable. So a restore changes what the objects hold, and replaces an object only where
     * it must:
     * <ul>
     *   <li>a variable that already has the value keeps its object, and all it refers to;
     *   <li>a map keeps its object, and so does the value of each key that stays;
     *   <li>an object with fields keeps its object, and so does what each field that is one of its
     *       JSON properties refers to. Its other fields are not part of the variable and are left
     *       as they are;
     *   <li>a list or a set keeps its object. Its elements have no name to follow them by: one whose
     *       value is as it was keeps its object, any other is new;
     *   <li>anything that cannot be changed in place (an unmodifiable collection, a record, a final
     *       field, a class of the JDK) is replaced where its value differs.
     * </ul>
     * Whatever was kept, every variable ends with the value restored: one that does not is replaced
     * whole. What the fields hold afterwards depends only on what they held before and on {@code
     * values}: code held in memory and code replayed from the top end with the same objects.
     */
    public void restoreVariables(Object instance, Map<String, Object> values) {
        if (values == null) {
            return;
        }
        variables.forEach(
                (n, f) -> {
                    if (values.containsKey(n)) {
                        try {
                            Object v = values.get(n);
                            if (v == null && f.getType().isPrimitive()) {
                                return;
                            }
                            Object current = f.get(instance);
                            Object restored = Json.convert(v, f.getGenericType());
                            if (sameValue(current, restored)) {
                                return;
                            }
                            Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
                            if (!restoredInPlace(current, restored, seen) || !sameValue(current, restored)) {
                                f.set(instance, restored);
                            }
                        } catch (IllegalAccessException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                });
    }

    /** Whether the two are the same as workflow variables, which is as JSON. */
    private static boolean sameValue(Object current, Object restored) {
        if (current == null || restored == null) {
            return current == restored;
        }
        if (current == restored || (isScalar(current) && current.equals(restored))) {
            return true;
        }
        try {
            return Objects.equals(Json.plain(current), Json.plain(restored));
        } catch (RuntimeException e) {
            return false; // not a value Jackson writes: restored's replaces it
        }
    }

    private static boolean isScalar(Object o) {
        return o instanceof String || o instanceof Number || o instanceof Boolean || o instanceof Character
                || o instanceof Enum;
    }

    /**
     * Makes {@code current} hold what {@code restored} holds, without replacing {@code current}.
     * False when it cannot be done, and then the caller puts {@code restored} in its place: what
     * was changed in {@code current} before the attempt failed does not matter.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean restoredInPlace(Object current, Object restored, Set<Object> seen) {
        if (current == null || restored == null) {
            return false;
        }
        if (!seen.add(current)) {
            // reached again, through a cycle or a second reference: the first visit restores it
            return true;
        }
        try {
            if (current instanceof Map m && restored instanceof Map r) {
                // by key, in restored's order: the value of a key that stays keeps its object
                Map<Object, Object> entries = new LinkedHashMap<>();
                for (Map.Entry<?, ?> e : ((Map<?, ?>) r).entrySet()) {
                    Object had = m.get(e.getKey());
                    boolean kept = had != null && (sameValue(had, e.getValue()) || restoredInPlace(had, e.getValue(), seen));
                    entries.put(e.getKey(), kept ? had : e.getValue());
                }
                m.clear();
                m.putAll(entries);
                return true;
            }
            if (current instanceof Collection c && restored instanceof Collection r) {
                // an element as it was keeps its object, each one once; any other is restored's
                Map<Object, Deque<Object>> had = new HashMap<>(); // by value, which is as JSON
                for (Object element : c) {
                    if (element != null && !isScalar(element)) {
                        had.computeIfAbsent(Json.plain(element), value -> new ArrayDeque<>()).add(element);
                    }
                }
                List<Object> elements = new ArrayList<>();
                for (Object element : r) {
                    Deque<Object> same = element == null || isScalar(element) ? null : had.get(Json.plain(element));
                    elements.add(same == null || same.isEmpty() ? element : same.poll());
                }
                c.clear();
                c.addAll(elements);
                return true;
            }
            if (current instanceof Map || current instanceof Collection || current.getClass() != restored.getClass()
                    || !hasFieldsToRestore(current.getClass())) {
                return false;
            }
            // The fields that are JSON properties, by name. A property kept in a field of another
            // name is not restored here: the caller finds the value differs, and replaces.
            if (!(Json.plain(current) instanceof Map<?, ?> has) || !(Json.plain(restored) instanceof Map<?, ?> gets)) {
                return false;
            }
            for (Class<?> c = current.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())
                            || !(has.containsKey(f.getName()) || gets.containsKey(f.getName()))) {
                        continue;
                    }
                    f.setAccessible(true);
                    Object had = f.get(current);
                    Object value = f.get(restored);
                    boolean kept = f.getType().isPrimitive()
                            ? Objects.equals(had, value)
                            : sameValue(had, value) || restoredInPlace(had, value, seen);
                    if (kept) {
                        continue;
                    }
                    if (Modifier.isFinal(f.getModifiers())) {
                        return false;
                    }
                    f.set(current, value);
                }
            }
            return true;
        } catch (ReflectiveOperationException | RuntimeException e) {
            // an unmodifiable collection, a class whose fields are closed to reflection
            return false;
        }
    }

    /** A class of the application, whose state is its fields: not the JDK's, nor an array or an enum. */
    private static boolean hasFieldsToRestore(Class<?> type) {
        if (type.isArray() || type.isEnum() || type.isPrimitive() || type.isSynthetic()) {
            return false;
        }
        String name = type.getName();
        return !name.startsWith("java.") && !name.startsWith("javax.") && !name.startsWith("jdk.");
    }

    static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }
}
