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

import java.io.Serializable;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.MethodType;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.lang.reflect.RecordComponent;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.objectweb.asm.Handle;
import org.objectweb.asm.Type;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkflowInstanceIdInputParam;

import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * Resolves a serializable method reference to the {@link Method} it names. The JVM gives every
 * serializable lambda a {@code writeReplace} method returning a {@link SerializedLambda}, which
 * records the implementation class, method name and descriptor. Reflection only; no bytecode is
 * read or generated.
 */
public final class MethodRefs {

    private static final Map<Class<?>, Method> CACHE = new ConcurrentHashMap<>();

    private MethodRefs() {}

    public static Method resolve(Serializable ref) {
        return CACHE.computeIfAbsent(ref.getClass(), c -> doResolve(ref));
    }

    /**
     * The class a method reference such as {@code Impl::run} names: {@code Impl}, also when {@code
     * run} is declared in a superclass. The method's own class for anything else.
     */
    public static Class<?> receiver(Serializable ref) {
        Method method = resolve(ref);
        try {
            SerializedLambda lambda = serialized(ref);
            MethodType instantiated = MethodType.fromMethodDescriptorString(
                    lambda.getInstantiatedMethodType(), ref.getClass().getClassLoader());
            if (instantiated.parameterCount() > 0
                    && method.getDeclaringClass().isAssignableFrom(instantiated.parameterType(0))) {
                return instantiated.parameterType(0);
            }
        } catch (RuntimeException e) {
            // a type that cannot be loaded here: the method's own class
        }
        return method.getDeclaringClass();
    }

    /** The compiled method behind a serializable lambda or method reference. */
    public record Implementation(String owner, String name, String descriptor) {}

    public static Implementation implementation(Serializable ref) {
        SerializedLambda lambda = serialized(ref);
        return new Implementation(lambda.getImplClass(), lambda.getImplMethodName(), lambda.getImplMethodSignature());
    }

    /** The method a bytecode method handle names, or null when it cannot be loaded. */
    public static Method method(ClassLoader loader, Handle handle) {
        try {
            return find(loader, handle.getOwner(), handle.getName(), handle.getDesc());
        } catch (ReflectiveOperationException | TypeNotPresentException e) {
            return null;
        }
    }

    /** A method by its class's internal name, its name and descriptor: declared up the hierarchy, else public. */
    private static Method find(ClassLoader loader, String owner, String name, String descriptor)
            throws ReflectiveOperationException {
        Class<?> type = Class.forName(owner.replace('/', '.'), false, loader);
        Class<?>[] parameters = MethodType.fromMethodDescriptorString(descriptor, loader).parameterArray();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                return c.getDeclaredMethod(name, parameters);
            } catch (NoSuchMethodException ignored) {
                // keep looking up the hierarchy
            }
        }
        return type.getMethod(name, parameters);
    }

    static SerializedLambda serialized(Serializable ref) {
        try {
            Method writeReplace = ref.getClass().getDeclaredMethod("writeReplace");
            writeReplace.setAccessible(true);
            return (SerializedLambda) writeReplace.invoke(ref);
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("not a serializable method reference: " + ref, e);
        }
    }

    private static Method doResolve(Serializable ref) {
        SerializedLambda lambda = serialized(ref);
        String name = lambda.getImplMethodName();
        if (name.startsWith("lambda$")) {
            ClassLoader loader = ref.getClass().getClassLoader();
            int arity = Type.getArgumentTypes(lambda.getFunctionalInterfaceMethodSignature()).length;
            Method m = LambdaCalls.method(loader, lambda.getImplClass(), name, lambda.getImplMethodSignature(),
                    lambda.getImplMethodKind() == MethodHandleInfo.REF_invokeStatic, lambda.getCapturedArgCount(), arity);
            if (m == null) {
                throw new IllegalArgumentException("expected a method reference such as Tasks::method, or a lambda"
                        + " that only calls one method with its parameters in order, such as (Tasks t, String s) ->"
                        + " t.method(s); got a lambda that does more");
            }
            m.setAccessible(true);
            return m;
        }
        try {
            Method m = find(ref.getClass().getClassLoader(), lambda.getImplClass(), name, lambda.getImplMethodSignature());
            m.setAccessible(true);
            return m;
        } catch (ReflectiveOperationException e) {
            throw new IllegalArgumentException("cannot resolve method reference " + name, e);
        }
    }

    /** Parameter names, which need {@code -parameters} at compile time. */
    public static String[] parameterNames(Method method) {
        return names(method, false);
    }

    /**
     * A task method's input names. A {@link WorkflowInstanceIdInputParam} parameter has none (null):
     * a worker fills it with the execution's id, and it is not part of the input.
     */
    public static String[] taskParameterNames(Method method) {
        return names(method, true);
    }

    private static String[] names(Method method, boolean task) {
        Parameter[] params = method.getParameters();
        String[] names = new String[params.length];
        for (int i = 0; i < params.length; i++) {
            if (task && params[i].isAnnotationPresent(WorkflowInstanceIdInputParam.class)) {
                continue;
            }
            InputParam ip =
                    params[i].getAnnotation(InputParam.class);
            if (ip != null) {
                names[i] = ip.value();
            } else if (params[i].isNamePresent()) {
                names[i] = params[i].getName();
            } else {
                throw new IllegalStateException(
                        "parameter names of "
                                + method.getDeclaringClass().getSimpleName()
                                + "."
                                + method.getName()
                                + " are not available: compile with -parameters, or annotate each"
                                + " parameter with @InputParam(\"name\")");
            }
        }
        return names;
    }

    /** The property a boolean accessor reads: {@code done()}, {@code isDone()} and {@code getDone()} all read {@code done}. */
    public static String propertyName(Method accessor) {
        JsonProperty named = accessor.getAnnotation(JsonProperty.class);
        if (named != null && !named.value().isEmpty()) {
            return named.value();
        }
        if (accessor.getDeclaringClass().isRecord()) {
            // a record's property is its component's name, as Jackson writes it: isDone stays isDone
            for (RecordComponent c : accessor.getDeclaringClass().getRecordComponents()) {
                if (c.getAccessor().equals(accessor)) {
                    JsonProperty onComponent = c.getAnnotation(JsonProperty.class);
                    return onComponent != null && !onComponent.value().isEmpty() ? onComponent.value() : c.getName();
                }
            }
        }
        String n = accessor.getName();
        if (n.startsWith("is") && n.length() > 2 && Character.isUpperCase(n.charAt(2))) {
            return Character.toLowerCase(n.charAt(2)) + n.substring(3);
        }
        if (n.startsWith("get") && n.length() > 3 && Character.isUpperCase(n.charAt(3))) {
            return Character.toLowerCase(n.charAt(3)) + n.substring(4);
        }
        return n;
    }
}
