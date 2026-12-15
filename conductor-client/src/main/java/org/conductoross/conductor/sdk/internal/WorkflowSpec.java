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
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
        this.name = wf.name().isBlank() ? snake(method.getName()) : wf.name();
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
        return new WorkflowSpec(method.getDeclaringClass(), method);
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
     * Sets each variable to its value in {@code values}. A variable that already holds that value
     * keeps its object, and a collection or map that holds another value is refilled in place: code
     * paused in the middle of an expression may have read the object already, as {@code
     * log.add(tasks.echo(..))} reads {@code log} before the task call, and its write must land in
     * the variable.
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
                            if (current != null && Objects.equals(Json.plain(current), Json.plain(restored))) {
                                return;
                            }
                            if (!refilled(current, restored)) {
                                f.set(instance, restored);
                            }
                        } catch (IllegalAccessException e) {
                            throw new IllegalStateException(e);
                        }
                    }
                });
    }

    /** Whether {@code current} now holds what {@code restored} holds: false for an unmodifiable one. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static boolean refilled(Object current, Object restored) {
        try {
            if (current instanceof Collection c && restored instanceof Collection r) {
                c.clear();
                c.addAll(r);
                return true;
            }
            if (current instanceof Map m && restored instanceof Map r) {
                m.clear();
                m.putAll(r);
                return true;
            }
        } catch (UnsupportedOperationException e) {
            return false;
        }
        return false;
    }

    static String snake(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }
}
