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

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.conductoross.conductor.sdk.internal.Json;
import org.conductoross.conductor.sdk.internal.MethodRefs;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;
import org.conductoross.conductor.sdk.internal.compiled.Value.Concrete;
import org.conductoross.conductor.sdk.internal.compiled.Value.Sym;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;
import org.objectweb.asm.tree.MethodInsnNode;

/**
 * Calls into the JDK: the methods the specification lists ({@link Language}), and no other. On
 * constants the compiler runs the method; on run-time values it writes the method's meaning for
 * the server. A call the specification does not list, or lists in another form, is null: refused
 * where it is made.
 */
final class Pure {

    private Pure() {}

    static Value call(Evaluator ev, Evaluator.State s, MethodInsnNode mi, Class<?> owner, Value recv, Value[] args, Type ret,
            String site) {
        // the specification lists the JDK's methods a workflow may call: any other is not Pure's to read
        Language.Entry rule = ev.language.call(mi.owner, mi.name, mi.desc);
        if (mi.owner.equals("java/lang/String") && mi.name.equals("hashCode") && mi.desc.equals("()I") && recv instanceof Sym
                && Evaluator.javacStringSwitch(mi)) {
            // javac's switch on a String: the hash finds the case, and the case compares the text
            rule = ev.language.form("call.text.switch");
            if (rule == null) {
                return null;
            }
            ev.used.add(rule.key());
            return symbolic(ev, s, mi, owner, recv, args, ret, site);
        }
        boolean enumEquals = rule == null && owner != null && owner.isEnum() && mi.name.equals("equals")
                && mi.desc.equals("(Ljava/lang/Object;)Z");
        if (enumEquals) {
            rule = ev.language.form("call.enum.equals");
        }
        if (rule == null) {
            return null;
        }
        boolean allConcrete = (recv == null || recv instanceof Concrete) && java.util.Arrays.stream(args).allMatch(a -> a instanceof Concrete);
        Value result = null;
        if (allConcrete && !enumEquals && sameOnEveryHost(mi, recv, args)) {
            result = runReal(ev, mi, owner, recv, args, ret, site);
        } else if (rule.rule().on() != Language.On.CONSTANTS) {
            result = symbolic(ev, s, mi, owner, recv, args, ret, site);
            if (result != null) {
                ev.translated.add(rule.key());
            }
        }
        if (result != null) {
            ev.used.add(rule.key());
        }
        return result;
    }

    /** Methods whose answer does not depend on the order a set or map iterates in. */
    private static final Set<String> ORDER_BLIND = Set.of(
            "contains", "containsAll", "containsKey", "containsValue", "get", "getOrDefault", "size", "isEmpty", "equals",
            "hashCode", "hash", "requireNonNull", "requireNonNullElse", "isNull", "nonNull");

    /**
     * Whether running the call gives the same answer on every JVM: a definition is registered by
     * many hosts, and each must write the same one. Two things vary between JVMs: an
     * identity hash (an enum's, an object's), and the order of a set or map whose order the JDK
     * leaves unspecified ({@code Set.of} and {@code Map.of} change it with each JVM's salt).
     */
    private static boolean sameOnEveryHost(MethodInsnNode mi, Value recv, Value[] args) {
        List<Object> inputs = new java.util.ArrayList<>();
        if (recv != null) {
            inputs.add(((Concrete) recv).value());
        }
        for (Value a : args) {
            inputs.add(((Concrete) a).value());
        }
        if ((mi.name.equals("hashCode") || mi.name.equals("hash")) && !inputs.stream().allMatch(Pure::valueHashed)) {
            return false;
        }
        if ((mi.name.equals("toString") || mi.name.equals("valueOf") || mi.name.equals("join"))
                && inputs.stream().anyMatch(Pure::identityPrinted)) {
            return false;
        }
        return ORDER_BLIND.contains(mi.name) || inputs.stream().noneMatch(Pure::unordered);
    }

    /** A value that is, or holds, an object printed as Object prints it (with its identity hash), or by code of the author's. */
    private static boolean identityPrinted(Object v) {
        if (v == null || v instanceof String || v instanceof Number || v instanceof Boolean || v instanceof Character) {
            return false;
        }
        if (v instanceof Enum<?> constant) {
            return !Evaluator.plainEnum(constant.getDeclaringClass()); // its own toString is the author's code: not run here
        }
        if (v instanceof java.util.Collection<?> c) {
            return c.stream().anyMatch(Pure::identityPrinted);
        }
        if (v instanceof java.util.Map<?, ?> m) {
            return m.entrySet().stream().anyMatch(e -> identityPrinted(e.getKey()) || identityPrinted(e.getValue()));
        }
        if (v instanceof Object[]) {
            return true; // an array prints as [Ljava.lang.String;@1b6d3586
        }
        try {
            return v.getClass().getMethod("toString").getDeclaringClass() == Object.class;
        } catch (NoSuchMethodException e) {
            return true;
        }
    }

    /** A value whose hash is computed from its contents, the same on every JVM. */
    private static boolean valueHashed(Object v) {
        if (v == null || v instanceof String || v instanceof Number && v.getClass().getName().startsWith("java.lang.")
                || v instanceof Boolean || v instanceof Character) {
            return true;
        }
        if (v instanceof Object[] array) {
            return java.util.Arrays.stream(array).allMatch(Pure::valueHashed);
        }
        if (v instanceof java.util.Collection<?> c) {
            return c.stream().allMatch(Pure::valueHashed);
        }
        if (v instanceof java.util.Map<?, ?> m) {
            return m.entrySet().stream().allMatch(e -> valueHashed(e.getKey()) && valueHashed(e.getValue()));
        }
        return false;
    }

    /** A value that is, or holds, a set or map that iterates in no order the JDK specifies. */
    private static boolean unordered(Object v) {
        if (v instanceof java.util.Set<?> set) {
            return !(set instanceof java.util.SortedSet<?> || set instanceof java.util.LinkedHashSet<?>)
                    || set.stream().anyMatch(Pure::unordered);
        }
        if (v instanceof java.util.Map<?, ?> m) {
            return !(m instanceof java.util.SortedMap<?, ?> || m instanceof java.util.LinkedHashMap<?, ?>)
                    || m.entrySet().stream().anyMatch(e -> unordered(e.getKey()) || unordered(e.getValue()));
        }
        if (v instanceof java.util.Collection<?> c) {
            return c.stream().anyMatch(Pure::unordered);
        }
        if (v instanceof Object[] array) {
            return java.util.Arrays.stream(array).anyMatch(Pure::unordered);
        }
        return false;
    }

    private static Value runReal(Evaluator ev, MethodInsnNode mi, Class<?> owner, Value recv, Value[] args, Type ret, String site) {
        Method m = MethodRefs.method(Pure.class.getClassLoader(), new Handle(
                mi.getOpcode() == Opcodes.INVOKESTATIC ? Opcodes.H_INVOKESTATIC : Opcodes.H_INVOKEVIRTUAL, mi.owner, mi.name, mi.desc,
                mi.itf));
        if (m == null) {
            return null;
        }
        Object[] real = new Object[args.length];
        Class<?>[] params = m.getParameterTypes();
        for (int i = 0; i < args.length; i++) {
            real[i] = Evaluator.toJava(((Concrete) args[i]).value(), params[i]);
        }
        Object target = recv == null ? null : ((Concrete) recv).value();
        if (target == null && recv != null) {
            throw new Refused(site, "calls " + mi.name + " on null, which always fails", "fix the value it is called on");
        }
        try {
            m.setAccessible(true);
            return ev.fromJava(m.invoke(target, real), ret);
        } catch (InvocationTargetException e) {
            if (Refused.within(e) != null) {
                throw Refused.within(e); // a refusal of its own, raised by a value the call read
            }
            throw new Refused(site, "calls " + mi.name + " on constants, which always throws " + e.getCause().getClass().getSimpleName(),
                    "fix its arguments");
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static Value symbolic(Evaluator ev, Evaluator.State s, MethodInsnNode mi, Class<?> owner, Value recv, Value[] args,
            Type ret, String site) {
        for (Value a : args) {
            if (Evaluator.taintOf(a) != null) {
                return null;
            }
        }
        if (recv != null && Evaluator.taintOf(recv) != null) {
            return null;
        }
        String owner0 = mi.owner;
        String key = mi.name + mi.desc;
        // strings
        if (owner0.equals("java/lang/String") && recv instanceof Sym || owner0.equals("java/lang/String") && args.length > 0
                && args[0] instanceof Sym) {
            switch (key) {
                case "equals(Ljava/lang/Object;)Z" -> {
                    // equal only to a String: another class is never equal, an unknown one Java tells
                    Class<?> other = exactClass(args[0]);
                    if (other == null) {
                        return null;
                    }
                    if (other != String.class) {
                        nn(ev, s, recv);
                        return new Concrete(0);
                    }
                    if (recv instanceof Sym) {
                        return ev.js(new JsNode.Call("seq", List.of(ev.jsOf(recv), ev.jsOf(args[0]))), boolean.class, recv, args[0]);
                    }
                    return ev.js(new JsNode.Op("===", ev.jsOf(recv), ev.jsOf(args[0])), boolean.class, recv, args[0]);
                }
                case "isEmpty()Z" -> {
                    return ev.js(new JsNode.Op("===", new JsNode.Call("len", List.of(ev.jsOf(recv))), new JsNode.Const(0)),
                            boolean.class, recv);
                }
                case "length()I" -> {
                    return ev.js(new JsNode.Call("len", List.of(ev.jsOf(recv))), int.class, recv);
                }
                case "startsWith(Ljava/lang/String;)Z" -> {
                    return ev.js(new JsNode.Call("starts", List.of(ev.jsOf(recv), ev.jsOf(args[0]))), boolean.class, recv, args[0]);
                }
                case "endsWith(Ljava/lang/String;)Z" -> {
                    return ev.js(new JsNode.Call("ends", List.of(ev.jsOf(recv), ev.jsOf(args[0]))), boolean.class, recv, args[0]);
                }
                case "contains(Ljava/lang/CharSequence;)Z" -> {
                    return ev.js(new JsNode.Call("has", List.of(ev.jsOf(recv), ev.jsOf(args[0]))), boolean.class, recv, args[0]);
                }
                case "hashCode()I" -> {
                    return ev.js(new JsNode.Call("hash", List.of(ev.jsOf(recv))), int.class, recv);
                }
                default -> {
                    // String.valueOf(x), below; any other method of String is not in the language
                }
            }
        }
        if (owner0.equals("java/lang/String") && mi.name.equals("valueOf") && args.length == 1 && args[0] instanceof Sym sym) {
            Sym typed = argTyped(ev, sym, Type.getArgumentTypes(mi.desc)[0]);
            Class<?> raw = Evaluator.rawOf(typed.type());
            // javac writes this call for an object in a + of text: a list or a map is not written by
            // JavaScript as Java writes it ([a, b], {k=v})
            if (!ev.templateSafe(typed) || List.class.isAssignableFrom(raw) || Map.class.isAssignableFrom(raw)) {
                throw Evaluator.notText(raw, site);
            }
            return new Sym(text(typed), String.class, false);
        }
        // boxing and unboxing
        if (boxOwner(owner0) && mi.name.equals("valueOf") && args.length == 1 && args[0] instanceof Sym sym
                && Type.getArgumentTypes(mi.desc)[0].getSort() != Type.OBJECT) {
            Class<?> box = ev.loadType(Type.getReturnType(mi.desc));
            if (box == Character.class && !(sym.expr() instanceof Expr.Js) && Evaluator.rawOf(sym.type()) != char.class
                    && Evaluator.rawOf(sym.type()) != Character.class) {
                // a char the server holds as its code (arms that set it to constants): a code still,
                // told from a character read from outside by being JavaScript
                return new Sym(new Expr.Js(new JsNode.Bind(sym.expr())), box, false);
            }
            return new Sym(sym.expr(), box, false);
        }
        if (boxOwner(owner0) && mi.name.endsWith("Value") && args.length == 0 && recv instanceof Sym sym) {
            Class<?> prim = ev.loadType(ret);
            Class<?> raw = Evaluator.rawOf(sym.type());
            // the value as it is: its own primitive, or an int widened (a long, a double); anything
            // that narrows or truncates (2.5 to 2, 300 to 44) is Java's
            boolean same = box(raw) == box(prim) || (raw == Integer.class || raw == int.class)
                    && (prim == long.class || prim == double.class);
            if (!same) {
                return null;
            }
            nn(ev, s, recv);
            return new Sym(sym.expr(), prim, false);
        }
        // objects
        if (owner0.equals("java/util/Objects")) {
            if (key.equals("equals(Ljava/lang/Object;Ljava/lang/Object;)Z") && ev.scalar(args[0]) && ev.scalar(args[1])) {
                Class<?> a = exactClass(args[0]);
                Class<?> b = exactClass(args[1]);
                if (a == null || b == null) {
                    return null; // a class known only at run time: Java tells
                }
                if (a == Double.class && b == Double.class) {
                    // Java's equals of two doubles compares their bits: NaN equals NaN, and 0.0 is not -0.0.
                    // The server compares their values, and JSON does not keep the sign of a zero
                    return null;
                }
                if (a != b && a != Void.class && b != Void.class) {
                    // values of different classes are never equal: only two nulls are
                    return ev.js(new JsNode.Call("bothnull", List.of(whole(ev, args[0]), whole(ev, args[1]))), boolean.class, args);
                }
                return ev.js(new JsNode.Call("oeq", List.of(whole(ev, args[0]), whole(ev, args[1]))), boolean.class, args);
            }
            if (mi.name.equals("requireNonNull") && args.length == 1) {
                nn(ev, s, args[0]);
                return args[0] instanceof Sym sym ? new Sym(sym.expr(), sym.type(), false) : args[0];
            }
            if (key.equals("requireNonNull(Ljava/lang/Object;Ljava/lang/String;)Ljava/lang/Object;")
                    && args[1] instanceof Concrete text && text.value() instanceof String) {
                // the reason is the author's own text, as a native run has it
                if (args[0] instanceof Sym sym && sym.nullable()) {
                    s.guards.add(ev.here(new JsNode.Call("req", List.of(ev.jsOf(args[0]), new JsNode.Const(text.value())))));
                }
                return args[0] instanceof Sym sym ? new Sym(sym.expr(), sym.type(), false) : args[0];
            }
            return null;
        }
        if (key.equals("equals(Ljava/lang/Object;)Z") && recv instanceof Sym sym && Evaluator.rawOf(sym.type()).isEnum()
                && Evaluator.plainEnum(Evaluator.rawOf(sym.type()))) {
            Class<?> other = exactClass(args[0]);
            if (other == null) {
                return null;
            }
            nn(ev, s, recv);
            if (other != Evaluator.rawOf(sym.type())) {
                return new Concrete(0); // a constant of this enum only
            }
            return ev.js(new JsNode.Op("===", ev.jsOf(recv), ev.jsOf(args[0])), boolean.class, recv, args[0]);
        }
        // immutable lists and maps of values: the server builds them
        if (owner0.equals("java/util/List") && mi.name.equals("of") && !mi.desc.startsWith("([")) {
            List<Expr> items = new java.util.ArrayList<>();
            for (Value a : args) {
                if (a instanceof Concrete c && c.value() == null) {
                    return null; // List.of throws on null: Java's
                }
                nn(ev, s, a); // and on a value that is null when it runs
                items.add(ev.exprOf(a, Object.class, site));
            }
            return new Sym(new Expr.Arr(items), List.class, false);
        }
        if (owner0.equals("java/util/Map") && mi.name.equals("of") && args.length % 2 == 0) {
            java.util.LinkedHashMap<String, Expr> fields = new java.util.LinkedHashMap<>();
            for (int i = 0; i < args.length; i += 2) {
                if (!(args[i] instanceof Concrete k && k.value() instanceof String name) || fields.containsKey(name)
                        || args[i + 1] instanceof Concrete c && c.value() == null) {
                    return null;
                }
                nn(ev, s, args[i + 1]);
                fields.put(name, ev.exprOf(args[i + 1], Object.class, site));
            }
            return new Sym(new Expr.Obj(fields), Map.class, false);
        }
        // lists and maps the server holds
        if (recv instanceof Sym sym && sym.expr() instanceof Expr.Path p) {
            Class<?> raw = Evaluator.rawOf(sym.type());
            if (List.class.isAssignableFrom(raw) || raw == List.class) {
                if (key.equals("size()I")) {
                    nn(ev, s, recv);
                    return new Sym(new Expr.Path(p.path() + ".length()"), int.class, false);
                }
                if (key.equals("isEmpty()Z")) {
                    nn(ev, s, recv);
                    return ev.js(new JsNode.Op("===", new JsNode.Bind(new Expr.Path(p.path() + ".length()")), new JsNode.Const(0)),
                            boolean.class, recv);
                }
                if (key.equals("get(I)Ljava/lang/Object;") && args[0] instanceof Concrete c
                        && Evaluator.intOf(c.value()) >= 0) {
                    // a negative index is Java's: it throws, where the server's [-1] is the last element
                    int i = Evaluator.intOf(c.value());
                    nn(ev, s, recv);
                    s.guards.add(ev.here(new JsNode.Call("idx", List.of(new JsNode.Bind(new Expr.Path(p.path() + ".length()")),
                            new JsNode.Const(i)))));
                    return new Sym(p.index(i), elementType(sym.type(), 0), true);
                }
            }
            if (Map.class.isAssignableFrom(raw) && key.equals("get(Ljava/lang/Object;)Ljava/lang/Object;")
                    && args[0] instanceof Concrete c && c.value() instanceof String k && !k.contains("{") && !k.contains("}")) {
                // (a key with a brace would end the server's ${...} early: Java reads it)
                nn(ev, s, recv);
                return new Sym(p.field(k), elementType(sym.type(), 1), true);
            }
        }
        return null;
    }

    private static Sym argTyped(Evaluator ev, Sym sym, Type declared) {
        Class<?> raw = Evaluator.rawOf(sym.type());
        if (raw == Object.class && declared.getSort() != Type.OBJECT) {
            return new Sym(sym.expr(), ev.loadType(declared), sym.nullable());
        }
        return sym;
    }

    /**
     * A value's text, made in JavaScript: a template that is one ${...} would be the value itself,
     * raw (a null stays null, a number a number). Only for {@code templateSafe} values.
     */
    private static Expr text(Sym s) {
        JsNode v = s.expr() instanceof Expr.Js js ? js.node() : new JsNode.Bind(s.expr());
        Class<?> raw = Evaluator.rawOf(s.type());
        String fn = s.expr() instanceof Expr.Js && (raw == boolean.class || raw == Boolean.class) ? "zstr"
                : s.expr() instanceof Expr.Js && (raw == char.class || raw == Character.class) ? "cstr" : "str";
        return new Expr.Js(new JsNode.Call(fn, List.of(v)));
    }

    private static void nn(Evaluator ev, Evaluator.State s, Value v) {
        if (v instanceof Sym sym && sym.nullable()) {
            s.guards.add(ev.here(new JsNode.Call("nn", List.of(ev.jsOf(v)))));
        }
    }

    /** A value as {@code Objects.equals} reads it: null stays null, where reading a char's code would fail. */
    private static JsNode whole(Evaluator ev, Value v) {
        JsNode js = ev.jsOf(v);
        return js instanceof JsNode.Call c && c.fn().equals("chr") ? new JsNode.Call("chn", c.args()) : js;
    }

    /**
     * The class a value has when it runs, where that is known now: a constant's own, or a final
     * class (String, a box, an enum, a record) a value of the type always has. Void for a constant
     * null, null when only the running code knows.
     */
    static Class<?> exactClass(Value v) {
        if (v instanceof Concrete c) {
            Object o = c.value();
            return o == null ? Void.class : o instanceof Enum<?> e ? e.getDeclaringClass() : o.getClass();
        }
        if (v instanceof Sym s && Evaluator.taintOf(v) == null) {
            Class<?> raw = Evaluator.rawOf(s.type());
            if (raw.isPrimitive()) {
                return box(raw);
            }
            if (raw == String.class || raw.isEnum() || raw.isRecord()
                    || java.lang.reflect.Modifier.isFinal(raw.getModifiers()) && (Number.class.isAssignableFrom(raw)
                            || raw == Boolean.class || raw == Character.class)) {
                return raw;
            }
        }
        return null;
    }

    static Class<?> box(Class<?> c) {
        return !c.isPrimitive() ? c : c == int.class ? Integer.class : c == long.class ? Long.class : c == double.class ? Double.class
                : c == boolean.class ? Boolean.class : c == char.class ? Character.class : c == float.class ? Float.class
                : c == short.class ? Short.class : c == byte.class ? Byte.class : Void.class;
    }

    private static boolean boxOwner(String owner) {
        return owner.equals("java/lang/Integer") || owner.equals("java/lang/Boolean") || owner.equals("java/lang/Double")
                || owner.equals("java/lang/Character") || owner.equals("java/lang/Short") || owner.equals("java/lang/Byte")
                || owner.equals("java/lang/Long") || owner.equals("java/lang/Float") || owner.equals("java/lang/Number");
    }

    private static java.lang.reflect.Type elementType(java.lang.reflect.Type t, int index) {
        if (t instanceof java.lang.reflect.ParameterizedType p && p.getActualTypeArguments().length > index) {
            return p.getActualTypeArguments()[index];
        }
        return Object.class;
    }

    static Object plain(Object v) {
        return Json.plain(v);
    }
}
