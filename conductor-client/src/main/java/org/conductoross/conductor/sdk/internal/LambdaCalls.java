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
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

import org.objectweb.asm.ClassReader;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.InsnNode;
import org.objectweb.asm.tree.IntInsnNode;
import org.objectweb.asm.tree.LdcInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;
import org.objectweb.asm.tree.VarInsnNode;
import org.objectweb.asm.tree.analysis.Analyzer;
import org.objectweb.asm.tree.analysis.AnalyzerException;
import org.objectweb.asm.tree.analysis.Frame;
import org.objectweb.asm.tree.analysis.SourceInterpreter;
import org.objectweb.asm.tree.analysis.SourceValue;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/**
 * What a lambda calls, read from its compiled body without running it:
 *
 * <ul>
 *   <li>{@link #method}: the method of a lambda that does what a method reference does, such as
 *       {@code (Orders o, Order order) -> o.process(order)} for {@code Orders::process}, or
 *       {@code status -> status.done()} for {@code JobStatus::done}: one call, its receiver and
 *       arguments the lambda's own parameters in order (or a receiver it captured, as in
 *       {@code tasks::label});
 *   <li>{@link #item}: the task a {@code forEach} runs on the server for each item, when its body
 *       is a task by reference, such as {@code this::process}, or a lambda that is exactly one
 *       task call, such as {@code item -> deposit(item, toAccount, txnId)}; any other body is code
 *       the workflow runs for each item.
 * </ul>
 */
public final class LambdaCalls {

    /** The task, its arguments (the item's place left {@code null}) and where the item goes. */
    public record ItemCall(Method task, Object[] args, int item) {}

    /**
     * A lambda whose body is exactly one task call: the task and, for each argument, where it comes
     * from: {@link #ITEM}, {@link #CONSTANT} (its value in {@code constants}), or the index of
     * what the lambda captured.
     */
    public record Plain(Method task, int[] sources, Object[] constants) {}

    public static final int ITEM = -1;
    public static final int CONSTANT = -2;

    private LambdaCalls() {}

    /**
     * The task call a {@code forEach} body is, to run on the server for each item, or null when the
     * body is code the workflow runs for each item: a method that is not a task, or a lambda that
     * does more than call one task with the item and values it captured or constants.
     */
    public static ItemCall item(Serializable ref) {
        SerializedLambda lambda = MethodRefs.serialized(ref);
        ClassLoader loader = ref.getClass().getClassLoader();
        if (!lambda.getImplMethodName().startsWith("lambda$")) {
            Method task = MethodRefs.resolve(ref);
            return task.isAnnotationPresent(WorkerTask.class) && task.getParameterCount() == 1
                    ? new ItemCall(task, new Object[] {null}, 0)
                    : null;
        }
        Plain plain = plain(loader, lambda.getImplClass(), lambda.getImplMethodName(), lambda.getImplMethodSignature(),
                lambda.getImplMethodKind() == MethodHandleInfo.REF_invokeStatic, lambda.getCapturedArgCount());
        if (plain == null) {
            return null;
        }
        Object[] args = new Object[plain.sources().length];
        int item = -1;
        for (int a = 0; a < args.length; a++) {
            int from = plain.sources()[a];
            if (from == ITEM) {
                item = a;
            } else if (from == CONSTANT) {
                args[a] = plain.constants()[a];
            } else {
                args[a] = lambda.getCapturedArg(from);
            }
        }
        return new ItemCall(plain.task(), args, item);
    }

    /**
     * The task call a one-parameter lambda is, when its body is exactly that: one call of a
     * {@code @WorkerTask} method, the item passed once, every other argument a value it captured or
     * a constant, and nothing else (no branch, no other call, no computed value). Null otherwise.
     * {@code captured} counts what the lambda captured, the instance included.
     */
    public static Plain plain(ClassLoader loader, String owner, String name, String descriptor, boolean isStatic,
            int captured) {
        MethodNode body;
        Frame<SourceValue>[] frames;
        try {
            body = body(loader, owner, name, descriptor);
            frames = new Analyzer<>(new SourceInterpreter()).analyze(owner, body);
        } catch (IllegalArgumentException | AnalyzerException e) {
            return null;
        }
        Type[] parameters = Type.getArgumentTypes(descriptor);
        int capturedParameters = captured - (isStatic ? 0 : 1);
        if (capturedParameters < 0 || capturedParameters + 1 != parameters.length) {
            return null;
        }
        // slot -> the index of what was captured, or ITEM
        Map<Integer, Integer> slots = new HashMap<>();
        int slot = 0;
        int next = 0;
        if (!isStatic) {
            slots.put(slot++, next++);
        }
        for (Type parameter : parameters) {
            slots.put(slot, next < captured ? next++ : ITEM);
            slot += parameter.getSize();
        }
        MethodInsnNode call = null;
        Method task = null;
        for (AbstractInsnNode insn : body.instructions) {
            int op = insn.getOpcode();
            if (op < 0) {
                continue; // labels, line numbers, frames
            }
            if (insn instanceof MethodInsnNode m && conversion(m)) {
                continue;
            }
            if (insn instanceof MethodInsnNode m && call == null && m.getOpcode() != Opcodes.INVOKESTATIC
                    && !m.owner.startsWith("java/")) {
                int tag = m.getOpcode() == Opcodes.INVOKEINTERFACE ? Opcodes.H_INVOKEINTERFACE : Opcodes.H_INVOKEVIRTUAL;
                Method method = MethodRefs.method(loader, new Handle(tag, m.owner, m.name, m.desc, m.itf));
                if (method == null || !method.isAnnotationPresent(WorkerTask.class)) {
                    return null;
                }
                call = m;
                task = method;
                continue;
            }
            boolean simple = (insn instanceof VarInsnNode v && op >= Opcodes.ILOAD && op <= Opcodes.ALOAD)
                    || op == Opcodes.CHECKCAST || op == Opcodes.POP || op == Opcodes.POP2 || op == Opcodes.GETFIELD
                    || (op >= Opcodes.IRETURN && op <= Opcodes.RETURN)
                    || constant(insn) != NONE || op == Opcodes.ACONST_NULL;
            if (!simple) {
                return null;
            }
        }
        if (call == null) {
            return null;
        }
        int argc = Type.getArgumentTypes(call.desc).length;
        Frame<SourceValue> frame = frames[body.instructions.indexOf(call)];
        AbstractInsnNode receiver = source(frame, frame.getStackSize() - argc - 1, body, frames);
        if (receiver != null && receiver.getOpcode() == Opcodes.GETFIELD) {
            // a stub in a field, such as this.tasks
            Frame<SourceValue> before = frames[body.instructions.indexOf(receiver)];
            receiver = source(before, before.getStackSize() - 1, body, frames);
        }
        if (!(receiver instanceof VarInsnNode r) || slots.getOrDefault(r.var, ITEM) == ITEM) {
            return null; // a task called on what was captured, never on the item
        }
        int[] sources = new int[argc];
        Object[] constants = new Object[argc];
        int items = 0;
        for (int a = 0; a < argc; a++) {
            AbstractInsnNode source = source(frame, frame.getStackSize() - argc + a, body, frames);
            if (source instanceof VarInsnNode v && slots.containsKey(v.var)) {
                sources[a] = slots.get(v.var);
                items += sources[a] == ITEM ? 1 : 0;
            } else if (source != null && (constant(source) != NONE || source.getOpcode() == Opcodes.ACONST_NULL)) {
                sources[a] = CONSTANT;
                constants[a] = source.getOpcode() == Opcodes.ACONST_NULL ? null : constant(source);
            } else {
                return null;
            }
        }
        return items == 1 ? new Plain(task, sources, constants) : null;
    }

    /**
     * The method a lambda stands for when it does what a method reference does, or null when it
     * does anything else. {@code captured} counts what the lambda captured, the instance included;
     * {@code arity} its own parameters.
     */
    public static Method method(ClassLoader loader, String owner, String name, String descriptor, boolean isStatic,
            int captured, int arity) {
        MethodNode body;
        Frame<SourceValue>[] frames;
        try {
            body = body(loader, owner, name, descriptor);
            frames = new Analyzer<>(new SourceInterpreter()).analyze(owner, body);
        } catch (IllegalArgumentException | AnalyzerException e) {
            return null;
        }
        Type[] parameters = Type.getArgumentTypes(descriptor);
        int capturedParameters = captured - (isStatic ? 0 : 1);
        if (capturedParameters < 0 || capturedParameters + arity != parameters.length) {
            return null;
        }
        // slot -> the lambda's own parameter it holds (0, 1, ...), or -1 for a captured value
        Map<Integer, Integer> own = new HashMap<>();
        int slot = isStatic ? 0 : 1;
        if (!isStatic) {
            own.put(0, -1);
        }
        for (int p = 0; p < parameters.length; p++) {
            own.put(slot, p < capturedParameters ? -1 : p - capturedParameters);
            slot += parameters[p].getSize();
        }
        MethodInsnNode call = null;
        for (AbstractInsnNode insn : body.instructions) {
            if (insn instanceof MethodInsnNode m && !conversion(m)) {
                if (call != null) {
                    return null;
                }
                call = m;
            }
        }
        if (call == null) {
            return null;
        }
        int argc = Type.getArgumentTypes(call.desc).length + (call.getOpcode() == Opcodes.INVOKESTATIC ? 0 : 1);
        Frame<SourceValue> frame = frames[body.instructions.indexOf(call)];
        int next = 0;
        for (int a = 0; a < argc; a++) {
            AbstractInsnNode source = source(frame, frame.getStackSize() - argc + a, body, frames);
            if (!(source instanceof VarInsnNode v) || !own.containsKey(v.var)) {
                return null;
            }
            int which = own.get(v.var);
            boolean boundReceiver = which == -1 && a == 0 && call.getOpcode() != Opcodes.INVOKESTATIC;
            if (boundReceiver) {
                continue;
            }
            if (which != next) {
                return null;
            }
            next++;
        }
        if (next != arity) {
            return null;
        }
        int tag = switch (call.getOpcode()) {
            case Opcodes.INVOKESTATIC -> Opcodes.H_INVOKESTATIC;
            case Opcodes.INVOKEINTERFACE -> Opcodes.H_INVOKEINTERFACE;
            case Opcodes.INVOKESPECIAL -> Opcodes.H_INVOKESPECIAL;
            default -> Opcodes.H_INVOKEVIRTUAL;
        };
        return MethodRefs.method(loader, new Handle(tag, call.owner, call.name, call.desc, call.itf));
    }

    /** A call that only boxes, unboxes or checks a value: not what a lambda stands for. */
    private static boolean conversion(MethodInsnNode m) {
        return m.owner.startsWith("java/lang/")
                && ((m.getOpcode() == Opcodes.INVOKESTATIC && m.name.equals("valueOf"))
                        || (m.getOpcode() == Opcodes.INVOKEVIRTUAL && m.name.endsWith("Value") && m.desc.startsWith("()")))
                || (m.owner.equals("java/util/Objects") && m.name.equals("requireNonNull"));
    }

    private static final Object NONE = new Object();

    /** The one instruction that put a value on the stack, seen through boxing and casts. */
    private static AbstractInsnNode source(Frame<SourceValue> frame, int at, MethodNode body, Frame<SourceValue>[] frames) {
        if (at < 0) {
            return null;
        }
        var insns = frame.getStack(at).insns;
        if (insns.size() != 1) {
            return null;
        }
        AbstractInsnNode insn = insns.iterator().next();
        boolean boxing = insn instanceof MethodInsnNode m && m.getOpcode() == Opcodes.INVOKESTATIC
                && m.owner.startsWith("java/lang/") && m.name.equals("valueOf") && Type.getArgumentTypes(m.desc).length == 1;
        boolean unboxing = insn instanceof MethodInsnNode m && m.getOpcode() == Opcodes.INVOKEVIRTUAL
                && m.owner.startsWith("java/lang/") && m.name.endsWith("Value") && m.desc.startsWith("()");
        if (boxing || unboxing || insn.getOpcode() == Opcodes.CHECKCAST) {
            Frame<SourceValue> before = frames[body.instructions.indexOf(insn)];
            return source(before, before.getStackSize() - 1, body, frames);
        }
        return insn;
    }

    private static Object constant(AbstractInsnNode insn) {
        if (insn instanceof LdcInsnNode ldc && !(ldc.cst instanceof Type) && !(ldc.cst instanceof Handle)) {
            return ldc.cst;
        }
        if (insn instanceof IntInsnNode i && (i.getOpcode() == Opcodes.BIPUSH || i.getOpcode() == Opcodes.SIPUSH)) {
            return i.operand;
        }
        if (insn instanceof InsnNode n) {
            int op = n.getOpcode();
            if (op == Opcodes.ACONST_NULL) {
                return null;
            }
            if (op >= Opcodes.ICONST_M1 && op <= Opcodes.ICONST_5) {
                return op - Opcodes.ICONST_0;
            }
            if (op == Opcodes.LCONST_0 || op == Opcodes.LCONST_1) {
                return (long) (op - Opcodes.LCONST_0);
            }
            if (op >= Opcodes.FCONST_0 && op <= Opcodes.FCONST_2) {
                return (float) (op - Opcodes.FCONST_0);
            }
            if (op == Opcodes.DCONST_0 || op == Opcodes.DCONST_1) {
                return (double) (op - Opcodes.DCONST_0);
            }
        }
        return NONE;
    }

    private static MethodNode body(ClassLoader loader, String owner, String name, String descriptor) {
        try (InputStream in = loader == null
                ? ClassLoader.getSystemResourceAsStream(owner + ".class")
                : loader.getResourceAsStream(owner + ".class")) {
            if (in == null) {
                throw new IllegalArgumentException("cannot read the class " + owner + " of the lambda given to forEach");
            }
            ClassNode node = new ClassNode();
            new ClassReader(in).accept(node, ClassReader.SKIP_FRAMES);
            for (MethodNode m : node.methods) {
                if (m.name.equals(name) && m.desc.equals(descriptor)) {
                    return m;
                }
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot read the class " + owner, e);
        }
        throw new IllegalArgumentException("cannot find the lambda " + name + " in " + owner);
    }
}
