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

import java.io.IOException;
import java.io.InputStream;
import java.io.Serializable;
import java.lang.invoke.MethodHandleInfo;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.conductoross.conductor.sdk.Workflow;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * Workflow classes as a client sees them: a subclass whose {@code @Workflow} methods start an
 * execution instead of running the method. {@link TaskStubs} generates the class, as it does for
 * task classes.
 */
public final class WorkflowStubs {

    /** What a stub does with a call of a {@code @Workflow} method. */
    public interface Invoker {
        Object invoke(Method workflow, Object[] args);
    }

    /** Marks a stub, and gives its invoker. */
    public interface Stub {
        Invoker conductor$invoker();
    }

    /** The field of a stub class with its invoker, and the method that returns it. */
    static final String INVOKER = "conductor$invoker";

    /** Ends the name of each stub class. */
    static final String STUB_SUFFIX = "$$ConductorWorkflowStub";

    private static final Map<Class<?>, Constructor<?>> STUB_TYPES = new ConcurrentHashMap<>();

    private WorkflowStubs() {}

    public static <T> T stub(Class<T> type, Invoker invoker) {
        try {
            Object stub = STUB_TYPES.computeIfAbsent(type, WorkflowStubs::stubType).newInstance();
            stub.getClass().getField(INVOKER).set(stub, invoker);
            return type.cast(stub);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot create a workflow stub of " + type.getName(), e);
        }
    }

    private static Constructor<?> stubType(Class<?> type) {
        WorkflowSpec.of(type); // fails for a class with no @Workflow method
        if (Modifier.isFinal(type.getModifiers())) {
            throw new IllegalStateException(type.getName() + " is final, so it cannot have a workflow stub: make it"
                    + " non-final, or start it with conductor.start(" + type.getSimpleName() + "::method, ...)");
        }
        if (type.isSealed()) {
            throw new IllegalStateException(type.getName() + " is sealed, so it cannot have a workflow stub: make it"
                    + " non-sealed, or start it with conductor.start(" + type.getSimpleName() + "::method, ...)");
        }
        for (Method m : type.getMethods()) {
            if (m.isAnnotationPresent(Workflow.class) && Modifier.isFinal(m.getModifiers())) {
                throw new IllegalStateException(type.getSimpleName() + "." + m.getName() + " is final, so a workflow"
                        + " stub cannot start it: make it non-final");
            }
        }
        return TaskStubs.define(type, TaskStubs.Kind.CLIENT);
    }

    /** A call on a stub: each method of a stub class calls this. Not for other callers. */
    public static Object call(Stub stub, Class<?> type, int index, Object[] args) {
        Method target = TaskStubs.target(type, index);
        String name = type.getSimpleName() + "." + target.getName();
        if (!target.isAnnotationPresent(Workflow.class)) {
            throw new UnsupportedOperationException(name + " is not a @Workflow method: a workflow stub only starts"
                    + " workflows. Signals, updates and queries go through the WorkflowHandle");
        }
        if (Engine.CURRENT.get() != null) {
            throw new IllegalStateException(name + " was called on a workflow stub in workflow code, where each replay"
                    + " would start it again: use Conductor.child(" + type.getSimpleName() + "::" + target.getName()
                    + ", ...), or startWorkflow(...) to not wait");
        }
        return stub.conductor$invoker().invoke(target, args);
    }

    /** What a stub returns for a workflow with no result yet: null, or zero for a primitive type. */
    public static Object noResult(Method method) {
        Class<?> type = method.getReturnType();
        return type.isPrimitive() && type != void.class ? Array.get(Array.newInstance(type, 1), 0) : null;
    }

    /**
     * Fails when a lambda that should call a workflow stub has a real workflow object instead,
     * whose method would run here. Looks at what the lambda captured, and at the fields its code
     * reads: static ones, and those of the object it is in.
     */
    public static void refuseRealWorkflows(Serializable lambda) {
        SerializedLambda serialized;
        try {
            serialized = MethodRefs.serialized(lambda);
        } catch (RuntimeException e) {
            return; // not a lambda: nothing to look at
        }
        boolean written = serialized.getImplMethodName().startsWith("lambda$");
        // an instance lambda captures the object it is written in, which it need not call
        boolean capturesThis = written && serialized.getImplMethodKind() != MethodHandleInfo.REF_invokeStatic
                && serialized.getCapturedArgCount() > 0;
        for (int i = capturesThis ? 1 : 0; i < serialized.getCapturedArgCount(); i++) {
            refuse(serialized.getCapturedArg(i));
        }
        if (written) {
            Object self = capturesThis ? serialized.getCapturedArg(0) : null;
            fieldsRead(lambda.getClass().getClassLoader(), serialized, self).forEach(WorkflowStubs::refuse);
        }
    }

    private static void refuse(Object value) {
        if (value == null || value instanceof Stub) {
            return;
        }
        for (Class<?> c = value.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isAnnotationPresent(Workflow.class)) {
                    String name = value.getClass().getSimpleName();
                    throw new IllegalArgumentException("this " + name + " is not a workflow stub, so " + m.getName()
                            + " would run here instead of on Conductor: use conductor.workflowStub(" + name
                            + ".class) in place of new " + name + "(...)");
                }
            }
        }
    }

    /** The values of the fields a lambda's code reads, static or of {@code self}; none when it cannot be read. */
    private static List<Object> fieldsRead(ClassLoader loader, SerializedLambda lambda, Object self) {
        List<Object> values = new ArrayList<>();
        String file = lambda.getImplClass() + ".class";
        try (InputStream in = loader == null ? ClassLoader.getSystemResourceAsStream(file) : loader.getResourceAsStream(file)) {
            if (in == null) {
                return values;
            }
            new ClassReader(in).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String descriptor, String s, String[] e) {
                    if (!name.equals(lambda.getImplMethodName()) || !descriptor.equals(lambda.getImplMethodSignature())) {
                        return null;
                    }
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitFieldInsn(int opcode, String owner, String field, String type) {
                            if (opcode == Opcodes.GETSTATIC || (opcode == Opcodes.GETFIELD && self != null)) {
                                values.add(read(loader, owner, field, opcode == Opcodes.GETSTATIC ? null : self));
                            }
                        }
                    };
                }
            }, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException | RuntimeException e) {
            // the code cannot be read: a lambda that starts nothing still fails after it ran
        }
        return values;
    }

    /** A field's value, or null when it cannot be read or is a field of another object. */
    private static Object read(ClassLoader loader, String owner, String name, Object self) {
        try {
            for (Class<?> c = Class.forName(owner.replace('/', '.'), false, loader); c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (f.getName().equals(name)) {
                        boolean isStatic = Modifier.isStatic(f.getModifiers());
                        if (isStatic != (self == null) || (self != null && !c.isInstance(self))) {
                            return null;
                        }
                        f.setAccessible(true);
                        return f.get(self);
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            // unreadable
        }
        return null;
    }
}
