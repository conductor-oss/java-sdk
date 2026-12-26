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
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Parameter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import com.netflix.conductor.sdk.workflow.task.OutputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * Task classes as a workflow sees them. A workflow takes its task classes as constructor
 * parameters and gets a stub for each: a subclass whose {@code @WorkerTask} methods schedule the
 * task instead of running the method. The real objects run on the workers.
 *
 * <p>A workflow class can have {@code @WorkerTask} methods too. Its instances are then of a
 * generated subclass, whose task methods schedule the task in the same way, so the workflow calls
 * them directly: {@code withdraw(amount)}. Unlike a stub, such an instance has the class's state:
 * its constructor runs.
 */
public final class TaskStubs {

    private static final Map<Class<?>, Boolean> TASK_TYPES = new ConcurrentHashMap<>();
    private static final Map<Class<?>, Constructor<?>> STUB_TYPES = new ConcurrentHashMap<>();

    /**
     * A method of a stub: the method it overrides, and the method of the task class a call of it
     * reaches, which has the annotations. The two differ only for some bridge methods.
     */
    private record Stubbed(Method overridden, Method target) {}

    /** The methods the stub of a task class overrides. A stub method names its own by its index here. */
    private static final ClassValue<Stubbed[]> STUBBED = new ClassValue<>() {
        @Override
        protected Stubbed[] computeValue(Class<?> type) {
            return stubbed(type);
        }
    };

    /** Marks a stub. */
    public interface Stub {}

    /** Marks a workflow instance whose own task methods schedule their tasks. */
    public interface OwnTasks {}

    /** The classes generated here: how each is named, and its interface. */
    enum Kind {
        /** A task class, for a workflow to call. */
        TASKS("task stub", STUB_SUFFIX, Stub.class),
        /** A workflow class, for a client to start: {@link WorkflowStubs}. */
        CLIENT("workflow proxy", WorkflowStubs.STUB_SUFFIX, WorkflowStubs.Stub.class),
        /** A workflow class with tasks of its own, as a worker runs it. */
        WORKFLOW("workflow", WORKFLOW_SUFFIX, OwnTasks.class);

        private final String text;
        private final String suffix;
        private final Class<?> marker;

        Kind(String text, String suffix, Class<?> marker) {
            this.text = text;
            this.suffix = suffix;
            this.marker = marker;
        }
    }

    /** Ends the name of each stub class. */
    private static final String STUB_SUFFIX = "$$ConductorStub";

    /** Ends the name of each class made for a workflow with tasks of its own. */
    private static final String WORKFLOW_SUFFIX = "$$ConductorWorkflow";

    private static final Map<Class<?>, Constructor<?>> WORKFLOW_TYPES = new ConcurrentHashMap<>();

    /** Whether a stack frame's class is generated here: never the workflow's own code. */
    static boolean isGenerated(String className) {
        return isStubClass(className) || className.endsWith(WORKFLOW_SUFFIX);
    }

    /** Whether a stack frame's class is a stub, which is never the workflow's own code. */
    public static boolean isStubClass(String className) {
        return className.endsWith(STUB_SUFFIX);
    }

    private TaskStubs() {}

    /** Whether a class has {@code @WorkerTask} methods. */
    public static boolean isTaskType(Class<?> type) {
        return TASK_TYPES.computeIfAbsent(type, t -> !workerMethods(t).isEmpty());
    }

    /** The {@code @WorkerTask} methods of a class and its superclasses, by task name: the first of each name. */
    public static Map<String, Method> workerMethods(Class<?> type) {
        Map<String, Method> methods = new LinkedHashMap<>();
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                WorkerTask wt = m.getAnnotation(WorkerTask.class);
                if (wt != null) {
                    methods.putIfAbsent(wt.value(), m);
                }
            }
        }
        return methods;
    }

    @SuppressWarnings("unchecked")
    public static <T> T stub(Class<T> type) {
        try {
            return (T) STUB_TYPES.computeIfAbsent(type, TaskStubs::stubType).newInstance();
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot create a task stub of " + type.getName(), e);
        }
    }

    /**
     * A new instance of a workflow class: through its no-argument constructor, or else its only
     * constructor, with a stub for each task-class parameter and {@code other} supplying the rest.
     * When the class has {@code @WorkerTask} methods, the instance is of a subclass whose task
     * methods schedule their tasks. The instance is then checked: see {@link #check}.
     */
    public static <T> T newWorkflow(Class<T> type, Function<Parameter, Object> other) {
        Constructor<?> constructor = constructorOf(type);
        Parameter[] parameters = constructor.getParameters();
        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            args[i] = isTaskType(parameters[i].getType()) ? stub(parameters[i].getType()) : other.apply(parameters[i]);
        }
        return create(type, isTaskType(type) ? WORKFLOW_TYPES.computeIfAbsent(type, TaskStubs::workflowType) : constructor, args);
    }

    /**
     * An ordinary instance of a workflow class with task methods of its own, for a worker to run them
     * on. {@code supply} gives each constructor parameter; a task class it has nothing for (null) gets
     * a stub, which fails if a task calls it, since only workflow code schedules tasks.
     */
    public static <T> T newTaskObject(Class<T> type, Function<Parameter, Object> supply) {
        Constructor<?> constructor = constructorOf(type);
        Parameter[] parameters = constructor.getParameters();
        Object[] args = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            args[i] = supply.apply(parameters[i]);
            if (args[i] == null && isTaskType(parameters[i].getType())) {
                args[i] = stub(parameters[i].getType());
            }
        }
        return create(type, constructor, args);
    }

    private static <T> T create(Class<T> type, Constructor<?> constructor, Object[] args) {
        try {
            constructor.setAccessible(true);
            return type.cast(constructor.newInstance(args));
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("constructor of " + type.getName() + " failed", e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("cannot create " + type.getName(), e);
        }
    }

    /** For a parameter nothing supplies: only task classes are supplied outside Spring. */
    public static Object unsupplied(Parameter parameter) {
        Class<?> owner = parameter.getDeclaringExecutable().getDeclaringClass();
        throw new IllegalStateException("the constructor of " + owner.getName() + " takes a "
                + parameter.getType().getSimpleName() + ", which is not a class with @WorkerTask methods:"
                + " register the workflow with conductor.host().workflows(" + owner.getSimpleName()
                + ".class, factory), using Conductor.stub(...) for its task classes");
    }

    /**
     * Fails when a field of a workflow instance holds a real task object: its calls would run the
     * method in the workflow's code, again on each replay, instead of scheduling the task. Fails
     * too for an instance a factory made of a class with task methods of its own, for the same reason.
     */
    public static void check(Object workflow) {
        if (isTaskType(workflow.getClass()) && !(workflow instanceof OwnTasks)) {
            String name = workflow.getClass().getSimpleName();
            throw new IllegalStateException(name + " has @WorkerTask methods of its own and was created by a factory, so"
                    + " a call of them would run in the workflow on every replay: register it with"
                    + " conductor.host().workflows(" + name + ".class), which creates it, or move its tasks to a class"
                    + " its constructor takes");
        }
        for (Class<?> c = workflow.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !isTaskType(f.getType())) {
                    continue;
                }
                Object value;
                try {
                    f.setAccessible(true);
                    value = f.get(workflow);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    continue;
                }
                if (value != null && !(value instanceof Stub)) {
                    throw new IllegalStateException("field " + f.getName() + " of " + c.getName() + " holds a "
                            + f.getType().getSimpleName() + " created by the workflow, so its task methods would run"
                            + " in the workflow on every replay: take it as a constructor parameter instead, and"
                            + " Conductor supplies one that schedules the tasks");
                }
            }
        }
    }

    private static Constructor<?> constructorOf(Class<?> type) {
        Constructor<?>[] constructors = type.getDeclaredConstructors();
        for (Constructor<?> c : constructors) {
            if (c.getParameterCount() == 0) {
                return c;
            }
        }
        if (constructors.length == 1) {
            return constructors[0];
        }
        throw new IllegalStateException(type.getName() + " has several constructors and none without arguments:"
                + " keep one, or register it with conductor.host().workflows(" + type.getSimpleName() + ".class, factory)");
    }

    private static Constructor<?> stubType(Class<?> type) {
        if (Modifier.isFinal(type.getModifiers())) {
            throw new IllegalStateException(type.getName() + " is final, so a workflow cannot call its tasks:"
                    + " make it non-final");
        }
        if (type.isSealed()) {
            throw new IllegalStateException(type.getName() + " is sealed, so a workflow cannot call its tasks:"
                    + " make it non-sealed");
        }
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.isAnnotationPresent(WorkerTask.class) && Modifier.isFinal(m.getModifiers())) {
                    throw new IllegalStateException(c.getSimpleName() + "." + m.getName() + " is final, so a workflow"
                            + " cannot call it: make it non-final");
                }
            }
        }
        return define(type, Kind.TASKS);
    }

    /** The constructor of the subclass a worker creates for a workflow class with task methods of its own. */
    private static Constructor<?> workflowType(Class<?> type) {
        String why = ", so its workflow cannot call its own tasks: make it non-";
        if (Modifier.isFinal(type.getModifiers())) {
            throw new IllegalStateException(type.getName() + " is final" + why + "final");
        }
        if (type.isSealed()) {
            throw new IllegalStateException(type.getName() + " is sealed" + why + "sealed");
        }
        for (Method m : workerMethods(type).values()) {
            String modifier = Modifier.isPrivate(m.getModifiers()) ? "private"
                    : Modifier.isStatic(m.getModifiers()) ? "static"
                    : Modifier.isFinal(m.getModifiers()) ? "final" : null;
            if (modifier != null) {
                throw new IllegalStateException(m.getDeclaringClass().getSimpleName() + "." + m.getName() + " is "
                        + modifier + why + modifier);
            }
        }
        if (Modifier.isPrivate(constructorOf(type).getModifiers())) {
            throw new IllegalStateException("the constructor of " + type.getName() + " is private" + why + "private");
        }
        return define(type, Kind.WORKFLOW);
    }

    /** The method a call of the stub method {@code index} of {@code type} reaches. */
    static Method target(Class<?> type, int index) {
        return STUBBED.get(type)[index].target();
    }

    /** Generates and loads a subclass of a task or workflow class, and gives the constructor to create it with. */
    static Constructor<?> define(Class<?> type, Kind kind) {
        try {
            Class<?> stub = MethodHandles.privateLookupIn(type, MethodHandles.lookup())
                    .defineClass(stubClass(type, STUBBED.get(type), kind));
            if (kind == Kind.WORKFLOW) {
                return stub.getDeclaredConstructor(constructorOf(type).getParameterTypes());
            }
            // a stub has none of the class's state: create it without running the class's constructor
            @SuppressWarnings("removal")
            Constructor<?> constructor = sun.reflect.ReflectionFactory.getReflectionFactory()
                    .newConstructorForSerialization(stub, Object.class.getDeclaredConstructor());
            return constructor;
        } catch (IllegalAccessException e) {
            throw new IllegalStateException("cannot create a " + kind.text + " of " + type.getName() + ": its package "
                    + type.getPackageName() + " is not open to the SDK", e);
        } catch (NoSuchMethodException | LinkageError e) {
            throw new IllegalStateException("cannot create a " + kind.text + " of " + type.getName(), e);
        }
    }

    /**
     * A call on a stub: each method of a stub class calls this, with the task class and the index
     * of the method in {@link #STUBBED}. Not for other callers.
     */
    public static Object call(Class<?> type, int index, Object[] args) {
        Method target = STUBBED.get(type)[index].target();
        if (!target.isAnnotationPresent(WorkerTask.class)) {
            throw new UnsupportedOperationException(type.getSimpleName() + "." + target.getName()
                    + " is not a @WorkerTask method: a workflow calls only the tasks of " + type.getSimpleName());
        }
        return Engine.current().call(taskCommand(target, args));
    }

    /**
     * The methods a stub of {@code type} overrides: each method a call on the stub can reach, as
     * the task class or the nearest superclass or interface declares it, with its annotations.
     * Static, private and final methods stay as they are. So do the methods of {@code Object} a
     * class overrides ({@code toString}, {@code equals}, {@code hashCode}, also {@code finalize}
     * and {@code clone}): a log line of the stub works.
     *
     * <p>The compiler adds bridge methods to a class. Most bridges call a method of their own
     * class, which the stub overrides, so the stub leaves them as they are. Some call a method of
     * the superclass directly: the stub overrides these too, or the call would run the real method.
     * See {@link #superCalls}.
     */
    private static Stubbed[] stubbed(Class<?> type) {
        Map<String, Stubbed> bySignature = new LinkedHashMap<>();
        if (!type.isInterface()) {
            for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
                Map<String, String> superCalls = null;
                for (Method m : c.getDeclaredMethods()) {
                    if (!overridable(m, type)) {
                        continue;
                    }
                    Method target = m;
                    if (m.isBridge()) {
                        if (superCalls == null) {
                            superCalls = superCalls(c);
                        }
                        String called = superCalls.get(signature(m));
                        if (called != null) {
                            target = inherited(c, m.getName(), called);
                        }
                    }
                    // the first is the one a call reaches: a subclass before its superclass
                    bySignature.putIfAbsent(signature(m), new Stubbed(m, target));
                }
            }
        }
        Set<String> ofClasses = new HashSet<>(bySignature.keySet());
        for (Class<?> i : interfacesOf(type)) {
            for (Method m : i.getDeclaredMethods()) {
                String signature = signature(m);
                if (!overridable(m, type) || ofClasses.contains(signature)) {
                    continue;
                }
                bySignature.merge(
                        signature, new Stubbed(m, m), (a, b) -> nearer(a.target(), b.target()) == a.target() ? a : b);
            }
        }
        List<Stubbed> methods = new ArrayList<>();
        for (Stubbed stubbed : bySignature.values()) {
            Method m = stubbed.overridden();
            // a bridge that calls a method of its own class reaches the stub's override of that method
            boolean reachesTheStub = m.isBridge() && stubbed.target() == m;
            // a final method cannot be overridden
            if (!Modifier.isFinal(m.getModifiers()) && !reachesTheStub && !isObjectMethod(m)) {
                methods.add(stubbed);
            }
        }
        return methods.toArray(new Stubbed[0]);
    }

    /**
     * Of two interfaces that declare the same method, the one whose method a call reaches: the
     * more specific interface. For two interfaces with no relation, the one where it is a task.
     */
    private static Method nearer(Method a, Method b) {
        if (a.getDeclaringClass().isAssignableFrom(b.getDeclaringClass())) {
            return b;
        }
        if (b.getDeclaringClass().isAssignableFrom(a.getDeclaringClass())) {
            return a;
        }
        return !a.isAnnotationPresent(WorkerTask.class) && b.isAnnotationPresent(WorkerTask.class) ? b : a;
    }

    /**
     * The bridge methods of a class that call a method of the superclass directly: the signature
     * of each, and the descriptor of the method it calls. The compiler adds such a bridge:
     *
     * <ul>
     *   <li>to a public class, for each public method it inherits from a class that is not public
     *       (the bridge has the same parameters and return type);
     *   <li>to a class that inherits a method from its superclass and, with other parameter or
     *       return types, from an interface ({@code class Tasks extends Impl implements
     *       Handler<String>}).
     * </ul>
     *
     * <p>Reflection does not tell these from the bridges that call a method of their own class, so
     * this reads the code of the bridges in the class file.
     */
    private static Map<String, String> superCalls(Class<?> owner) {
        Map<String, String> superCalls = new HashMap<>();
        String file = owner.getName().substring(owner.getName().lastIndexOf('.') + 1) + ".class";
        try (InputStream in = owner.getResourceAsStream(file)) {
            if (in == null) {
                throw new IOException("its class loader does not give the file " + file);
            }
            new ClassReader(in)
                    .accept(
                            new ClassVisitor(Opcodes.ASM9) {
                                @Override
                                public MethodVisitor visitMethod(int access, String name, String d, String s, String[] e) {
                                    if ((access & Opcodes.ACC_BRIDGE) == 0) {
                                        return null;
                                    }
                                    return new MethodVisitor(Opcodes.ASM9) {
                                        @Override
                                        public void visitMethodInsn(int opcode, String o, String called, String calledDescriptor, boolean i) {
                                            if (opcode == Opcodes.INVOKESPECIAL && called.equals(name)) {
                                                superCalls.put(name + d, calledDescriptor);
                                            }
                                        }
                                    };
                                }
                            },
                            ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
        } catch (IOException | RuntimeException e) {
            // a guess could leave a method out of the stub, and a call would then run the real method
            throw new IllegalStateException(
                    "cannot read the class file of " + owner.getName() + " to see which methods its bridge methods"
                            + " call, so a workflow cannot call its tasks",
                    e);
        }
        return superCalls;
    }

    /** The method a bridge of {@code owner} calls in a superclass: the nearest with the name and descriptor. */
    private static Method inherited(Class<?> owner, String name, String descriptor) {
        for (Class<?> c = owner.getSuperclass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || !Type.getMethodDescriptor(m).equals(descriptor)) {
                    continue;
                }
                // it can be a bridge too, which calls the next superclass
                String called = m.isBridge() ? superCalls(c).get(signature(m)) : null;
                return called == null ? m : inherited(c, name, called);
            }
        }
        throw new IllegalStateException("no " + name + descriptor + " in the superclasses of " + owner.getName());
    }

    /** Whether a subclass in the package of {@code type} inherits the method. */
    private static boolean overridable(Method m, Class<?> type) {
        int modifiers = m.getModifiers();
        if (Modifier.isStatic(modifiers) || Modifier.isPrivate(modifiers)) {
            return false;
        }
        if (Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers)) {
            return true;
        }
        Class<?> owner = m.getDeclaringClass();
        return owner.getClassLoader() == type.getClassLoader() && owner.getPackageName().equals(type.getPackageName());
    }

    private static String signature(Method m) {
        return m.getName() + Type.getMethodDescriptor(m);
    }

    /** Whether the method overrides one of {@code Object}: {@code toString}, {@code equals}, {@code hashCode}... */
    private static boolean isObjectMethod(Method m) {
        try {
            return !Modifier.isPrivate(Object.class
                    .getDeclaredMethod(m.getName(), m.getParameterTypes())
                    .getModifiers());
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    /** Each interface of a type, of its superclasses and of those interfaces; the type too, when it is one. */
    private static Set<Class<?>> interfacesOf(Class<?> type) {
        Set<Class<?>> interfaces = new LinkedHashSet<>();
        Deque<Class<?>> open = new ArrayDeque<>();
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            open.add(c);
        }
        while (!open.isEmpty()) {
            Class<?> c = open.poll();
            if (c.isInterface() && !interfaces.add(c)) {
                continue;
            }
            open.addAll(List.of(c.getInterfaces()));
        }
        return interfaces;
    }

    /**
     * The bytes of the stub class: a subclass of the task class (or a class that implements it,
     * when it is an interface) with no constructor and no state. Each method passes its arguments
     * to {@link #call} and returns what that returns. In Java, for {@code int reserve(String id)},
     * the third stubbed method of {@code Tasks}:
     *
     * <pre>{@code
     * public int reserve(String id) {
     *     return (Integer) TaskStubs.call(Tasks.class, 2, new Object[] {id});
     * }
     * }</pre>
     *
     * A workflow's stub differs in two ways: it has the field and the method of {@link
     * WorkflowStubs.Stub}, and its methods pass the stub itself to {@link WorkflowStubs#call}. The
     * subclass of a workflow with tasks of its own overrides only those, and has the constructor of
     * its class.
     */
    private static byte[] stubClass(Class<?> type, Stubbed[] methods, Kind kind) {
        boolean client = kind == Kind.CLIENT;
        String parent = Type.getInternalName(type);
        String marker = Type.getInternalName(kind.marker);
        String name = parent + kind.suffix;
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(
                Opcodes.V17,
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SUPER,
                name,
                null,
                type.isInterface() ? "java/lang/Object" : parent,
                type.isInterface() ? new String[] {parent, marker} : new String[] {marker});
        if (kind == Kind.WORKFLOW) {
            constructor(cw, parent, constructorOf(type));
        }
        if (client) {
            String invoker = Type.getDescriptor(WorkflowStubs.Invoker.class);
            cw.visitField(Opcodes.ACC_PUBLIC, WorkflowStubs.INVOKER, invoker, null, null).visitEnd();
            MethodVisitor getter = cw.visitMethod(Opcodes.ACC_PUBLIC, WorkflowStubs.INVOKER, "()" + invoker, null, null);
            getter.visitCode();
            getter.visitVarInsn(Opcodes.ALOAD, 0);
            getter.visitFieldInsn(Opcodes.GETFIELD, name, WorkflowStubs.INVOKER, invoker);
            getter.visitInsn(Opcodes.ARETURN);
            getter.visitMaxs(0, 0); // computed
            getter.visitEnd();
        }
        for (int index = 0; index < methods.length; index++) {
            if (kind == Kind.WORKFLOW && !methods[index].target().isAnnotationPresent(WorkerTask.class)) {
                continue;
            }
            Method m = methods[index].overridden();
            int access = m.getModifiers() & (Opcodes.ACC_PUBLIC | Opcodes.ACC_PROTECTED)
                    | (m.isVarArgs() ? Opcodes.ACC_VARARGS : 0);
            MethodVisitor mv = cw.visitMethod(access, m.getName(), Type.getMethodDescriptor(m), null, null);
            mv.visitCode();
            if (client) {
                mv.visitVarInsn(Opcodes.ALOAD, 0);
            }
            mv.visitLdcInsn(Type.getType(type));
            mv.visitLdcInsn(index);
            Type[] parameters = Type.getArgumentTypes(m);
            mv.visitLdcInsn(parameters.length);
            mv.visitTypeInsn(Opcodes.ANEWARRAY, "java/lang/Object");
            int local = 1; // 0 is "this"
            for (int p = 0; p < parameters.length; p++) {
                mv.visitInsn(Opcodes.DUP);
                mv.visitLdcInsn(p);
                mv.visitVarInsn(parameters[p].getOpcode(Opcodes.ILOAD), local);
                box(mv, parameters[p]);
                mv.visitInsn(Opcodes.AASTORE);
                local += parameters[p].getSize(); // a long or a double takes two
            }
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    Type.getInternalName(client ? WorkflowStubs.class : TaskStubs.class),
                    "call",
                    client
                            ? "(" + Type.getDescriptor(WorkflowStubs.Stub.class)
                                    + "Ljava/lang/Class;I[Ljava/lang/Object;)Ljava/lang/Object;"
                            : "(Ljava/lang/Class;I[Ljava/lang/Object;)Ljava/lang/Object;",
                    false);
            Type result = Type.getReturnType(m);
            if (result.getSort() == Type.VOID) {
                mv.visitInsn(Opcodes.POP);
            } else if (result.getSort() == Type.ARRAY || result.getSort() == Type.OBJECT) {
                mv.visitTypeInsn(Opcodes.CHECKCAST, result.getInternalName());
            } else {
                unbox(mv, result);
            }
            mv.visitInsn(result.getOpcode(Opcodes.IRETURN));
            mv.visitMaxs(0, 0); // computed
            mv.visitEnd();
        }
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** A constructor with the parameters of the superclass's, which it passes on. */
    private static void constructor(ClassWriter cw, String parent, Constructor<?> constructor) {
        String descriptor = Type.getConstructorDescriptor(constructor);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC, "<init>", descriptor, null, null);
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        int local = 1;
        for (Type parameter : Type.getArgumentTypes(descriptor)) {
            mv.visitVarInsn(parameter.getOpcode(Opcodes.ILOAD), local);
            local += parameter.getSize();
        }
        mv.visitMethodInsn(Opcodes.INVOKESPECIAL, parent, "<init>", descriptor, false);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0); // computed
        mv.visitEnd();
    }

    /** The wrapper class of a primitive type, or null for another type. */
    private static Class<?> wrapper(Type type) {
        return switch (type.getSort()) {
            case Type.BOOLEAN -> Boolean.class;
            case Type.CHAR -> Character.class;
            case Type.BYTE -> Byte.class;
            case Type.SHORT -> Short.class;
            case Type.INT -> Integer.class;
            case Type.FLOAT -> Float.class;
            case Type.LONG -> Long.class;
            case Type.DOUBLE -> Double.class;
            default -> null;
        };
    }

    /** A primitive on the stack becomes its wrapper: {@code Integer.valueOf(int)}. */
    private static void box(MethodVisitor mv, Type type) {
        Class<?> wrapper = wrapper(type);
        if (wrapper != null) {
            Type boxed = Type.getType(wrapper);
            mv.visitMethodInsn(
                    Opcodes.INVOKESTATIC,
                    boxed.getInternalName(),
                    "valueOf",
                    Type.getMethodDescriptor(boxed, type),
                    false);
        }
    }

    /** The object on the stack becomes the primitive: {@code ((Integer) value).intValue()}. */
    private static void unbox(MethodVisitor mv, Type type) {
        String boxed = Type.getInternalName(wrapper(type));
        mv.visitTypeInsn(Opcodes.CHECKCAST, boxed);
        mv.visitMethodInsn(
                Opcodes.INVOKEVIRTUAL, boxed, type.getClassName() + "Value", Type.getMethodDescriptor(type), false);
    }

    /** The command for a call to a {@code @WorkerTask} method, by a reference or on a task stub. */
    public static Command taskCommand(Method method, Object[] args) {
        WorkerTask annotation = method.getAnnotation(WorkerTask.class);
        if (annotation == null) {
            throw new IllegalArgumentException(
                    method.getDeclaringClass().getSimpleName() + "." + method.getName() + " is not a @WorkerTask method");
        }
        Command command = new Command(Command.Kind.SIMPLE, annotation.value());
        String[] names = MethodRefs.taskParameterNames(method);
        for (int i = 0; i < names.length; i++) {
            if (names[i] != null) { // not the execution's id, which the worker fills
                command.input.put(names[i], Json.plain(args[i]));
            }
        }
        command.argumentsByName = true;
        command.resultType = method.getGenericReturnType();
        // a worker puts a result named with @OutputParam under that name, not "result"
        OutputParam named = method.getAnnotatedReturnType().getAnnotation(OutputParam.class);
        if (named != null) {
            command.outputKey = named.value();
        }
        command.method = method;
        command.args = args;
        return command;
    }
}
