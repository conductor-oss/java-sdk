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

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A JavaScript expression the server evaluates (graaljs), over values bound by name: a value is
 * never written into the script, so no user text is ever code. The {@code J} helpers it calls
 * follow Java: {@code J.nn} fails where Java would throw a NullPointerException, int arithmetic
 * wraps at 32 bits. A failure ends the evaluation with the reason the workflow fails with: the
 * exception Java would throw and where ({@code ArithmeticException: / by zero (Loan.decide:105)}),
 * written here, since no host runs the code to ask Java for its own message.
 */
sealed interface JsNode {

    /** A value read by the server: bound as {@code $.bN}. */
    record Bind(Expr value) implements JsNode {}

    /** A number, boolean or null written as is; strings are bound. */
    record Const(Object value) implements JsNode {}

    /** {@code J.<fn>(args)}. */
    record Call(String fn, List<JsNode> args) implements JsNode {}

    /** {@code (a op b)}. */
    record Op(String op, JsNode a, JsNode b) implements JsNode {}

    /** {@code !(a)}. */
    record Not(JsNode a) implements JsNode {}

    /** {@code (test ? a : b)}. */
    record Cond(JsNode test, JsNode a, JsNode b) implements JsNode {}

    /** A check with the place in the code it is made for: a failure in it names that place. */
    record At(String site, JsNode check) implements JsNode {}

    /** Script text and the bindings it reads. */
    final class Script {
        final Map<String, Object> bindings = new LinkedHashMap<>();
        private final Map<Object, String> named = new LinkedHashMap<>();

        /** The JavaScript for a node, binding what it reads. */
        String js(JsNode node) {
            return switch (node) {
                // a value JavaScript computes, alone or in text, is computed here: only what the
                // server can place (constants, paths, text of those) is bound
                case Bind b when b.value() instanceof Expr.Js computed -> js(computed.node());
                case Bind b when b.value() instanceof Expr.Tmpl text && !Expr.placeable(text) -> js(concatenation(text));
                case Bind b -> "$." + bind(Expr.server(b.value()));
                case Const c -> {
                    Object v = c.value();
                    if (v == null) {
                        yield "null";
                    }
                    if (v instanceof Boolean || v instanceof Integer || v instanceof Short || v instanceof Byte) {
                        yield String.valueOf(v);
                    }
                    if (v instanceof Character ch) {
                        yield String.valueOf((int) ch);
                    }
                    // longs, doubles and strings travel as bindings: their text is never JavaScript;
                    // a binding is a task input, which the server reads for ${...}: escaped
                    yield "$." + bind(v instanceof String str ? org.conductoross.conductor.sdk.internal.Entries.escape(str) : v);
                }
                case Call c when c.fn().equals("nn") && c.args().size() == 1 && c.args().get(0) instanceof Bind b
                        && b.value() instanceof Expr.Path p ->
                    // a null read where the server keeps it: the reason says which value
                    "J.nn(" + js(b) + ", " + quote(p.path()) + ")";
                case Call c -> {
                    StringBuilder sb = new StringBuilder("J.").append(c.fn()).append('(');
                    for (int i = 0; i < c.args().size(); i++) {
                        if (i > 0) {
                            sb.append(", ");
                        }
                        sb.append(js(c.args().get(i)));
                    }
                    yield sb.append(')').toString();
                }
                case Op o -> "(" + js(o.a()) + " " + o.op() + " " + js(o.b()) + ")";
                case Not n -> "!(" + js(n.a()) + ")";
                case Cond c -> "(" + js(c.test()) + " ? " + js(c.a()) + " : " + js(c.b()) + ")";
                case At a -> a.site() == null ? js(a.check()) : "(AT = " + quote(a.site()) + ", " + js(a.check()) + ")";
            };
        }

        /**
         * Text with a computed part, as JavaScript: its parts joined. A computed part is already
         * text (the template holds it converted); any other part is written as the server writes it.
         */
        private static JsNode concatenation(Expr.Tmpl text) {
            JsNode out = new Const("");
            for (Object part : text.parts()) {
                JsNode node = part instanceof String s ? new Const(s)
                        : part instanceof Expr.Js computed ? computed.node()
                        : new Call("str", List.of(new Bind((Expr) part)));
                out = new Op("+", out, node);
            }
            return out;
        }

        /** Binds a value (its server form) under a short name, once per distinct value. */
        String bind(Object serverValue) {
            return named.computeIfAbsent(serverValue, v -> {
                String name = "b" + bindings.size();
                bindings.put(name, v);
                return name;
            });
        }
    }

    /**
     * The helpers a script may call. Inputs are canonical JSON (the Java type's own encoding), so
     * they convert nothing: they only fail where Java throws. A script carries only those it calls.
     */
    Map<String, String> HELPERS = helpers();

    private static Map<String, String> helpers() {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("nn", "function (v, what) { if (v === null || v === undefined) { throw new Fail('NullPointerException'"
                + " + (what ? ': ' + what + ' is null' : '')); } return v; }");
        h.put("fail", "function (why) { throw new Fail(why); }");
        // a branch's step that can fail, read after the join: one that failed fails the run as the
        // server words a task's failure; a reason a branch kept fails it with that reason
        h.put("ran", "function (s) { return s !== 'COMPLETED_WITH_ERRORS' && s !== 'FAILED' && s !== 'FAILED_WITH_TERMINAL_ERROR'"
                + " && s !== 'TIMED_OUT' && s !== 'CANCELED'; }");
        h.put("stepok", "function (s, id, why) { if (s === 'COMPLETED_WITH_ERRORS' || s === 'FAILED' || s === 'FAILED_WITH_TERMINAL_ERROR'"
                + " || s === 'TIMED_OUT' || s === 'CANCELED') { throw new Fail('Task ' + id + ' failed with status: FAILED and reason: \\''"
                + " + why + '\\'', true); } return true; }");
        h.put("none", "function (v) { return v === null || v === undefined; }");
        h.put("thrown", "function (why) { if (why !== null && why !== undefined) { throw new Fail(why, true); } return true; }");
        // Objects.requireNonNull with the author's message: the reason is Java's own, with no site
        h.put("req", "function (v, text) { if (v === null || v === undefined) { throw new Fail('NullPointerException: ' + text, true); }"
                + " return v; }");
        // checks made for their failure alone, all of them: a path's own, chosen by its tests
        h.put("all", "function () { return true; }");
        h.put("eq", "function (a, b) { return a === b; }");
        h.put("oeq", "function (a, b) { return a === b || (a !== null && a !== undefined && a === b); }");
        h.put("seq", "function (a, b) { return J.nn(a) === b; }");
        h.put("len", "function (s) { return J.nn(s).length; }");
        h.put("starts", "function (s, p) { return J.nn(s).startsWith(J.nn(p)); }");
        h.put("ends", "function (s, p) { return J.nn(s).endsWith(J.nn(p)); }");
        h.put("has", "function (s, p) { return J.nn(s).indexOf(J.nn(p)) >= 0; }");
        h.put("hash", "function (s) { s = J.nn(s); var h = 0; for (var i = 0; i < s.length; i++) { h = (31 * h + s.charCodeAt(i)) | 0; } return h; }");
        h.put("chr", "function (s) { return J.nn(s).charCodeAt(0); }");
        // a boxed Character that is compared, not read: null stays null
        h.put("chn", "function (s) { return s === null || s === undefined ? null : s.charCodeAt(0); }");
        h.put("imul", "function (a, b) { return Math.imul(a, b); }");
        h.put("idiv", "function (a, b) { if (b === 0) { throw new Fail('ArithmeticException: / by zero'); } return (a / b) | 0; }");
        h.put("irem", "function (a, b) { if (b === 0) { throw new Fail('ArithmeticException: / by zero'); } return (a % b) | 0; }");
        h.put("dcmpl", "function (a, b) { return a > b ? 1 : a === b ? 0 : a < b ? -1 : -1; }");
        h.put("dcmpg", "function (a, b) { return a > b ? 1 : a === b ? 0 : a < b ? -1 : 1; }");
        h.put("key", "function (v) { return v === null || v === undefined ? 'null' : String(v); }");
        h.put("str", "function (v) { return v === null || v === undefined ? 'null' : String(v); }");
        // a boolean javac computed as 1 or 0, as Java has it; a char as its code
        h.put("z", "function (v) { return v === true || v === 1; }");
        h.put("num", "function (v) { return typeof v === 'string' ? Number(v) : v; }");
        // a cast Java checks: a value of another kind fails where Java throws ClassCastException
        h.put("ck", "function (v, t) { if (v !== null && v !== undefined && typeof v !== t) { throw new Fail('ClassCastException: not a '"
                + " + (t === 'string' ? 'String' : 'Boolean')); } return true; }");
        // List.get: an index out of range fails where Java throws IndexOutOfBoundsException
        h.put("idx", "function (n, i) { if (!(i >= 0 && i < n)) { throw new Fail('IndexOutOfBoundsException: index ' + i + ', size ' + n); }"
                + " return true; }");
        // Objects.equals of values of different classes: equal only when both are null
        h.put("bothnull", "function (a, b) { return (a === null || a === undefined) && (b === null || b === undefined); }");
        h.put("zstr", "function (v) { return v === true || v === 1 ? 'true' : 'false'; }");
        // a boxed Character may be null, which stays null
        h.put("cstr", "function (v) { return v === null || v === undefined ? null : String.fromCharCode(v); }");
        return h;
    }

    /** The helpers {@code code} calls, and those they call, as the object {@code J}. */
    static String prelude(String code) {
        java.util.Set<String> used = new java.util.LinkedHashSet<>();
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("J\\.(\\w+)\\(").matcher(code);
        while (m.find()) {
            used.add(m.group(1));
        }
        // a helper's own calls: nn is the only one they make
        for (String name : List.copyOf(used)) {
            if (HELPERS.getOrDefault(name, "").contains("J.nn(")) {
                used.add("nn");
            }
        }
        StringBuilder sb = new StringBuilder("function Fail(why, exact) { this.why = why; this.exact = exact; }\nvar AT = '';\nvar J = {");
        boolean first = true;
        for (String name : HELPERS.keySet()) {
            if (used.contains(name)) {
                sb.append(first ? "\n  " : ",\n  ").append(name).append(": ").append(HELPERS.get(name));
                first = false;
            }
        }
        return sb.append("\n};").toString();
    }

    /** The case of a SWITCH whose script ran with no failure and has no case of its own to name. */
    String OK = "ok";

    /**
     * A script that evaluates {@code body} (statements that {@code return} a case) and, where Java
     * would have thrown, answers the reason the workflow fails with instead: no case has that key,
     * so the SWITCH takes its default, which ends the workflow with it.
     */
    static String program(String body) {
        return prelude(body) + "\n(function () { try {\n" + body
                + "\n} catch (e) { if (e instanceof Fail) { return e.exact ? e.why : e.why + ' (' + AT + ')'; } throw e; } })();";
    }

    /** {@code AT = '<site>';}: where the code that follows is, for the reason of a failure in it. */
    static String at(String site) {
        return site == null ? "" : "AT = " + quote(site) + "; ";
    }

    /** Text as a JavaScript string literal. */
    static String quote(String text) {
        StringBuilder sb = new StringBuilder("'");
        for (char c : text.toCharArray()) {
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '\'' -> sb.append("\\'");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                default -> {
                    if (c < 0x20 || c == '\u2028' || c == '\u2029') {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('\'').toString();
    }
}
