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
package compiled.core;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import javax.lang.model.element.AnnotationMirror;
import javax.lang.model.element.AnnotationValue;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.Modifier;
import javax.lang.model.element.RecordComponentElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.element.VariableElement;
import javax.lang.model.type.DeclaredType;
import javax.lang.model.type.TypeKind;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;
import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.StandardJavaFileManager;
import javax.tools.ToolProvider;

import com.sun.source.tree.AssignmentTree;
import com.sun.source.tree.BinaryTree;
import com.sun.source.tree.BlockTree;
import com.sun.source.tree.CaseTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.CompoundAssignmentTree;
import com.sun.source.tree.ConditionalExpressionTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.ExpressionTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.IfTree;
import com.sun.source.tree.LambdaExpressionTree;
import com.sun.source.tree.LiteralTree;
import com.sun.source.tree.MemberReferenceTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.NewClassTree;
import com.sun.source.tree.ParenthesizedTree;
import com.sun.source.tree.ReturnTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.SwitchExpressionTree;
import com.sun.source.tree.SwitchTree;
import com.sun.source.tree.ThrowTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.TypeCastTree;
import com.sun.source.tree.UnaryTree;
import com.sun.source.tree.VariableTree;
import com.sun.source.tree.YieldTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.Trees;
import compiled.core.Core.E;
import compiled.core.Core.S;
import compiled.core.Core.Scalar;
import compiled.core.Core.Type;

/**
 * The Java binding, read from source: what each Java form of a workflow method is in the core
 * language. Every form is a syntactic rewriting with Java's meaning made explicit: where Java
 * throws a NullPointerException the core program has a {@code need}, where Java evaluates left to
 * right the core program has its statements in that order. A form with no rewriting is not read:
 * {@link NotRead} says whether a rule of determinism excludes it, the language has no word for it,
 * or only this reader does not cover it.
 *
 * <p>The SDK's compiler reads class files; this reads the same methods from their source, to
 * check the core language against the code people write. It is not part of the compiler.
 */
public final class JavaReader {

    /** Why a method has no program in the core language. */
    public enum Why {
        /** A rule of determinism excludes the code. */
        RULE,
        /** The code is deterministic, and the language has no word for it. */
        OUTSIDE,
        /** This reader does not cover the Java form (the compiler may). */
        UNREAD
    }

    public static final class NotRead extends RuntimeException {
        public final Why why;
        public final String rule;

        NotRead(Why why, String rule, String message) {
            super(message);
            this.why = why;
            this.rule = rule;
        }
    }

    /** A program, and what in it the compiler's translation to Conductor does not do. */
    public record Read(Core.Program program, List<String> limits) {}

    private record Found(CompilationUnitTree unit, TreePath path, String workflow, boolean compiled) {}

    private static final String SDK = "org.conductoross.conductor.sdk.";
    private static final String CONDUCTOR = SDK + "Conductor";
    private static final String WORKER_TASK = "com.netflix.conductor.sdk.workflow.task.WorkerTask";
    private static final String INPUT_PARAM = "com.netflix.conductor.sdk.workflow.task.InputParam";
    private static final String OUTPUT_PARAM = "com.netflix.conductor.sdk.workflow.task.OutputParam";
    private static final String WORKFLOW = SDK + "Workflow";
    /** The classes of the SDK whose methods are the steps of a workflow. */
    private static final Set<String> STEPS = Set.of(CONDUCTOR, CONDUCTOR + ".Switch", CONDUCTOR + ".SwitchStart", SDK + "TaskCall",
            SDK + "HttpCall", SDK + "LlmCall");
    /** The exceptions a workflow throws to fail with a reason. */
    private static final Set<String> THROWN = Set.of("java.lang.IllegalStateException", "java.lang.IllegalArgumentException",
            "java.lang.RuntimeException", "java.lang.UnsupportedOperationException", SDK + "WorkflowFailedException");

    private final Trees trees;
    private final Elements elements;
    private final Map<String, Found> workflows = new LinkedHashMap<>();
    /** The methods and constructors written in the sources: the Java compiler adds others of its own. */
    private final Set<Tree> written = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    /** Compiles the sources into {@code out} and gives a loader of their classes: what the compiler under test reads. */
    public static ClassLoader classes(List<Path> sources, Path out, ClassLoader parent) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, null);
        try {
            java.nio.file.Files.createDirectories(out);
            boolean ok = compiler.getTask(null, files, diagnostics, List.of("-proc:none", "-parameters", "-g", "-nowarn", "-d", out.toString(),
                    "-classpath", System.getProperty("java.class.path")), null, files.getJavaFileObjectsFromPaths(sources)).call();
            if (!ok) {
                throw new IllegalStateException("javac: " + diagnostics.getDiagnostics());
            }
            return new java.net.URLClassLoader(new java.net.URL[] {out.toUri().toURL()}, parent);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public JavaReader(List<Path> sources) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        DiagnosticCollector<JavaFileObject> diagnostics = new DiagnosticCollector<>();
        StandardJavaFileManager files = compiler.getStandardFileManager(diagnostics, null, null);
        JavacTask task = (JavacTask) compiler.getTask(null, files, diagnostics,
                List.of("-proc:none", "-parameters", "-classpath", System.getProperty("java.class.path")), null,
                files.getJavaFileObjectsFromPaths(sources));
        List<CompilationUnitTree> units = new ArrayList<>();
        try {
            task.parse().forEach(units::add);
            for (CompilationUnitTree unit : units) {
                new TreePathScanner<Void, Void>() {
                    @Override
                    public Void visitMethod(MethodTree m, Void v) {
                        written.add(m);
                        return super.visitMethod(m, v);
                    }
                }.scan(unit, null);
            }
            task.analyze();
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        for (Diagnostic<? extends JavaFileObject> d : diagnostics.getDiagnostics()) {
            if (d.getKind() == Diagnostic.Kind.ERROR) {
                throw new IllegalStateException("javac: " + d);
            }
        }
        trees = Trees.instance(task);
        elements = task.getElements();
        for (CompilationUnitTree unit : units) {
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethod(MethodTree m, Void v) {
                    Element el = trees.getElement(getCurrentPath());
                    AnnotationMirror wf = el == null ? null : annotation(el, WORKFLOW);
                    if (wf != null) {
                        Object name = value(wf, "name");
                        String named = name == null || name.toString().isEmpty() ? m.getName().toString() : name.toString();
                        // two classes may give their workflows one name: the later ones are told apart by their class
                        String key = workflows.containsKey(named) ? named + " in " + el.getEnclosingElement().getSimpleName() : named;
                        workflows.put(key, new Found(unit, getCurrentPath(), named, Boolean.TRUE.equals(value(wf, "compiled"))));
                    }
                    return super.visitMethod(m, v);
                }
            }.scan(unit, null);
        }
    }

    /** The names of the workflows in the sources. */
    public Set<String> workflows() {
        return workflows.keySet();
    }

    public boolean compiled(String workflow) {
        return workflows.get(workflow).compiled();
    }

    /** The workflow's name, as its annotation gives it. */
    public String name(String workflow) {
        return workflows.get(workflow).workflow();
    }

    /** The name of the Java method. */
    public String method(String workflow) {
        return ((MethodTree) workflows.get(workflow).path().getLeaf()).getName().toString();
    }

    /** The binary name of the class that declares the workflow's method. */
    public String owner(String workflow) {
        Found f = workflows.get(workflow);
        return elements.getBinaryName((TypeElement) trees.getElement(f.path()).getEnclosingElement()).toString();
    }

    /** The workflow's method in the core language. */
    public Read read(String workflow) {
        Found f = workflows.get(workflow);
        if (f == null) {
            throw new IllegalArgumentException("no workflow " + workflow + " in the sources");
        }
        return new Method(f).program();
    }

    private AnnotationMirror annotation(Element el, String type) {
        for (AnnotationMirror am : el.getAnnotationMirrors()) {
            if (((TypeElement) am.getAnnotationType().asElement()).getQualifiedName().contentEquals(type)) {
                return am;
            }
        }
        return null;
    }

    private Object value(AnnotationMirror am, String name) {
        for (Map.Entry<? extends ExecutableElement, ? extends AnnotationValue> e : elements.getElementValuesWithDefaults(am).entrySet()) {
            if (e.getKey().getSimpleName().contentEquals(name)) {
                return e.getValue().getValue();
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ Java types

    private enum NK { INT, CHAR, LONG, DOUBLE, FLOAT, BOOL, TEXT, ENUM, RECORD, LIST, MAP, ANY, VOID, OTHER }

    /** A Java type as the binding sees it: its kind, and whether a value of it can be null. */
    private record JT(NK kind, boolean nullable, TypeMirror type) {}

    private JT jt(TypeMirror t) {
        if (t == null) {
            return new JT(NK.OTHER, true, null);
        }
        switch (t.getKind()) {
            case INT, SHORT, BYTE:
                return new JT(NK.INT, false, t);
            case CHAR:
                return new JT(NK.CHAR, false, t);
            case LONG:
                return new JT(NK.LONG, false, t);
            case DOUBLE:
                return new JT(NK.DOUBLE, false, t);
            case FLOAT:
                return new JT(NK.FLOAT, false, t);
            case BOOLEAN:
                return new JT(NK.BOOL, false, t);
            case VOID:
                return new JT(NK.VOID, false, t);
            case NULL:
                return new JT(NK.ANY, true, t);
            case TYPEVAR, WILDCARD, INTERSECTION:
                return new JT(NK.ANY, true, t);
            case DECLARED:
                TypeElement te = (TypeElement) ((DeclaredType) t).asElement();
                String name = te.getQualifiedName().toString();
                return switch (name) {
                    case "java.lang.String", "java.lang.CharSequence" -> new JT(NK.TEXT, true, t);
                    case "java.lang.Integer", "java.lang.Short", "java.lang.Byte" -> new JT(NK.INT, true, t);
                    case "java.lang.Character" -> new JT(NK.CHAR, true, t);
                    case "java.lang.Long" -> new JT(NK.LONG, true, t);
                    case "java.lang.Double" -> new JT(NK.DOUBLE, true, t);
                    case "java.lang.Float" -> new JT(NK.FLOAT, true, t);
                    case "java.lang.Boolean" -> new JT(NK.BOOL, true, t);
                    case "java.lang.Void" -> new JT(NK.VOID, true, t);
                    case "java.lang.Object" -> new JT(NK.ANY, true, t);
                    case "java.util.List" -> new JT(NK.LIST, true, t);
                    case "java.util.Map" -> new JT(NK.MAP, true, t);
                    default -> te.getKind() == ElementKind.ENUM ? new JT(NK.ENUM, true, t)
                            : te.getKind() == ElementKind.RECORD ? new JT(NK.RECORD, true, t) : new JT(NK.OTHER, true, t);
                };
            default:
                return new JT(NK.OTHER, true, t);
        }
    }

    /** Whether values of the type travel as {@code {"result": value}}: all but objects. */
    private static boolean wrapped(JT t) {
        return switch (t.kind()) {
            case RECORD, MAP, ANY, OTHER, VOID -> false;
            default -> true;
        };
    }

    // ------------------------------------------------------------------ one method

    private final class Method {
        private final Found found;
        private final CompilationUnitTree unit;
        private final MethodTree tree;
        private final ExecutableElement element;
        private final String owner;
        private final Map<String, LinkedHashMap<String, Type>> records = new LinkedHashMap<>();
        private final Deque<Map<String, String>> scopes = new ArrayDeque<>();
        private final Set<String> names = new HashSet<>();
        private final List<String> limits = new ArrayList<>();
        private final Map<Tree, Boolean> effects = new IdentityHashMap<>();
        /** Branches started with async and not yet joined, by the Java variable that holds each: those of the code being read. */
        private LinkedHashMap<String, Core.Branch> started = new LinkedHashMap<>();
        /** Lambdas the method keeps in a variable: each is read where it is called. */
        private final Map<String, TreePath> lambdas = new HashMap<>();
        /** The result of a joined branch, by the Java variable of its Future. */
        private final Map<String, String> joined = new HashMap<>();
        private final Set<String> computedDoubles = new HashSet<>();
        private List<S> out = new ArrayList<>();
        private int temps;
        /**
         * The constants the variables hold where the reader is. Java's compiler and the workflow
         * compiler compute with constants when the code is compiled: a decision on constants is
         * taken then, a loop decided on constants is its turns written one after another, and an
         * operation on constants is its result.
         */
        private Map<String, Core.Const> known = new HashMap<>();
        /** The types of the variables, where the program gives them. */
        private final Map<String, Type> types = new HashMap<>();
        /** The code being read has returned or failed: what follows it is never run, and is not read. */
        private boolean ended;
        private boolean armEnded;
        /** A break or a continue was read in the loop being unrolled. */
        private boolean leaving;
        private boolean nextTurn;
        /** What a break would leave: a loop being unrolled ('L') or a case ('S'). */
        private final Deque<Character> breaks = new ArrayDeque<>();
        /** The Java type the code being read returns to: the workflow's, or a lambda's. */
        private JT returns;

        Method(Found found) {
            this.found = found;
            this.unit = found.unit();
            this.tree = (MethodTree) found.path().getLeaf();
            this.element = (ExecutableElement) trees.getElement(found.path());
            String binary = elements.getBinaryName((TypeElement) element.getEnclosingElement()).toString();
            this.owner = binary.substring(binary.lastIndexOf('.') + 1);
        }

        Read program() {
            for (Element member : element.getEnclosingElement().getEnclosedElements()) {
                for (String handler : List.of("Signal", "Update", "Query")) {
                    if (annotation(member, SDK + handler) != null) {
                        throw new NotRead(Why.OUTSIDE, null, "the workflow's class has a handler (" + member.getSimpleName() + ", @" + handler
                                + "): a run asks and is answered, and the language has no way to be told something it did not ask");
                    }
                }
            }
            scopes.push(new HashMap<>());
            LinkedHashMap<String, Type> input = new LinkedHashMap<>();
            List<? extends VariableElement> params = element.getParameters();
            String whole = null;
            if (params.size() == 1 && !wrapped(jt(params.get(0).asType()))) {
                JT t = jt(params.get(0).asType());
                whole = declare(params.get(0).getSimpleName().toString());
                input.put(whole, Core.base(core(t)));
                types.put(whole, Core.base(core(t)));
            } else {
                for (VariableElement p : params) {
                    String key = inputName(p);
                    names.add(key);
                    scopes.peek().put(p.getSimpleName().toString(), key);
                    input.put(key, core(jt(p.asType())));
                    types.put(key, core(jt(p.asType())));
                }
            }
            returns = jt(element.getReturnType());
            Type output = returns.kind() == NK.VOID ? null : core(returns);
            List<? extends StatementTree> body = tree.getBody().getStatements();
            for (StatementTree s : body) {
                statement(sub(found.path(), s));
            }
            if (!started.isEmpty()) {
                throw new NotRead(Why.RULE, "order", "starts a branch with async that join never waits for");
            }
            if (returns.kind() == NK.VOID) {
                limit("returns nothing (" + site(tree) + ")");
            }
            String site = site(body.isEmpty() ? tree : body.get(0));
            return new Read(new Core.Program(found.workflow(), input, whole, output, wrapped(returns), records, out, site), limits);
        }

        // -------------------------------------------------------------- names and places

        private String declare(String javaName) {
            String name = javaName;
            for (int n = 2; !names.add(name); n++) {
                name = javaName + "$" + n;
            }
            scopes.peek().put(javaName, name);
            return name;
        }

        private String temp() {
            String name = "t" + ++temps;
            while (!names.add(name)) {
                name = "t" + ++temps;
            }
            return name;
        }

        private String lookup(String javaName) {
            for (Map<String, String> scope : scopes) {
                String name = scope.get(javaName);
                if (name != null) {
                    return name;
                }
            }
            if (started.containsKey(javaName) || joined.containsKey(javaName)) {
                throw new NotRead(Why.RULE, "order", "uses the branch " + javaName + " as a value: a branch is waited for with join, and"
                        + " read with resultNow()");
            }
            throw new NotRead(Why.UNREAD, null, "the variable " + javaName + " is not one this reader declared");
        }

        /** A variable read: the constant it holds here, or the variable. */
        private E read(String var) {
            Core.Const c = known.get(var);
            return c != null ? c : new Core.Var(var);
        }

        private void limit(String note) {
            if (!limits.contains(note)) {
                limits.add(note);
            }
        }

        private void emit(S s) {
            switch (s) {
                case Core.Let l -> {
                    hold(l.var(), l.value());
                    if (l.type() != null) {
                        types.put(l.var(), l.type());
                    }
                }
                case Core.Set x -> hold(x.var(), x.value());
                case Core.Step st -> {
                    known.remove(st.var());
                    if (st.var() != null && st.declares()) {
                        types.put(st.var(), st.call().result());
                    }
                }
                case Core.Many m -> known.remove(m.var());
                case Core.Return r -> ended = true;
                case Core.Fail f -> ended = true;
                default -> { }
            }
            this.out.add(s);
        }

        private void hold(String var, E value) {
            if (value instanceof Core.Const c) {
                known.put(var, c);
            } else {
                known.remove(var);
            }
        }

        /** An operation: on constants, its result. One that can only fail is left to fail when the workflow runs. */
        private E op(String name, List<E> args, String site) {
            Core.Op made = new Core.Op(name, args, site);
            Ops.Def def = Ops.TABLE.get(name);
            Object[] values = new Object[args.size()];
            for (int n = 0; n < values.length; n++) {
                if (!(args.get(n) instanceof Core.Const c)) {
                    return made;
                }
                values[n] = c.value() instanceof Character ch ? String.valueOf(ch) : c.value();
            }
            if (def == null) {
                return made;
            }
            Object v;
            try {
                v = def.fn().apply(values);
            } catch (Ops.Fault fault) {
                // an operation on constants that has no result is left for the run, which fails when it reaches it
                if (!fault.kind.equals(Ops.ZERO)) {
                    limit("always fails: " + Run.Reasons.of(fault, site));
                }
                return made;
            } catch (RuntimeException e) {
                return made;
            }
            if (name.equals("need")) {
                return args.get(0);
            }
            return switch (def.result()) {
                case INT -> new Core.Const(((Number) v).intValue(), Scalar.INT);
                case DOUBLE -> new Core.Const(((Number) v).doubleValue(), Scalar.DOUBLE);
                case BOOL -> new Core.Const(v, Scalar.BOOL);
                case TEXT -> new Core.Const(v, Scalar.TEXT);
                case CHAR -> new Core.Const(v instanceof String str && str.length() == 1 ? (Object) str.charAt(0) : v, Scalar.CHAR);
                default -> made;
            };
        }

        /** Text of parts: constants beside each other are one constant, written as Java writes them. */
        private E text(List<E> parts) {
            List<E> flat = new ArrayList<>();
            for (E part : parts) {
                if (part instanceof Core.Text inner) {
                    flat.addAll(inner.parts());
                } else {
                    flat.add(part);
                }
            }
            List<E> merged = new ArrayList<>();
            for (E part : flat) {
                if (part instanceof Core.Const c && !merged.isEmpty() && merged.get(merged.size() - 1) instanceof Core.Const before) {
                    merged.set(merged.size() - 1, new Core.Const(javaText(before) + javaText(c), Scalar.TEXT));
                } else {
                    merged.add(part);
                }
            }
            if (merged.size() == 1 && merged.get(0) instanceof Core.Const c) {
                return new Core.Const(javaText(c), Scalar.TEXT);
            }
            return new Core.Text(merged);
        }

        private static String javaText(Core.Const c) {
            return String.valueOf(c.value());
        }

        /** The value of a tree the compiler knows when it compiles, or null. */
        private Object constantValue(TreePath p) {
            Object c = constant(p);
            if (c == null && !effectful(p)) {
                try {
                    if (expr(p) instanceof Core.Const k && !(k.value() == null)) {
                        return k.value();
                    }
                } catch (NotRead e) {
                    return null;
                }
            }
            return c;
        }

        private TreePath sub(TreePath parent, Tree child) {
            return new TreePath(parent, child);
        }

        private JT typeOf(TreePath p) {
            JT t = jt(trees.getTypeMirror(p));
            Tree leaf = p.getLeaf();
            while (leaf instanceof ParenthesizedTree par) {
                leaf = par.getExpression();
            }
            if (t.kind() == NK.ANY && leaf instanceof ConditionalExpressionTree c) {
                // Java types a ?: given to an Object by that Object: its own type is its arms'
                JT a = typeOf(sub(p, c.getTrueExpression()));
                JT b = typeOf(sub(p, c.getFalseExpression()));
                boolean aNull = a.type() != null && a.type().getKind() == TypeKind.NULL;
                boolean bNull = b.type() != null && b.type().getKind() == TypeKind.NULL;
                if (aNull != bNull) {
                    return aNull ? b : a;
                }
                if (a.kind() == b.kind()) {
                    return a.nullable() ? a : b;
                }
            }
            return t;
        }

        private long line(Tree t, boolean end) {
            long pos = end ? trees.getSourcePositions().getEndPosition(unit, t) : trees.getSourcePositions().getStartPosition(unit, t);
            return unit.getLineMap().getLineNumber(pos);
        }

        private String site(Tree t) {
            return owner + "." + tree.getName() + ":" + line(t, false);
        }

        /** Where a call is: the line of its name, which is where the class file says the call is. */
        private String callSite(MethodInvocationTree inv) {
            return owner + "." + tree.getName() + ":" + line(inv.getMethodSelect(), true);
        }

        private NotRead rule(String rule, String message, Tree at) {
            return new NotRead(Why.RULE, rule, message + " (" + site(at) + ")");
        }

        private NotRead outside(String message, Tree at) {
            return new NotRead(Why.OUTSIDE, null, message + " (" + site(at) + ")");
        }

        private NotRead unread(String message, Tree at) {
            return new NotRead(Why.UNREAD, null, message + " (" + site(at) + ")");
        }

        // -------------------------------------------------------------- types

        private Type core(JT t) {
            Type base = switch (t.kind()) {
                case INT -> Scalar.INT;
                case CHAR -> Scalar.CHAR;
                case LONG -> Scalar.LONG;
                case DOUBLE -> Scalar.DOUBLE;
                case BOOL -> Scalar.BOOL;
                case TEXT -> Scalar.TEXT;
                case ANY -> Core.AnyT.ANY;
                case VOID -> Core.NullT.NULL;
                case ENUM -> {
                    TypeElement te = (TypeElement) ((DeclaredType) t.type()).asElement();
                    plain(te);
                    List<String> constants = new ArrayList<>();
                    for (Element e : te.getEnclosedElements()) {
                        if (e.getKind() == ElementKind.ENUM_CONSTANT) {
                            constants.add(e.getSimpleName().toString());
                        }
                    }
                    yield new Core.EnumT(te.getSimpleName().toString(), constants);
                }
                case RECORD -> {
                    TypeElement te = (TypeElement) ((DeclaredType) t.type()).asElement();
                    String name = te.getSimpleName().toString();
                    if (!records.containsKey(name)) {
                        plain(te);
                        LinkedHashMap<String, Type> fields = new LinkedHashMap<>();
                        records.put(name, fields); // before its fields: a record may hold itself
                        for (RecordComponentElement rc : te.getRecordComponents()) {
                            fields.put(rc.getSimpleName().toString(), core(jt(rc.asType())));
                        }
                    }
                    yield new Core.RecordT(name);
                }
                case LIST -> new Core.ListT(argument(t, 0));
                case MAP -> {
                    List<? extends TypeMirror> args = ((DeclaredType) t.type()).getTypeArguments();
                    if (args.size() == 2 && jt(args.get(0)).kind() != NK.TEXT && jt(args.get(0)).kind() != NK.ANY) {
                        throw new NotRead(Why.RULE, "values", "a map whose keys are not text: a JSON object has text keys");
                    }
                    yield new Core.MapT(argument(t, 1));
                }
                case FLOAT -> throw new NotRead(Why.OUTSIDE, null, "a float: the language has int, long and double");
                case OTHER -> throw new NotRead(Why.OUTSIDE, null, "the type " + t.type() + " is not a value type");
            };
            return t.nullable() ? Core.opt(base) : base;
        }

        /**
         * The binding's condition on an enum and a record: that it is what the language's type is.
         * An enum whose text is not its name, or a record that is not exactly its components, is
         * Java's own, and the language has no word for it.
         */
        private void plain(TypeElement te) {
            boolean record = te.getKind() == ElementKind.RECORD;
            if (trees.getTree(te) == null) {
                throw new NotRead(Why.UNREAD, null, "the type " + te.getSimpleName() + " is not in the sources read");
            }
            for (Element e : te.getEnclosedElements()) {
                boolean explicit = written.contains(trees.getTree(e));
                if (e.getKind() == ElementKind.ENUM_CONSTANT && trees.getTree(e) instanceof VariableTree constant
                        && constant.getInitializer() instanceof NewClassTree made && made.getClassBody() != null) {
                    throw new NotRead(Why.OUTSIDE, null, "the enum " + te.getSimpleName() + " has a constant with a body of its own");
                }
                boolean jackson = e.getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().toString().contains("jackson"));
                if (jackson) {
                    throw new NotRead(Why.OUTSIDE, null, te.getSimpleName() + " has a Jackson annotation: its JSON is not its structure");
                }
                if (!(e instanceof ExecutableElement m) || !explicit) {
                    continue;
                }
                String name = m.getSimpleName().toString();
                if (!record && name.equals("toString") && m.getParameters().isEmpty()) {
                    throw new NotRead(Why.OUTSIDE, null, "the enum " + te.getSimpleName() + " has a toString of its own: its text is not its name");
                }
                if (record && (e.getKind() == ElementKind.CONSTRUCTOR
                        || m.getParameters().isEmpty() && (name.matches("(get|is)[A-Z].*")
                                || te.getRecordComponents().stream().anyMatch(rc -> rc.getSimpleName().contentEquals(name))))) {
                    throw new NotRead(Why.OUTSIDE, null, "the record " + te.getSimpleName() + " has a constructor, an accessor or a getter of its"
                            + " own: it is not exactly its components");
                }
            }
            if (te.getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().toString().contains("jackson"))) {
                throw new NotRead(Why.OUTSIDE, null, te.getSimpleName() + " has a Jackson annotation: its JSON is not its structure");
            }
            for (TypeMirror implemented : te.getInterfaces()) {
                if (implemented instanceof DeclaredType dt && dt.asElement() instanceof TypeElement ie) {
                    boolean annotated = ie.getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().toString().contains("jackson"))
                            || ie.getEnclosedElements().stream().anyMatch(m -> m.getAnnotationMirrors().stream()
                                    .anyMatch(a -> a.getAnnotationType().toString().contains("jackson")));
                    if (annotated) {
                        throw new NotRead(Why.OUTSIDE, null, te.getSimpleName() + " implements " + ie.getSimpleName()
                                + ", which has a Jackson annotation: its JSON is not its structure");
                    }
                }
            }
        }

        private Type argument(JT t, int index) {
            List<? extends TypeMirror> args = ((DeclaredType) t.type()).getTypeArguments();
            return args.size() > index ? core(jt(args.get(index))) : Core.AnyT.ANY;
        }

        private String inputName(VariableElement p) {
            AnnotationMirror ip = annotation(p, INPUT_PARAM);
            return ip != null ? String.valueOf(value(ip, "value")) : p.getSimpleName().toString();
        }

        // -------------------------------------------------------------- statements

        private void block(TreePath p, Tree body) {
            scopes.push(new HashMap<>());
            if (body instanceof BlockTree b) {
                for (StatementTree s : b.getStatements()) {
                    statement(sub(p, s));
                }
            } else {
                statement(sub(p, body));
            }
            scopes.pop();
        }

        /** Reads statements into a list of their own: the arm of a decision, a branch. */
        private List<S> arm(Runnable body) {
            List<S> saved = out;
            Map<String, Core.Const> before = new HashMap<>(known);
            boolean wasEnded = ended;
            out = new ArrayList<>();
            ended = false;
            try {
                body.run();
                if (leaving || nextTurn) {
                    throw new NotRead(Why.RULE, "bounded", "leaves a loop, or goes to its next turn, on a value known only when the workflow"
                            + " runs: how many turns a loop takes is known when the workflow is compiled");
                }
                return out;
            } finally {
                // a variable the arm set holds, after it, what the arm gave it or what it held before
                known = before;
                forget(out);
                armEnded = ended;
                ended = wasEnded;
                out = saved;
            }
        }

        private void forget(List<S> statements) {
            for (S s : statements) {
                switch (s) {
                    case Core.Let l -> known.remove(l.var());
                    case Core.Set x -> known.remove(x.var());
                    case Core.Step st -> known.remove(st.var());
                    case Core.Many m -> known.remove(m.var());
                    case Core.IfS i -> {
                        forget(i.then());
                        forget(i.otherwise());
                    }
                    case Core.Switch w -> {
                        w.cases().forEach(c -> forget(c.body()));
                        if (w.otherwise() != null) {
                            forget(w.otherwise());
                        }
                    }
                    case Core.Fork f -> f.branches().forEach(b -> {
                        known.remove(b.var());
                        forget(b.body());
                    });
                    default -> { }
                }
            }
        }

        private void statement(TreePath p) {
            Tree t = p.getLeaf();
            if (ended) {
                return;
            }
            if (!started.isEmpty() && t.getKind() != Tree.Kind.VARIABLE && t.getKind() != Tree.Kind.EXPRESSION_STATEMENT) {
                throw rule("order", "does something between async and join: what runs at once is the branches, and nothing else", t);
            }
            switch (t.getKind()) {
                case BLOCK -> block(p, t);
                case EMPTY_STATEMENT -> { }
                case VARIABLE -> variable(p, (VariableTree) t);
                case EXPRESSION_STATEMENT -> expressionStatement(sub(p, ((ExpressionStatementTree) t).getExpression()));
                case IF -> {
                    IfTree i = (IfTree) t;
                    E test = bool(sub(p, i.getCondition()));
                    if (test instanceof Core.Const decided) {
                        // decided when the workflow is compiled: the arm not taken is no part of the program
                        Tree taken = Boolean.TRUE.equals(decided.value()) ? i.getThenStatement() : i.getElseStatement();
                        if (taken != null) {
                            block(p, taken);
                        }
                        return;
                    }
                    List<S> then = arm(() -> block(p, i.getThenStatement()));
                    boolean thenEnded = armEnded;
                    List<S> otherwise = i.getElseStatement() == null ? List.of() : arm(() -> block(p, i.getElseStatement()));
                    boolean bothEnded = thenEnded && i.getElseStatement() != null && armEnded;
                    emit(new Core.IfS(test, then, otherwise));
                    ended = bothEnded;
                }
                case SWITCH -> {
                    SwitchTree s = (SwitchTree) t;
                    switchOf(p, sub(p, s.getExpression()), s.getCases(), null, t);
                }
                case RETURN -> {
                    ReturnTree r = (ReturnTree) t;
                    if (r.getExpression() == null) {
                        emit(new Core.Return(null));
                    } else {
                        TreePath value = sub(p, r.getExpression());
                        emit(new Core.Return(placed(coerce(expr(value), typeOf(value), returns, t), r.getExpression())));
                    }
                }
                case THROW -> emit(failure(sub(p, ((ThrowTree) t).getExpression())));
                case FOR_LOOP -> {
                    com.sun.source.tree.ForLoopTree f = (com.sun.source.tree.ForLoopTree) t;
                    scopes.push(new HashMap<>());
                    for (StatementTree init : f.getInitializer()) {
                        statement(sub(p, init));
                    }
                    loop(p, f.getCondition(), f.getStatement(), f.getUpdate(), false, t);
                    scopes.pop();
                }
                case WHILE_LOOP -> {
                    com.sun.source.tree.WhileLoopTree w = (com.sun.source.tree.WhileLoopTree) t;
                    loop(p, w.getCondition(), w.getStatement(), List.of(), false, t);
                }
                case DO_WHILE_LOOP -> {
                    com.sun.source.tree.DoWhileLoopTree d = (com.sun.source.tree.DoWhileLoopTree) t;
                    loop(p, d.getCondition(), d.getStatement(), List.of(), true, t);
                }
                case ENHANCED_FOR_LOOP -> {
                    com.sun.source.tree.EnhancedForLoopTree e = (com.sun.source.tree.EnhancedForLoopTree) t;
                    TreePath over = sub(p, e.getExpression());
                    if (effectful(over) || !(expr(over) instanceof Core.MakeList made)) {
                        throw rule("bounded", "a loop over a list the workflow reads when it runs: each and all repeat a step over a list", t);
                    }
                    int before = out.size();
                    JT item = jt(((VariableElement) trees.getElement(sub(p, e.getVariable()))).asType());
                    for (E value : made.items()) {
                        scopes.push(new HashMap<>());
                        String var = declare(e.getVariable().getName().toString());
                        emit(new Core.Let(var, core(item), value));
                        breaks.push('L');
                        block(p, e.getStatement());
                        breaks.pop();
                        scopes.pop();
                        if (turnEnds()) {
                            break;
                        }
                    }
                    stepsInALoop(before, t);
                }
                case BREAK, CONTINUE -> {
                    boolean labelled = t instanceof com.sun.source.tree.BreakTree b ? b.getLabel() != null
                            : ((com.sun.source.tree.ContinueTree) t).getLabel() != null;
                    if (labelled || breaks.isEmpty() || breaks.peek() != 'L') {
                        throw unread("a break or a continue that is not of the loop it is written in", t);
                    }
                    if (t.getKind() == Tree.Kind.BREAK) {
                        leaving = true;
                    } else {
                        nextTurn = true;
                    }
                    ended = true;
                }
                case TRY -> throw outside("a try block: a failure ends the run, and the language has no way to go on after one", t);
                default -> throw unread("the statement " + t.getKind(), t);
            }
        }

        /**
         * A loop decided on constants: its turns, written one after another. One decided by a value
         * known only when the workflow runs has no bound known when the workflow is compiled.
         */
        private void loop(TreePath p, ExpressionTree condition, StatementTree body, List<? extends StatementTree> update, boolean bodyFirst,
                Tree at) {
            int before = out.size();
            for (int turn = 0; ; turn++) {
                if (turn > 10_000) {
                    throw rule("bounded", "a loop of more than 10000 turns", at);
                }
                if (condition != null && !(bodyFirst && turn == 0)) {
                    E test = bool(sub(p, condition));
                    if (!(test instanceof Core.Const decided)) {
                        throw rule("bounded", "a loop decided by a value known only when the workflow runs: each and all repeat a step"
                                + " over a list, and nothing else repeats", at);
                    }
                    if (!Boolean.TRUE.equals(decided.value())) {
                        break;
                    }
                }
                breaks.push('L');
                block(p, body);
                breaks.pop();
                if (turnEnds()) {
                    break;
                }
                for (StatementTree u : update) {
                    statement(sub(p, u));
                }
            }
            stepsInALoop(before, at);
        }

        /** After a turn of a loop: whether the loop is over (a break, or the code returned or failed). */
        private boolean turnEnds() {
            if (leaving) {
                leaving = false;
                ended = false;
                return true;
            }
            if (nextTurn) {
                nextTurn = false;
                ended = false;
            }
            return ended;
        }

        private void stepsInALoop(int before, Tree at) {
            for (S s : out.subList(before, out.size())) {
                if (asks(s)) {
                    limit("a loop whose body calls a step (" + site(at) + ")");
                    return;
                }
            }
        }

        private boolean asks(S s) {
            return switch (s) {
                case Core.Step st -> true;
                case Core.Many m -> true;
                case Core.Fork f -> true;
                case Core.IfS i -> i.then().stream().anyMatch(this::asks) || i.otherwise().stream().anyMatch(this::asks);
                case Core.Switch w -> w.cases().stream().anyMatch(c -> c.body().stream().anyMatch(this::asks))
                        || w.otherwise() != null && w.otherwise().stream().anyMatch(this::asks);
                default -> false;
            };
        }

        private void variable(TreePath p, VariableTree v) {
            JT declared = jt(((VariableElement) trees.getElement(p)).asType());
            String javaName = v.getName().toString();
            ExpressionTree init = v.getInitializer();
            if (init != null && conductorCall(sub(p, init), "async") instanceof MethodInvocationTree async) {
                started.put(javaName, branch(sub(p, init), async));
                return;
            }
            if (init instanceof LambdaExpressionTree || init instanceof MemberReferenceTree) {
                lambdas.put(javaName, sub(p, init));
                return;
            }
            if (!started.isEmpty()) {
                throw rule("order", "does something between async and join: what runs at once is the branches, and nothing else", v);
            }
            if (init == null) {
                emit(new Core.Let(declare(javaName), core(declared), null));
                return;
            }
            TreePath value = sub(p, init);
            E e = coerce(expr(value), typeOf(value), declared, init);
            String name = declare(javaName);
            note(name, e, declared);
            emit(new Core.Let(name, core(declared), e));
        }

        private void note(String var, E value, JT type) {
            if (type.kind() == NK.DOUBLE && computed(value)) {
                computedDoubles.add(var);
            }
        }

        private void expressionStatement(TreePath p) {
            Tree t = p.getLeaf();
            if (!started.isEmpty() && conductorCall(p, "join") == null) {
                throw rule("order", "does something between async and join: what runs at once is the branches, and nothing else", t);
            }
            switch (t.getKind()) {
                case ASSIGNMENT -> {
                    AssignmentTree a = (AssignmentTree) t;
                    String var = variableOf(a.getVariable());
                    TreePath value = sub(p, a.getExpression());
                    JT target = typeOf(sub(p, a.getVariable()));
                    E e = coerce(expr(value), typeOf(value), target, t);
                    note(var, e, target);
                    emit(new Core.Set(var, e));
                }
                case PLUS_ASSIGNMENT, MINUS_ASSIGNMENT, MULTIPLY_ASSIGNMENT, DIVIDE_ASSIGNMENT, REMAINDER_ASSIGNMENT -> {
                    CompoundAssignmentTree a = (CompoundAssignmentTree) t;
                    String var = variableOf(a.getVariable());
                    JT target = typeOf(sub(p, a.getVariable()));
                    TreePath value = sub(p, a.getExpression());
                    Tree.Kind op = switch (t.getKind()) {
                        case PLUS_ASSIGNMENT -> Tree.Kind.PLUS;
                        case MINUS_ASSIGNMENT -> Tree.Kind.MINUS;
                        case MULTIPLY_ASSIGNMENT -> Tree.Kind.MULTIPLY;
                        case DIVIDE_ASSIGNMENT -> Tree.Kind.DIVIDE;
                        default -> Tree.Kind.REMAINDER;
                    };
                    E e;
                    if (target.kind() == NK.TEXT) {
                        e = text(List.of(read(var), part(expr(value), typeOf(value), t)));
                    } else {
                        e = arithmetic(op, read(var), target, expr(value), typeOf(value), target, t);
                    }
                    note(var, e, target);
                    emit(new Core.Set(var, e));
                }
                case POSTFIX_INCREMENT, PREFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_DECREMENT -> {
                    UnaryTree u = (UnaryTree) t;
                    String var = variableOf(u.getExpression());
                    JT target = typeOf(sub(p, u.getExpression()));
                    boolean up = t.getKind() == Tree.Kind.POSTFIX_INCREMENT || t.getKind() == Tree.Kind.PREFIX_INCREMENT;
                    emit(new Core.Set(var, arithmetic(up ? Tree.Kind.PLUS : Tree.Kind.MINUS, read(var), target,
                            new Core.Const(1, Scalar.INT), jt(target.type()), target, t)));
                }
                case METHOD_INVOCATION -> {
                    MethodInvocationTree inv = (MethodInvocationTree) t;
                    if (conductorCall(p, "join") != null) {
                        join(p, inv);
                        return;
                    }
                    E e = expr(p);
                    if (!(e instanceof Core.Var) && !(e instanceof Core.Const)) {
                        emit(new Core.Eval(e));
                    }
                }
                default -> throw unread("the statement " + t.getKind(), t);
            }
        }

        private String variableOf(ExpressionTree target) {
            if (target instanceof IdentifierTree id && trees.getElement(new TreePath(found.path(), id)) instanceof VariableElement ve
                    && (ve.getKind() == ElementKind.LOCAL_VARIABLE || ve.getKind() == ElementKind.PARAMETER)) {
                return lookup(id.getName().toString());
            }
            throw rule("values", "sets something other than a local variable: a field is state the run does not keep", target);
        }

        private Core.Fail failure(TreePath p) {
            Tree t = p.getLeaf();
            if (!(t instanceof NewClassTree n)) {
                throw unread("throws an exception that is not made there with new", t);
            }
            TypeElement type = (TypeElement) ((DeclaredType) trees.getTypeMirror(sub(p, n.getIdentifier()))).asElement();
            if (!THROWN.contains(type.getQualifiedName().toString())) {
                throw outside("throws a " + type.getSimpleName() + ": the binding names the exceptions that are a failure with a reason", t);
            }
            String kind = type.getQualifiedName().contentEquals(SDK + "WorkflowFailedException") ? null : type.getSimpleName().toString();
            if (n.getArguments().isEmpty()) {
                return new Core.Fail(kind, new Core.Const("null", Scalar.TEXT));
            }
            if (n.getArguments().size() != 1) {
                throw unread("throws an exception made with more than a message", t);
            }
            TreePath message = sub(p, n.getArguments().get(0));
            JT mt = typeOf(message);
            if (mt.kind() != NK.TEXT) {
                throw unread("throws an exception whose argument is not its message", t);
            }
            return new Core.Fail(kind, text(List.of(expr(message))));
        }

        // -------------------------------------------------------------- decisions

        /** A switch statement, or a switch expression whose value is set in {@code result}. */
        private void switchOf(TreePath p, TreePath subject, List<? extends CaseTree> cases, String result, Tree at) {
            JT st = typeOf(subject);
            E on = expr(subject);
            if (st.kind() != NK.INT && st.kind() != NK.CHAR && st.kind() != NK.TEXT && st.kind() != NK.ENUM) {
                throw outside("a switch on a " + st.type() + ": a switch decides on an int, a char, text or an enum", at);
            }
            if (st.nullable()) {
                on = need(on, site(at));
            }
            if (on instanceof Core.Const decided) {
                // decided when the workflow is compiled: the case taken is the program
                int chosen = -1;
                int otherCases = -1;
                for (int n = 0; n < cases.size(); n++) {
                    if (cases.get(n).getExpressions().isEmpty()) {
                        otherCases = n;
                    }
                    for (ExpressionTree label : cases.get(n).getExpressions()) {
                        Object value = constant(sub(p, label));
                        Object is = st.kind() == NK.CHAR && value instanceof Integer i ? (Object) (char) (int) i : value;
                        if (chosen < 0 && java.util.Objects.equals(is, decided.value())) {
                            chosen = n;
                        }
                    }
                }
                chosen = chosen < 0 ? otherCases : chosen;
                if (chosen >= 0) {
                    caseBody(p, cases, chosen, result);
                } else if (result != null) {
                    emit(new Core.Fail("MatchException", new Core.Const("null", Scalar.TEXT)));
                }
                return;
            }
            List<Core.Case> arms = new ArrayList<>();
            List<S> otherwise = null;
            List<Object> labels = new ArrayList<>();
            for (int n = 0; n < cases.size(); n++) {
                CaseTree c = cases.get(n);
                for (ExpressionTree label : c.getExpressions()) {
                    Object value = constant(sub(p, label));
                    if (value == null) {
                        throw unread("a case that is not a constant", label);
                    }
                    labels.add(st.kind() == NK.CHAR && value instanceof Integer i ? (Object) (char) (int) i : value);
                }
                boolean last = n == cases.size() - 1;
                if (!last && !c.getExpressions().isEmpty() && c.getCaseKind() == CaseTree.CaseKind.STATEMENT && c.getStatements().isEmpty()) {
                    continue; // "case A: case B:": one body for both
                }
                int from = n;
                List<S> body = arm(() -> caseBody(p, cases, from, result));
                if (c.getExpressions().isEmpty()) {
                    if (!labels.isEmpty()) {
                        arms.add(new Core.Case(labels, body));
                        labels = new ArrayList<>();
                    }
                    otherwise = body;
                } else {
                    arms.add(new Core.Case(labels, body));
                    labels = new ArrayList<>();
                }
            }
            if (result != null && otherwise == null) {
                // javac completes a switch expression over an enum with a case that throws
                otherwise = List.of(new Core.Fail("MatchException", new Core.Const("null", Scalar.TEXT)));
            }
            emit(new Core.Switch(on, arms, otherwise, site(at)));
        }

        private void caseBody(TreePath p, List<? extends CaseTree> cases, int from, String result) {
            CaseTree c = cases.get(from);
            scopes.push(new HashMap<>());
            breaks.push('S');
            try {
                if (c.getCaseKind() == CaseTree.CaseKind.RULE) {
                    Tree body = c.getBody();
                    if (body instanceof ExpressionTree e) {
                        if (result == null) {
                            expressionStatement(sub(p, e));
                        } else {
                            TreePath value = sub(p, e);
                            emit(new Core.Set(result, coerce(expr(value), typeOf(value), returnsOfSwitch, e)));
                        }
                    } else if (body instanceof BlockTree b) {
                        statements(p, b.getStatements(), result);
                    } else {
                        statement(sub(p, body));
                    }
                    return;
                }
                // a case with no break goes on into the next: its code is its own, then the next one's
                List<StatementTree> statements = new ArrayList<>();
                for (int n = from; n < cases.size(); n++) {
                    List<? extends StatementTree> own = cases.get(n).getStatements();
                    if (own == null) {
                        break;
                    }
                    statements.addAll(own);
                    Tree.Kind ends = own.isEmpty() ? null : own.get(own.size() - 1).getKind();
                    if (ends == Tree.Kind.BREAK) {
                        statements.remove(statements.size() - 1);
                        break;
                    }
                    if (ends == Tree.Kind.RETURN || ends == Tree.Kind.THROW || ends == Tree.Kind.YIELD) {
                        break;
                    }
                }
                statements(p, statements, result);
            } finally {
                breaks.pop();
                scopes.pop();
            }
        }

        /** The type a switch expression's arms are converted to. */
        private JT returnsOfSwitch;

        private void statements(TreePath p, List<? extends StatementTree> statements, String result) {
            for (StatementTree s : statements) {
                if (s instanceof YieldTree y) {
                    TreePath value = sub(p, y.getValue());
                    emit(new Core.Set(result, coerce(expr(value), typeOf(value), returnsOfSwitch, y)));
                } else {
                    statement(sub(p, s));
                }
            }
        }

        // -------------------------------------------------------------- expressions

        /** Whether evaluating the tree asks the world (calls a step), or needs statements of its own. */
        private boolean effectful(TreePath p) {
            Boolean known = effects.get(p.getLeaf());
            if (known != null) {
                return known;
            }
            boolean[] found = {false};
            new TreePathScanner<Void, Void>() {
                @Override
                public Void visitMethodInvocation(MethodInvocationTree node, Void v) {
                    if (trees.getElement(new TreePath(getCurrentPath(), node.getMethodSelect())) instanceof ExecutableElement m && step(m)) {
                        found[0] = true;
                    }
                    if (node.getMethodSelect() instanceof MemberSelectTree ms && ms.getExpression() instanceof IdentifierTree id
                            && lambdas.containsKey(id.getName().toString())) {
                        found[0] = true; // a kept lambda, read where it is called
                    }
                    return super.visitMethodInvocation(node, v);
                }

                @Override
                public Void visitSwitchExpression(SwitchExpressionTree node, Void v) {
                    found[0] = true;
                    return null;
                }

                @Override
                public Void visitAssignment(AssignmentTree node, Void v) {
                    found[0] = true;
                    return null;
                }

                @Override
                public Void visitCompoundAssignment(CompoundAssignmentTree node, Void v) {
                    found[0] = true;
                    return null;
                }

                @Override
                public Void visitUnary(UnaryTree node, Void v) {
                    switch (node.getKind()) {
                        case POSTFIX_INCREMENT, PREFIX_INCREMENT, POSTFIX_DECREMENT, PREFIX_DECREMENT -> found[0] = true;
                        default -> { }
                    }
                    return super.visitUnary(node, v);
                }

                @Override
                public Void visitLambdaExpression(LambdaExpressionTree node, Void v) {
                    return null; // a lambda's code runs where it is called
                }
            }.scan(p, null);
            effects.put(p.getLeaf(), found[0]);
            return found[0];
        }

        private boolean step(ExecutableElement m) {
            if (annotation(m, WORKER_TASK) != null) {
                return true;
            }
            String on = ((TypeElement) m.getEnclosingElement()).getQualifiedName().toString();
            return STEPS.contains(on) && !m.getSimpleName().contentEquals("workflowId");
        }

        /**
         * Operands in the order Java evaluates them. When a later operand asks the world, each
         * earlier one is given a variable first, so that it is evaluated before the step is asked:
         * that is the order of the Java.
         */
        private List<E> inOrder(List<TreePath> paths, List<Supplier<E>> operands) {
            int lastEffect = -1;
            for (int n = 0; n < paths.size(); n++) {
                if (effectful(paths.get(n))) {
                    lastEffect = n;
                }
            }
            List<E> values = new ArrayList<>();
            for (int n = 0; n < operands.size(); n++) {
                E e = operands.get(n).get();
                if (n < lastEffect && !(e instanceof Core.Const)) {
                    String tmp = temp();
                    emit(new Core.Let(tmp, null, e));
                    if (computed(e)) {
                        computedDoubles.add(tmp);
                    }
                    e = new Core.Var(tmp);
                }
                values.add(e);
            }
            return values;
        }

        private E bool(TreePath p) {
            return unbox(expr(p), typeOf(p), p.getLeaf());
        }

        private E need(E e, String site) {
            Type type = known(e);
            if (type != null && !Core.nullable(type)) {
                return e; // never null: its type says so
            }
            return op("need", List.of(e), site);
        }

        /** The value of a box: Java unboxes it where a primitive is wanted, and throws on null. */
        private E unbox(E e, JT t, Tree at) {
            return t.nullable() ? need(e, site(at)) : e;
        }

        private E toInt(E e, JT t, Tree at) {
            E v = unbox(e, t, at);
            if (t.kind() == NK.CHAR) {
                return v instanceof Core.Const c && c.value() instanceof Character ch ? new Core.Const((int) ch, Scalar.INT)
                        : op("char.code", List.of(v), site(at));
            }
            if (t.kind() != NK.INT) {
                throw outside("a " + t.type() + " used as an int", at);
            }
            return v;
        }

        private E toDouble(E e, JT t, Tree at) {
            if (e instanceof Core.Const c && t.kind() != NK.DOUBLE && converted(c, NK.DOUBLE) instanceof Core.Const made) {
                return made;
            }
            if (t.kind() == NK.DOUBLE) {
                return unbox(e, t, at);
            }
            if (t.kind() == NK.INT || t.kind() == NK.CHAR) {
                E i = toInt(e, t, at);
                return i instanceof Core.Const c ? new Core.Const((double) (Integer) c.value(), Scalar.DOUBLE)
                        : op("int.toDouble", List.of(i), site(at));
            }
            throw outside("a " + t.type() + " used as a double: the language computes with int and double", at);
        }

        /** A value given to a place of another Java type: what Java's conversion does, made explicit. */
        private E coerce(E e, JT from, JT to, Tree at) {
            if (e instanceof Core.Const c && from.kind() != to.kind() && converted(c, to.kind()) instanceof Core.Const made) {
                return made; // a constant, converted as Java converts it when the code is compiled
            }
            if (to.kind() == NK.ANY || to.kind() == NK.OTHER || to.kind() == NK.VOID || from.type() != null && from.type().getKind() == TypeKind.NULL) {
                return e;
            }
            if (from.kind() == to.kind()) {
                return from.nullable() && !to.nullable() ? need(e, site(at)) : e;
            }
            if (to.kind() == NK.DOUBLE && (from.kind() == NK.INT || from.kind() == NK.CHAR)) {
                return toDouble(e, from, at);
            }
            if (to.kind() == NK.INT && from.kind() == NK.CHAR) {
                return toInt(e, from, at);
            }
            if (to.kind() == NK.LONG && from.kind() == NK.INT && e instanceof Core.Const c && c.value() instanceof Integer i) {
                return new Core.Const((long) i, Scalar.LONG);
            }
            if (to.kind() == NK.LONG || from.kind() == NK.LONG || to.kind() == NK.FLOAT || from.kind() == NK.FLOAT) {
                throw outside("a " + from.type() + " used as a " + to.type() + ": the language computes with int and double", at);
            }
            return e;
        }

        private Core.Const converted(Core.Const c, NK to) {
            Object v = c.value() instanceof Character ch ? (Object) (int) ch : c.value();
            if (!(v instanceof Number n)) {
                return null;
            }
            return switch (to) {
                case INT -> new Core.Const(n.intValue(), Scalar.INT);
                case LONG -> new Core.Const(n.longValue(), Scalar.LONG);
                case DOUBLE -> new Core.Const(n.doubleValue(), Scalar.DOUBLE);
                case CHAR -> new Core.Const((char) n.intValue(), Scalar.CHAR);
                default -> null;
            };
        }

        /** The type of a variable, or of a field read from one, where the reader knows it; else null. */
        private Type known(E e) {
            if (e instanceof Core.Var v) {
                return types.get(v.name());
            }
            if (e instanceof Core.Field f && known(f.of()) instanceof Type of && Core.base(of) instanceof Core.RecordT r
                    && records.get(r.name()) != null) {
                return records.get(r.name()).get(f.name());
            }
            return null;
        }

        /** A value handed on (to a step, as a result, into a record): the translation's limit on doubles is noted. */
        private E placed(E e, Tree at) {
            if (computed(e)) {
                limit("passes on a double the workflow computed (" + site(at) + ")");
            }
            return e;
        }

        private boolean computed(E e) {
            return switch (e) {
                case Core.Op o -> o.op().startsWith("double.") && Ops.TABLE.get(o.op()).result() == Ops.K.DOUBLE || o.op().equals("int.toDouble")
                        || o.op().equals("need") && computed(o.args().get(0));
                case Core.If i -> computed(i.then()) || computed(i.otherwise());
                case Core.Var v -> computedDoubles.contains(v.name());
                default -> false;
            };
        }

        private E expr(TreePath p) {
            ExpressionTree t = (ExpressionTree) p.getLeaf();
            switch (t.getKind()) {
                case PARENTHESIZED:
                    return expr(sub(p, ((ParenthesizedTree) t).getExpression()));
                case NULL_LITERAL:
                    return new Core.Const(null, Core.NullT.NULL);
                case INT_LITERAL:
                    return new Core.Const(((LiteralTree) t).getValue(), Scalar.INT);
                case LONG_LITERAL:
                    return new Core.Const(((LiteralTree) t).getValue(), Scalar.LONG);
                case DOUBLE_LITERAL:
                    return new Core.Const(((LiteralTree) t).getValue(), Scalar.DOUBLE);
                case BOOLEAN_LITERAL:
                    return new Core.Const(((LiteralTree) t).getValue(), Scalar.BOOL);
                case CHAR_LITERAL:
                    return new Core.Const(((LiteralTree) t).getValue(), Scalar.CHAR);
                case STRING_LITERAL:
                    return new Core.Const(((LiteralTree) t).getValue(), Scalar.TEXT);
                case FLOAT_LITERAL:
                    throw outside("a float: the language has int, long and double", t);
                case IDENTIFIER, MEMBER_SELECT:
                    return name(p, t);
                case METHOD_INVOCATION:
                    return call(p, (MethodInvocationTree) t);
                case CONDITIONAL_EXPRESSION:
                    return conditional(p, (ConditionalExpressionTree) t);
                case CONDITIONAL_AND, CONDITIONAL_OR:
                    return lazy(p, (BinaryTree) t);
                case TYPE_CAST:
                    return cast(p, (TypeCastTree) t);
                case NEW_CLASS:
                    return make(p, (NewClassTree) t);
                case SWITCH_EXPRESSION: {
                    SwitchExpressionTree s = (SwitchExpressionTree) t;
                    JT type = typeOf(p);
                    String result = temp();
                    emit(new Core.Let(result, core(type), null));
                    JT kept = returnsOfSwitch;
                    returnsOfSwitch = type;
                    switchOf(p, sub(p, s.getExpression()), s.getCases(), result, t);
                    returnsOfSwitch = kept;
                    return new Core.Var(result);
                }
                case UNARY_MINUS: {
                    TreePath x = sub(p, ((UnaryTree) t).getExpression());
                    JT type = typeOf(p);
                    E v = expr(x);
                    if (v instanceof Core.Const c) {
                        if (c.value() instanceof Integer i) {
                            return new Core.Const(-i, Scalar.INT);
                        }
                        if (c.value() instanceof Long l) {
                            return new Core.Const(-l, Scalar.LONG);
                        }
                        if (c.value() instanceof Double d) {
                            return new Core.Const(-d, Scalar.DOUBLE);
                        }
                    }
                    if (type.kind() == NK.DOUBLE) {
                        return op("double.neg", List.of(toDouble(v, typeOf(x), t)), site(t));
                    }
                    if (type.kind() == NK.INT) {
                        return op("int.neg", List.of(toInt(v, typeOf(x), t)), site(t));
                    }
                    throw outside("- on a " + type.type() + ": the language computes with int and double", t);
                }
                case UNARY_PLUS:
                    return expr(sub(p, ((UnaryTree) t).getExpression()));
                case LOGICAL_COMPLEMENT:
                    return op("bool.not", List.of(bool(sub(p, ((UnaryTree) t).getExpression()))), site(t));
                case BITWISE_COMPLEMENT: {
                    TreePath x = sub(p, ((UnaryTree) t).getExpression());
                    return op("int.xor", List.of(toInt(expr(x), typeOf(x), t), new Core.Const(-1, Scalar.INT)), site(t));
                }
                case PLUS, MINUS, MULTIPLY, DIVIDE, REMAINDER, AND, OR, XOR, LEFT_SHIFT, RIGHT_SHIFT, UNSIGNED_RIGHT_SHIFT,
                        LESS_THAN, LESS_THAN_EQUAL, GREATER_THAN, GREATER_THAN_EQUAL, EQUAL_TO, NOT_EQUAL_TO:
                    return binary(p, (BinaryTree) t);
                case LAMBDA_EXPRESSION, MEMBER_REFERENCE:
                    throw outside("code used as a value (a lambda chosen by a condition, or handed on): the language has no value that"
                            + " is code", t);
                case NEW_ARRAY, ARRAY_ACCESS:
                    throw rule("values", "uses an array: an array can be changed after it is made, and a value cannot", t);
                case ASSIGNMENT, PLUS_ASSIGNMENT, MINUS_ASSIGNMENT, MULTIPLY_ASSIGNMENT, DIVIDE_ASSIGNMENT, REMAINDER_ASSIGNMENT,
                        PREFIX_INCREMENT, PREFIX_DECREMENT: {
                    // the variable is set, and its new value is the value
                    expressionStatement(p);
                    ExpressionTree target = t instanceof AssignmentTree a ? a.getVariable()
                            : t instanceof CompoundAssignmentTree ca ? ca.getVariable() : ((UnaryTree) t).getExpression();
                    return read(variableOf(target));
                }
                case POSTFIX_INCREMENT, POSTFIX_DECREMENT: {
                    // the value is the one the variable had
                    String before = temp();
                    emit(new Core.Let(before, null, read(variableOf(((UnaryTree) t).getExpression()))));
                    expressionStatement(p);
                    return read(before);
                }
                case INSTANCE_OF:
                    throw outside("instanceof: the language has no test of a value's class", t);
                default:
                    throw unread("the expression " + t.getKind(), t);
            }
        }

        /** A name: a local variable, an enum constant, or a constant the Java compiler knows. */
        private E name(TreePath p, ExpressionTree t) {
            Element el = trees.getElement(p);
            if (el instanceof VariableElement ve) {
                switch (ve.getKind()) {
                    case LOCAL_VARIABLE, PARAMETER:
                        return read(lookup(ve.getSimpleName().toString()));
                    case ENUM_CONSTANT:
                        return new Core.Const(ve.getSimpleName().toString(), Core.base(core(jt(ve.asType()))));
                    case FIELD:
                        Object constant = ve.getConstantValue();
                        if (constant != null) {
                            return literal(constant, t);
                        }
                        throw rule("closed", "reads the field " + ve.getSimpleName() + ": a field is state of the host, which the run"
                                + " does not keep and another host does not have", t);
                    default:
                        break;
                }
            }
            throw unread("the name " + t, t);
        }

        private E literal(Object constant, Tree at) {
            if (constant instanceof Integer || constant instanceof Short || constant instanceof Byte) {
                return new Core.Const(((Number) constant).intValue(), Scalar.INT);
            }
            if (constant instanceof Long) {
                return new Core.Const(constant, Scalar.LONG);
            }
            if (constant instanceof Double) {
                return new Core.Const(constant, Scalar.DOUBLE);
            }
            if (constant instanceof Boolean) {
                return new Core.Const(constant, Scalar.BOOL);
            }
            if (constant instanceof Character) {
                return new Core.Const(constant, Scalar.CHAR);
            }
            if (constant instanceof String) {
                return new Core.Const(constant, Scalar.TEXT);
            }
            throw outside("a constant of type " + constant.getClass().getSimpleName(), at);
        }

        /** The value of a tree that is a constant, or null: a literal, an enum constant, a constant field. */
        private Object constant(TreePath p) {
            Tree t = p.getLeaf();
            if (t instanceof ParenthesizedTree par) {
                return constant(sub(p, par.getExpression()));
            }
            if (t instanceof LiteralTree lit) {
                return lit.getValue();
            }
            if (t instanceof UnaryTree u && t.getKind() == Tree.Kind.UNARY_MINUS && constant(sub(p, u.getExpression())) instanceof Integer i) {
                return -i;
            }
            if (trees.getElement(p) instanceof VariableElement ve) {
                if (ve.getKind() == ElementKind.ENUM_CONSTANT) {
                    return ve.getSimpleName().toString();
                }
                return ve.getConstantValue();
            }
            return null;
        }

        private E conditional(TreePath p, ConditionalExpressionTree t) {
            JT type = typeOf(p);
            TreePath a = sub(p, t.getTrueExpression());
            TreePath b = sub(p, t.getFalseExpression());
            E test = bool(sub(p, t.getCondition()));
            if (test instanceof Core.Const decided) {
                TreePath taken = Boolean.TRUE.equals(decided.value()) ? a : b;
                return coerce(expr(taken), typeOf(taken), type, t);
            }
            if (!effectful(a) && !effectful(b)) {
                if (type.kind() == NK.LIST || type.kind() == NK.MAP || type.kind() == NK.RECORD) {
                    limit("chooses a " + type.kind().name().toLowerCase(java.util.Locale.ROOT) + " with ?: (" + site(t) + ")");
                }
                return new Core.If(test, coerce(expr(a), typeOf(a), type, t), coerce(expr(b), typeOf(b), type, t));
            }
            String result = temp();
            emit(new Core.Let(result, core(type), null));
            List<S> then = arm(() -> emit(new Core.Set(result, coerce(expr(a), typeOf(a), type, t))));
            List<S> otherwise = arm(() -> emit(new Core.Set(result, coerce(expr(b), typeOf(b), type, t))));
            emit(new Core.IfS(test, then, otherwise));
            return new Core.Var(result);
        }

        private E lazy(TreePath p, BinaryTree t) {
            boolean and = t.getKind() == Tree.Kind.CONDITIONAL_AND;
            TreePath right = sub(p, t.getRightOperand());
            E left = bool(sub(p, t.getLeftOperand()));
            Core.Const yes = new Core.Const(true, Scalar.BOOL);
            Core.Const no = new Core.Const(false, Scalar.BOOL);
            if (left instanceof Core.Const decided) {
                return Boolean.TRUE.equals(decided.value()) == and ? bool(right) : and ? no : yes;
            }
            if (!effectful(right)) {
                return and ? new Core.If(left, bool(right), no) : new Core.If(left, yes, bool(right));
            }
            String result = temp();
            emit(new Core.Let(result, Scalar.BOOL, left));
            List<S> more = arm(() -> emit(new Core.Set(result, bool(right))));
            emit(and ? new Core.IfS(new Core.Var(result), more, List.of()) : new Core.IfS(new Core.Var(result), List.of(), more));
            return new Core.Var(result);
        }

        private E binary(TreePath p, BinaryTree t) {
            JT type = typeOf(p);
            TreePath lp = sub(p, t.getLeftOperand());
            TreePath rp = sub(p, t.getRightOperand());
            JT lt = typeOf(lp);
            JT rt = typeOf(rp);
            Tree.Kind k = t.getKind();
            if (k == Tree.Kind.PLUS && type.kind() == NK.TEXT) {
                List<TreePath> leaves = new ArrayList<>();
                concatLeaves(p, leaves);
                List<Supplier<E>> operands = new ArrayList<>();
                for (TreePath leaf : leaves) {
                    operands.add(() -> part(expr(leaf), typeOf(leaf), leaf.getLeaf()));
                }
                return text(inOrder(leaves, operands));
            }
            if (k == Tree.Kind.EQUAL_TO || k == Tree.Kind.NOT_EQUAL_TO) {
                E eq = equality(p, t, lp, rp, lt, rt);
                return k == Tree.Kind.EQUAL_TO ? eq : op("bool.not", List.of(eq), site(t));
            }
            List<E> values = inOrder(List.of(lp, rp), List.of(() -> expr(lp), () -> expr(rp)));
            boolean comparison = k == Tree.Kind.LESS_THAN || k == Tree.Kind.LESS_THAN_EQUAL || k == Tree.Kind.GREATER_THAN
                    || k == Tree.Kind.GREATER_THAN_EQUAL;
            JT operand = comparison ? promoted(lt, rt) : type;
            return arithmetic(k, values.get(0), lt, values.get(1), rt, operand, t);
        }

        private JT promoted(JT a, JT b) {
            if (a.kind() == NK.DOUBLE || b.kind() == NK.DOUBLE || a.kind() == NK.FLOAT || b.kind() == NK.FLOAT) {
                return new JT(NK.DOUBLE, false, null);
            }
            if (a.kind() == NK.LONG || b.kind() == NK.LONG) {
                return new JT(NK.LONG, false, null);
            }
            return new JT(a.kind() == NK.BOOL ? NK.BOOL : NK.INT, false, null);
        }

        /** An operator on numbers or booleans, by the type Java computes it in. */
        private E arithmetic(Tree.Kind k, E a, JT at, E b, JT bt, JT in, Tree tree) {
            String name = switch (k) {
                case PLUS -> "add";
                case MINUS -> "sub";
                case MULTIPLY -> "mul";
                case DIVIDE -> "div";
                case REMAINDER -> "rem";
                case AND -> "and";
                case OR -> "or";
                case XOR -> "xor";
                case LEFT_SHIFT -> "shl";
                case RIGHT_SHIFT -> "shr";
                case UNSIGNED_RIGHT_SHIFT -> "ushr";
                case LESS_THAN -> "lt";
                case LESS_THAN_EQUAL -> "le";
                case GREATER_THAN -> "gt";
                case GREATER_THAN_EQUAL -> "ge";
                default -> throw unread("the operator " + k, tree);
            };
            String site = site(tree);
            switch (in.kind()) {
                case BOOL:
                    return folded(op("bool." + name, List.of(unbox(a, at, tree), unbox(b, bt, tree)), site));
                case INT, CHAR:
                    return folded(op("int." + name, List.of(toInt(a, at, tree), toInt(b, bt, tree)), site));
                case DOUBLE:
                    if (!Ops.TABLE.containsKey("double." + name)) {
                        throw outside(name + " on a double", tree);
                    }
                    return folded(op("double." + name, List.of(toDouble(a, at, tree), toDouble(b, bt, tree)), site));
                case LONG:
                    if (a instanceof Core.Const ca && b instanceof Core.Const cb && ca.value() instanceof Number x && cb.value() instanceof Number y) {
                        Object folded = foldLong(name, x.longValue(), y.longValue());
                        if (folded != null) {
                            return new Core.Const(folded, folded instanceof Boolean ? Scalar.BOOL : Scalar.LONG);
                        }
                    }
                    throw outside("computes with a long the workflow reads when it runs: the language computes with int and double", tree);
                default:
                    throw outside(name + " on a " + in.kind().name().toLowerCase(java.util.Locale.ROOT), tree);
            }
        }

        /** An operation made with {@link #op} is already its result where its operands are constants. */
        private E folded(E e) {
            return e;
        }

        private static Object foldLong(String name, long x, long y) {
            return switch (name) {
                case "add" -> x + y;
                case "sub" -> x - y;
                case "mul" -> x * y;
                case "div" -> y == 0 ? null : (Object) (x / y);
                case "rem" -> y == 0 ? null : (Object) (x % y);
                case "lt" -> x < y;
                case "le" -> x <= y;
                case "gt" -> x > y;
                case "ge" -> x >= y;
                default -> null;
            };
        }

        private E equality(TreePath p, BinaryTree t, TreePath lp, TreePath rp, JT lt, JT rt) {
            boolean leftNull = t.getLeftOperand().getKind() == Tree.Kind.NULL_LITERAL;
            boolean rightNull = t.getRightOperand().getKind() == Tree.Kind.NULL_LITERAL;
            if (leftNull || rightNull) {
                return op("isnull", List.of(expr(leftNull ? rp : lp)), site(t));
            }
            List<E> v = inOrder(List.of(lp, rp), List.of(() -> expr(lp), () -> expr(rp)));
            if (!lt.nullable() || !rt.nullable()) {
                // a primitive on one side: Java compares the values, unboxing the other
                JT in = promoted(lt, rt);
                switch (in.kind()) {
                    case BOOL:
                        return op("eq.bool", List.of(unbox(v.get(0), lt, t), unbox(v.get(1), rt, t)), site(t));
                    case INT:
                        return op("eq.int", List.of(toInt(v.get(0), lt, t), toInt(v.get(1), rt, t)), site(t));
                    case DOUBLE:
                        return op("double.eq", List.of(toDouble(v.get(0), lt, t), toDouble(v.get(1), rt, t)), site(t));
                    default:
                        throw outside("== on a long the workflow reads when it runs: the language computes with int and double", t);
                }
            }
            if (lt.kind() == NK.ENUM && rt.kind() == NK.ENUM) {
                return op("eq.enum", List.of(v.get(0), v.get(1)), site(t));
            }
            throw rule("values", "== between two " + (lt.kind() == NK.TEXT ? "strings" : "objects") + " asks whether they are one object in the"
                    + " host's memory: a value has no identity (compare with equals)", t);
        }

        private void concatLeaves(TreePath p, List<TreePath> leaves) {
            Tree t = p.getLeaf();
            if (t instanceof ParenthesizedTree par) {
                concatLeaves(sub(p, par.getExpression()), leaves);
            } else if (t instanceof BinaryTree b && t.getKind() == Tree.Kind.PLUS && typeOf(p).kind() == NK.TEXT) {
                concatLeaves(sub(p, b.getLeftOperand()), leaves);
                concatLeaves(sub(p, b.getRightOperand()), leaves);
            } else {
                leaves.add(p);
            }
        }

        /** A part of text: only a value with one way to be written (rule 5). */
        private E part(E e, JT t, Tree at) {
            if (e instanceof Core.Const c) {
                return new Core.Const(javaText(c), Scalar.TEXT); // a constant's text is written when the Java is compiled
            }
            switch (t.kind()) {
                case TEXT, INT, LONG, BOOL, CHAR, ENUM:
                    return e;
                case DOUBLE, FLOAT:
                    throw rule("operations", "writes a double into text: its digits are written differently by every language", at);
                default:
                    if (t.type() != null && t.type().getKind() == TypeKind.NULL) {
                        return e;
                    }
                    throw rule("operations", "writes a " + (t.kind() == NK.ANY ? "value of any type" : t.kind().name().toLowerCase(java.util.Locale.ROOT))
                            + " into text: only text, whole numbers, booleans, chars and enums have one way to be written", at);
            }
        }

        private E cast(TreePath p, TypeCastTree t) {
            TreePath value = sub(p, t.getExpression());
            JT from = typeOf(value);
            JT to = typeOf(p);
            E e = expr(value);
            if (from.kind() == to.kind()) {
                return coerce(e, from, to, t);
            }
            if (from.kind() == NK.ANY && to.kind() == NK.TEXT) {
                return op("as.text", List.of(e), site(t));
            }
            if (from.kind() == NK.ANY && to.kind() == NK.BOOL && to.nullable()) {
                return op("as.bool", List.of(e), site(t));
            }
            if (from.kind() == NK.ANY) {
                throw rule("operations", "casts a value of any type to " + to.type() + ": which class a JSON value has is the host's"
                        + " choice (a number may be an Integer, a Long or a Double)", t);
            }
            if (e instanceof Core.Const c && c.value() instanceof Number n) {
                switch (to.kind()) {
                    case INT:
                        return new Core.Const(c.value() instanceof Double d ? (int) (double) d : n.intValue(), Scalar.INT);
                    case LONG:
                        return new Core.Const(c.value() instanceof Double d ? (long) (double) d : n.longValue(), Scalar.LONG);
                    case DOUBLE:
                        return new Core.Const(n.doubleValue(), Scalar.DOUBLE);
                    case CHAR:
                        return new Core.Const((char) n.intValue(), Scalar.CHAR);
                    default:
                        break;
                }
            }
            if (to.kind() == NK.DOUBLE && (from.kind() == NK.INT || from.kind() == NK.CHAR)) {
                return toDouble(e, from, t);
            }
            if (to.kind() == NK.INT && from.kind() == NK.CHAR) {
                return toInt(e, from, t);
            }
            throw outside("the cast from " + from.type() + " to " + to.type() + " of a value the workflow reads when it runs", t);
        }

        private E make(TreePath p, NewClassTree t) {
            JT type = typeOf(p);
            if (type.kind() != NK.RECORD || t.getClassBody() != null) {
                throw rule("values", "makes a " + type.type() + ": an object of the host is not a value (a record of values is)", t);
            }
            Type record = Core.base(core(type));
            TypeElement te = (TypeElement) ((DeclaredType) type.type()).asElement();
            List<? extends RecordComponentElement> components = te.getRecordComponents();
            List<TreePath> paths = new ArrayList<>();
            List<Supplier<E>> operands = new ArrayList<>();
            for (int n = 0; n < t.getArguments().size(); n++) {
                TreePath arg = sub(p, t.getArguments().get(n));
                JT to = jt(components.get(n).asType());
                paths.add(arg);
                operands.add(() -> placed(coerce(expr(arg), typeOf(arg), to, arg.getLeaf()), arg.getLeaf()));
            }
            List<E> values = inOrder(paths, operands);
            LinkedHashMap<String, E> fields = new LinkedHashMap<>();
            for (int n = 0; n < values.size(); n++) {
                fields.put(components.get(n).getSimpleName().toString(), values.get(n));
            }
            return new Core.MakeRecord(((Core.RecordT) record).name(), fields);
        }

        // -------------------------------------------------------------- calls

        private Tree conductorCall(TreePath p, String name) {
            Tree t = p.getLeaf();
            if (t instanceof MethodInvocationTree inv && trees.getElement(sub(p, inv.getMethodSelect())) instanceof ExecutableElement m
                    && m.getSimpleName().contentEquals(name)
                    && ((TypeElement) m.getEnclosingElement()).getQualifiedName().contentEquals(CONDUCTOR)) {
                return t;
            }
            return null;
        }

        private E call(TreePath p, MethodInvocationTree inv) {
            ExpressionTree select = inv.getMethodSelect();
            if (!(trees.getElement(sub(p, select)) instanceof ExecutableElement m)) {
                throw unread("the call " + select, inv);
            }
            TypeElement declaring = (TypeElement) m.getEnclosingElement();
            String on = declaring.getQualifiedName().toString();
            String name = m.getSimpleName().toString();
            TreePath receiver = select instanceof MemberSelectTree ms ? sub(p, ms.getExpression()) : null;
            List<TreePath> args = new ArrayList<>();
            inv.getArguments().forEach(a -> args.add(sub(p, a)));
            String site = callSite(inv);
            if (receiver != null && receiver.getLeaf() instanceof IdentifierTree kept && lambdas.containsKey(kept.getName().toString())
                    && args.isEmpty()) {
                E v = lambda(lambdas.get(kept.getName().toString()), typeOf(p));
                return v == null ? new Core.Const(null, Core.NullT.NULL) : v;
            }

            if (annotation(m, WORKER_TASK) != null) {
                Core.Task task = task(m, args, inv, site);
                String result = task.result() == Core.NullT.NULL ? null : temp();
                emit(new Core.Step(result, result != null, task));
                return result == null ? new Core.Const(null, Core.NullT.NULL) : new Core.Var(result);
            }
            if (on.equals(CONDUCTOR)) {
                return conductor(p, inv, m, name, args, site);
            }
            if (on.equals(CONDUCTOR + ".Switch") && name.equals("get")) {
                return switchOn(p, inv, site);
            }
            if (on.equals(SDK + "TaskCall") && (name.equals("as") || name.equals("asMap"))) {
                return namedTask(p, inv, name, site);
            }
            if (on.equals(SDK + "HttpCall") && (name.equals("as") || name.equals("asJson"))
                    || on.equals(SDK + "LlmCall") && name.equals("as")) {
                return serverStep(p, inv, on.endsWith("HttpCall") ? "http" : "llm", site);
            }
            if (STEPS.contains(on)) {
                throw outside("the step " + declaring.getSimpleName() + "." + name + ": the language has no such step", inv);
            }
            if (on.equals("java.util.Set") && name.equals("contains") && receiver != null
                    && receiver.getLeaf() instanceof MethodInvocationTree made
                    && trees.getElement(sub(receiver, made.getMethodSelect())) instanceof ExecutableElement of
                    && of.getSimpleName().contentEquals("of")) {
                // computed when the workflow is compiled, from constants
                List<Object> members = new ArrayList<>();
                for (ExpressionTree member : made.getArguments()) {
                    members.add(constantValue(sub(receiver, member)));
                }
                Object asked = constantValue(args.get(0));
                if (asked == null || members.contains(null)) {
                    throw outside("Set.contains on a value known only when the workflow runs: the language has lists and maps", inv);
                }
                return new Core.Const(members.contains(asked), Scalar.BOOL);
            }
            if (on.equals("java.lang.String") && name.equals("join") && args.size() == 2) {
                Object separator = constantValue(args.get(0));
                if (separator instanceof String sep && !effectful(args.get(1)) && expr(args.get(1)) instanceof Core.MakeList made
                        && made.items().stream().allMatch(i -> i instanceof Core.Const c && c.value() instanceof String)) {
                    List<String> texts = new ArrayList<>();
                    made.items().forEach(i -> texts.add((String) ((Core.Const) i).value()));
                    return new Core.Const(String.join(sep, texts), Scalar.TEXT);
                }
                throw outside("String.join on values known only when the workflow runs", inv);
            }
            if (on.equals("java.util.concurrent.Future") && name.equals("resultNow") && receiver != null
                    && receiver.getLeaf() instanceof IdentifierTree id && joined.containsKey(id.getName().toString())) {
                return new Core.Var(joined.get(id.getName().toString()));
            }
            if (on.equals("java.util.concurrent.Future")) {
                throw rule("order", "reads a branch before join has waited for it, or by another way than resultNow()", inv);
            }
            JT rt = receiver == null ? null : typeOf(receiver);
            if (rt != null && rt.kind() == NK.RECORD && args.isEmpty() && declaring.getKind() == ElementKind.RECORD
                    && declaring.getRecordComponents().stream().anyMatch(rc -> rc.getSimpleName().contentEquals(name))) {
                return new Core.Field(need(expr(receiver), site), name);
            }
            if (rt != null && rt.kind() == NK.ENUM) {
                return enumCall(receiver, name, args, inv, site);
            }
            switch (on) {
                case "java.lang.String":
                    return textCall(m, receiver, name, args, inv, site);
                case "java.lang.Integer", "java.lang.Long", "java.lang.Double", "java.lang.Boolean", "java.lang.Character":
                    if (name.equals("valueOf") && args.size() == 1 && !typeOf(args.get(0)).nullable()) {
                        return expr(args.get(0));
                    }
                    if (name.endsWith("Value") && args.isEmpty() && receiver != null && name.startsWith(unboxed(on))) {
                        return need(expr(receiver), site);
                    }
                    break;
                case "java.util.List":
                    return listCall(m, receiver, name, args, inv, site);
                case "java.util.Map":
                    return mapCall(m, receiver, name, args, inv, site);
                case "java.util.Objects":
                    return objectsCall(name, args, inv, site);
                case "java.util.Set":
                    throw rule("operations", "reads a set in its order (Set." + name + "): a set has no order that is written down, and each"
                            + " host picks its own", inv);
                case "java.time.Duration":
                    throw outside("Duration." + name + ": a duration is how long a sleep waits, and no value of the language", inv);
                default:
                    break;
            }
            throw notAnOperation(on, name, inv);
        }

        private static String unboxed(String box) {
            return switch (box) {
                case "java.lang.Integer" -> "int";
                case "java.lang.Long" -> "long";
                case "java.lang.Double" -> "double";
                case "java.lang.Boolean" -> "boolean";
                default -> "char";
            };
        }

        /** A call of a method the language has no operation for: said to break a rule when it reads or changes the world. */
        private NotRead notAnOperation(String on, String name, Tree at) {
            String call = on.substring(on.lastIndexOf('.') + 1) + "." + name;
            if (on.equals("java.lang.System") || on.equals("java.lang.Runtime") || on.startsWith("java.time.") && name.equals("now")
                    || on.equals("java.util.Random") || on.equals("java.util.UUID") && name.equals("randomUUID")
                    || on.equals("java.lang.Math") && name.equals("random") || on.startsWith("java.util.concurrent.ThreadLocalRandom")
                    || on.startsWith("java.security.")) {
                return rule("closed", "calls " + call + ", which reads the host (its clock, its random numbers, its settings): a workflow"
                        + " reads its input and the answers to its steps", at);
            }
            if (on.startsWith("java.io.") || on.startsWith("java.nio.") || on.startsWith("java.net.") || on.equals("java.lang.Thread")
                    || on.startsWith("java.sql.")) {
                return rule("steps", "calls " + call + ", which acts on the world outside a step: nothing records it, and nothing"
                        + " repeats it or holds it back", at);
            }
            if (name.equals("hashCode") || name.equals("identityHashCode")) {
                return rule("operations", "calls " + call + ": a hash code is the host's own number for a value", at);
            }
            return outside("calls " + call + ", which is not an operation of the language", at);
        }

        private Core.Task task(ExecutableElement m, List<TreePath> args, Tree at, String site) {
            String name = String.valueOf(value(annotation(m, WORKER_TASK), "value"));
            List<Supplier<E>> operands = new ArrayList<>();
            List<String> keys = new ArrayList<>();
            List<TreePath> paths = new ArrayList<>();
            for (int n = 0; n < args.size(); n++) {
                VariableElement param = m.getParameters().get(n);
                if (param.getAnnotationMirrors().stream().anyMatch(a -> a.getAnnotationType().toString().endsWith("WorkflowInstanceIdInputParam"))) {
                    continue;
                }
                TreePath arg = args.get(n);
                JT to = jt(param.asType());
                keys.add(inputName(param));
                paths.add(arg);
                operands.add(() -> placed(coerce(expr(arg), typeOf(arg), to, arg.getLeaf()), arg.getLeaf()));
            }
            List<E> values = inOrder(paths, operands);
            LinkedHashMap<String, E> input = new LinkedHashMap<>();
            for (int n = 0; n < keys.size(); n++) {
                input.put(keys.get(n), values.get(n));
            }
            JT result = jt(m.getReturnType());
            AnnotationMirror named = null;
            for (AnnotationMirror am : m.getReturnType().getAnnotationMirrors()) {
                if (am.getAnnotationType().toString().equals(OUTPUT_PARAM)) {
                    named = am;
                }
            }
            if (result.kind() == NK.VOID) {
                return new Core.Task(new Core.Const(name, Scalar.TEXT), input, Core.NullT.NULL, null, site);
            }
            if (result.kind() == NK.ANY && named == null) {
                throw outside("a task whose result is typed Object: where its value is in the task's output is the host's reading", at);
            }
            String key = named != null ? String.valueOf(value(named, "value")) : wrapped(result) ? "result" : null;
            Type type = key == null ? Core.base(core(result)) : core(result);
            return new Core.Task(new Core.Const(name, Scalar.TEXT), input, type, key, site);
        }

        private E enumCall(TreePath receiver, String name, List<TreePath> args, MethodInvocationTree inv, String site) {
            switch (name) {
                case "name", "toString":
                    return op("enum.name", List.of(need(expr(receiver), site)), site);
                case "ordinal": {
                    // a constant's position is a constant of the program; a value's position is no value of the language
                    E of = expr(receiver);
                    if (of instanceof Core.Const c && c.value() instanceof String constant) {
                        Core.EnumT type = (Core.EnumT) Core.base(core(typeOf(receiver)));
                        return new Core.Const(type.constants().indexOf(constant), Scalar.INT);
                    }
                    throw outside("reads the position of an enum value (ordinal): the language has an enum's name, and switch on it", inv);
                }
                case "equals": {
                    JT other = typeOf(args.get(0));
                    List<E> v = inOrder(List.of(receiver, args.get(0)), List.of(() -> need(expr(receiver), site), () -> expr(args.get(0))));
                    if (other.kind() == NK.ENUM && other.type().toString().equals(typeOf(receiver).type().toString())) {
                        return op("eq.enum", v, site);
                    }
                    if (other.kind() == NK.ANY) {
                        throw rule("operations", "compares an enum with a value of any type: equality is of two values of one type", inv);
                    }
                    // a value of another type is never equal: only the receiver is read, for null
                    return new Core.Seq(new Core.Seq(v.get(0), v.get(1)), new Core.Const(false, Scalar.BOOL));
                }
                default:
                    throw outside("calls " + name + " on an enum: the language has name, ordinal and equals", inv);
            }
        }

        private E textCall(ExecutableElement m, TreePath receiver, String name, List<TreePath> args, MethodInvocationTree inv, String site) {
            if (name.equals("valueOf") && args.size() == 1) {
                JT t = typeOf(args.get(0));
                return text(List.of(part(expr(args.get(0)), t, inv)));
            }
            if (receiver == null) {
                throw notAnOperation("java.lang.String", name, inv);
            }
            switch (name) {
                case "hashCode": {
                    // the hash of text written in the program is a constant of the program; of a value, no value of the language
                    E of = expr(receiver);
                    if (of instanceof Core.Const c && c.value() instanceof String constant) {
                        return new Core.Const(constant.hashCode(), Scalar.INT);
                    }
                    throw outside("reads the hash of text (hashCode): the language compares text, and switches on it", inv);
                }
                case "isEmpty":
                    return op("text.isEmpty", List.of(need(expr(receiver), site)), site);
                case "length":
                    return op("text.length", List.of(need(expr(receiver), site)), site);
                case "equals": {
                    JT other = typeOf(args.get(0));
                    List<E> v = inOrder(List.of(receiver, args.get(0)), List.of(() -> need(expr(receiver), site), () -> expr(args.get(0))));
                    if (other.kind() == NK.TEXT) {
                        return op("eq.text", v, site);
                    }
                    if (other.kind() == NK.ANY && other.type().getKind() != TypeKind.NULL) {
                        throw rule("operations", "compares text with a value of any type: equality is of two values of one type", inv);
                    }
                    return new Core.Seq(new Core.Seq(v.get(0), v.get(1)), new Core.Const(false, Scalar.BOOL));
                }
                case "startsWith", "endsWith", "contains": {
                    if (args.size() != 1 || typeOf(args.get(0)).kind() != NK.TEXT) {
                        break;
                    }
                    List<E> v = inOrder(List.of(receiver, args.get(0)),
                            List.of(() -> need(expr(receiver), site), () -> need(expr(args.get(0)), site)));
                    return op("text." + name, v, site);
                }
                default:
                    break;
            }
            if (name.equals("toUpperCase") || name.equals("toLowerCase") || name.equals("format") || name.equals("formatted")) {
                throw rule("closed", "calls String." + name + ", whose result depends on the host's locale", inv);
            }
            throw notAnOperation("java.lang.String", name, inv);
        }

        private E listCall(ExecutableElement m, TreePath receiver, String name, List<TreePath> args, MethodInvocationTree inv, String site) {
            if (name.equals("of") && m.getModifiers().contains(Modifier.STATIC)) {
                if (m.isVarArgs()) {
                    throw unread("List.of with more than ten values, or with an array", inv);
                }
                List<Supplier<E>> operands = new ArrayList<>();
                for (TreePath a : args) {
                    operands.add(() -> placed(typeOf(a).nullable() ? need(expr(a), site) : expr(a), a.getLeaf()));
                }
                return new Core.MakeList(inOrder(args, operands));
            }
            if (receiver == null) {
                throw notAnOperation("java.util.List", name, inv);
            }
            switch (name) {
                case "size":
                    return op("list.size", List.of(need(expr(receiver), site)), site);
                case "isEmpty":
                    return op("list.isEmpty", List.of(need(expr(receiver), site)), site);
                case "get": {
                    Object index = constantValue(args.get(0));
                    E list = need(expr(receiver), site);
                    if (index instanceof Integer i) {
                        if (i < 0) {
                            throw outside("reads a list at " + i + ": an index below 0 is never in a list", inv);
                        }
                        return op("list.at", List.of(list, new Core.Const(i, Scalar.INT)), site);
                    }
                    limit("reads a list at an index known only when the workflow runs (" + site + ")");
                    return op("list.at", List.of(list, toInt(expr(args.get(0)), typeOf(args.get(0)), inv)), site);
                }
                default:
                    throw notAnOperation("java.util.List", name, inv);
            }
        }

        private E mapCall(ExecutableElement m, TreePath receiver, String name, List<TreePath> args, MethodInvocationTree inv, String site) {
            if (name.equals("of") && m.getModifiers().contains(Modifier.STATIC)) {
                List<TreePath> paths = new ArrayList<>();
                List<Supplier<E>> operands = new ArrayList<>();
                List<String> keys = new ArrayList<>();
                for (int n = 0; n + 1 < args.size(); n += 2) {
                    if (!(constant(args.get(n)) instanceof String key)) {
                        throw outside("Map.of with a key that is not text written in the code", inv);
                    }
                    if (keys.contains(key)) {
                        throw outside("Map.of with the key " + key + " twice: that has no result", inv);
                    }
                    keys.add(key);
                    TreePath value = args.get(n + 1);
                    paths.add(value);
                    operands.add(() -> placed(typeOf(value).nullable() ? need(expr(value), site) : expr(value), value.getLeaf()));
                }
                List<E> values = inOrder(paths, operands);
                LinkedHashMap<String, E> entries = new LinkedHashMap<>();
                for (int n = 0; n < keys.size(); n++) {
                    entries.put(keys.get(n), values.get(n));
                }
                return new Core.MakeMap(entries);
            }
            if (receiver != null && name.equals("get") && constant(args.get(0)) instanceof String key) {
                return op("map.get", List.of(need(expr(receiver), site), new Core.Const(key, Scalar.TEXT)), site);
            }
            if (receiver != null && name.equals("get")) {
                throw outside("reads a map at a key known only when the workflow runs", inv);
            }
            if (name.equals("keySet") || name.equals("entrySet") || name.equals("values") || name.equals("forEach")) {
                throw rule("operations", "goes over a map: the order of a map's keys is the host's own", inv);
            }
            throw notAnOperation("java.util.Map", name, inv);
        }

        private E objectsCall(String name, List<TreePath> args, MethodInvocationTree inv, String site) {
            if (name.equals("requireNonNull") && args.size() == 1) {
                return need(expr(args.get(0)), site);
            }
            if (name.equals("requireNonNull") && args.size() == 2) {
                if (!(constant(args.get(1)) instanceof String message)) {
                    throw outside("requireNonNull with a message known only when the workflow runs", inv);
                }
                return op("need", List.of(expr(args.get(0)), new Core.Const(message, Scalar.TEXT)), site);
            }
            if (name.equals("equals") && args.size() == 2) {
                JT a = typeOf(args.get(0));
                JT b = typeOf(args.get(1));
                List<E> v = inOrder(args, List.of(() -> expr(args.get(0)), () -> expr(args.get(1))));
                boolean aNull = a.type().getKind() == TypeKind.NULL;
                boolean bNull = b.type().getKind() == TypeKind.NULL;
                if (aNull || bNull) {
                    return op("isnull", List.of(v.get(aNull ? 1 : 0)), site);
                }
                if (a.kind() == NK.ANY || b.kind() == NK.ANY || a.kind() == NK.OTHER || b.kind() == NK.OTHER) {
                    throw rule("operations", "compares values of any type: equality is of two values of one type", inv);
                }
                if (a.kind() != b.kind() || a.kind() == NK.ENUM && !a.type().toString().equals(b.type().toString())) {
                    // values of two types: equal only when both are null
                    return new Core.If(op("isnull", List.of(v.get(0)), site), op("isnull", List.of(v.get(1)), site),
                            new Core.Const(false, Scalar.BOOL));
                }
                String kind = switch (a.kind()) {
                    case TEXT -> "text";
                    case INT -> "int";
                    case BOOL -> "bool";
                    case CHAR -> "char";
                    case ENUM -> "enum";
                    default -> throw outside("Objects.equals of two " + a.type() + ": equality is of text, ints, booleans, chars and enums", inv);
                };
                return op("eq." + kind, v, site);
            }
            throw notAnOperation("java.util.Objects", name, inv);
        }

        // -------------------------------------------------------------- steps of the SDK

        private E conductor(TreePath p, MethodInvocationTree inv, ExecutableElement m, String name, List<TreePath> args, String site) {
            switch (name) {
                case "workflowId":
                    return new Core.RunId();
                case "sleep": {
                    Long millis = duration(args.get(0));
                    if (millis == null) {
                        throw outside("sleeps for a time known only when the workflow runs", inv);
                    }
                    emit(new Core.Step(null, false, new Core.Sleep(millis, site)));
                    return new Core.Const(null, Core.NullT.NULL);
                }
                case "fanOut", "forEach": {
                    TreePath items = args.get(args.size() - 2);
                    TreePath body = args.get(args.size() - 1);
                    E list = need(expr(items), site);
                    JT itemType = jt(((DeclaredType) typeOf(items).type()).getTypeArguments().get(0));
                    scopes.push(new HashMap<>());
                    String item;
                    Core.Task task;
                    try {
                        if (body.getLeaf() instanceof LambdaExpressionTree lambda && lambda.getParameters().size() == 1) {
                            item = declare(lambda.getParameters().get(0).getName().toString());
                            Tree lb = lambda.getBody();
                            while (lb instanceof ParenthesizedTree par) {
                                lb = par.getExpression();
                            }
                            if (!(lb instanceof MethodInvocationTree call)
                                    || !(trees.getElement(sub(body, call.getMethodSelect())) instanceof ExecutableElement tm)
                                    || annotation(tm, WORKER_TASK) == null) {
                                throw outside("the body of " + name + " does more than call one task and return its result", inv);
                            }
                            List<TreePath> taskArgs = new ArrayList<>();
                            call.getArguments().forEach(a -> taskArgs.add(sub(body, a)));
                            Core.Task[] made = new Core.Task[1];
                            if (!arm(() -> made[0] = task(tm, taskArgs, call, site)).isEmpty()) {
                                throw outside("the body of " + name + " does more than call one task and return its result", inv);
                            }
                            task = made[0];
                            if (name.equals("forEach")) {
                                limit("forEach with a lambda, not a reference to a task method (" + site + ")");
                            }
                            for (E given : task.input().values()) {
                                if (mentions(given, item) && !(given instanceof Core.Var)) {
                                    limit("the body of " + name + " builds a value from the item (" + site + ")");
                                } else if (canFail(given)) {
                                    limit("the body of " + name + " computes a value that can fail (" + site + ")");
                                }
                            }
                        } else if (body.getLeaf() instanceof MemberReferenceTree && trees.getElement(body) instanceof ExecutableElement tm
                                && annotation(tm, WORKER_TASK) != null && tm.getParameters().size() == 1) {
                            item = declare("item");
                            LinkedHashMap<String, E> input = new LinkedHashMap<>();
                            input.put(inputName(tm.getParameters().get(0)), new Core.Var(item));
                            JT result = jt(tm.getReturnType());
                            String key = wrapped(result) ? "result" : null;
                            task = new Core.Task(new Core.Const(String.valueOf(value(annotation(tm, WORKER_TASK), "value")), Scalar.TEXT), input,
                                    result.kind() == NK.VOID ? Core.NullT.NULL : key == null ? Core.base(core(result)) : core(result), key, site);
                        } else {
                            throw outside("the body of " + name + " is not a lambda or a reference to a task, written there", inv);
                        }
                    } finally {
                        scopes.pop();
                    }
                    String result = temp();
                    emit(new Core.Many(result, true, name.equals("fanOut"), item, list, task, site));
                    return new Core.Var(result);
                }
                case "child", "startWorkflow": {
                    if (name.equals("startWorkflow") && args.size() == 3 && constant(args.get(0)) instanceof String started
                            && constant(args.get(1)) instanceof Integer version) {
                        emit(new Core.Step(null, false, new Core.Start(started, version, placed(expr(args.get(2)), inv), site)));
                        return new Core.Const(null, Core.NullT.NULL);
                    }
                    if (!(args.get(0).getLeaf() instanceof MemberReferenceTree) || !(trees.getElement(args.get(0)) instanceof ExecutableElement wm)
                            || annotation(wm, WORKFLOW) == null || args.size() > 2) {
                        throw unread(name + " of a workflow not named by a reference to its method, with one argument", inv);
                    }
                    AnnotationMirror wf = annotation(wm, WORKFLOW);
                    Object declaredName = value(wf, "name");
                    String workflow = declaredName == null || declaredName.toString().isEmpty() ? wm.getSimpleName().toString() : declaredName.toString();
                    E input;
                    if (args.size() == 1) {
                        input = new Core.MakeMap(new LinkedHashMap<>());
                    } else {
                        VariableElement param = wm.getParameters().get(0);
                        E value = placed(coerce(expr(args.get(1)), typeOf(args.get(1)), jt(param.asType()), inv), inv);
                        if (wrapped(jt(param.asType()))) {
                            LinkedHashMap<String, E> entries = new LinkedHashMap<>();
                            entries.put(inputName(param), value);
                            input = new Core.MakeMap(entries);
                        } else {
                            input = value;
                        }
                    }
                    if (name.equals("startWorkflow")) {
                        emit(new Core.Step(null, false, new Core.Start(workflow, null, input, site)));
                        return new Core.Const(null, Core.NullT.NULL);
                    }
                    JT result = jt(wm.getReturnType());
                    String key = wrapped(result) ? "result" : null;
                    Type type = result.kind() == NK.VOID ? Core.NullT.NULL : key == null ? Core.base(core(result)) : core(result);
                    String var = type == Core.NullT.NULL ? null : temp();
                    emit(new Core.Step(var, var != null, new Core.Child(workflow, null, input, type, key, site)));
                    return var == null ? new Core.Const(null, Core.NullT.NULL) : new Core.Var(var);
                }
                case "async":
                    throw unread("async whose branch is not kept in a variable of its own", inv);
                case "join":
                    throw unread("join used as a value", inv);
                default:
                    throw outside("the step Conductor." + name + ": the language has no such step", inv);
            }
        }

        /** {@code task(name).input(key, value)...as(Type.class)}: a task named in the code, or by a value. */
        private E namedTask(TreePath p, MethodInvocationTree end, String how, String site) {
            List<Object[]> inputs = new ArrayList<>();
            MethodInvocationTree call = end;
            TreePath at = p;
            TreePath taskName;
            while (true) {
                if (!(call.getMethodSelect() instanceof MemberSelectTree ms) || !(ms.getExpression() instanceof MethodInvocationTree before)) {
                    throw unread("a task(...) not written as one chain", end);
                }
                TreePath beforePath = sub(at, before);
                String method = before.getMethodSelect() instanceof MemberSelectTree bs ? bs.getIdentifier().toString()
                        : before.getMethodSelect().toString();
                if (method.equals("input") && before.getArguments().size() == 2) {
                    if (!(constant(sub(beforePath, before.getArguments().get(0))) instanceof String key)) {
                        throw outside("gives a task an input whose key is known only when the workflow runs", end);
                    }
                    inputs.add(0, new Object[] {key, sub(beforePath, before.getArguments().get(1))});
                } else if (method.equals("ref")) {
                    // the name of the step in the definition: no part of what the program means
                } else if (method.endsWith("task") && before.getArguments().size() == 1) {
                    taskName = sub(beforePath, before.getArguments().get(0));
                    break;
                } else {
                    throw unread("the step TaskCall." + method, end);
                }
                at = beforePath;
                call = before;
            }
            List<TreePath> paths = new ArrayList<>();
            List<Supplier<E>> operands = new ArrayList<>();
            TreePath named = taskName;
            paths.add(named);
            operands.add(() -> text(List.of(expr(named))));
            for (Object[] in : inputs) {
                TreePath value = (TreePath) in[1];
                paths.add(value);
                operands.add(() -> placed(expr(value), value.getLeaf()));
            }
            List<E> values = inOrder(paths, operands);
            LinkedHashMap<String, E> input = new LinkedHashMap<>();
            for (int n = 0; n < inputs.size(); n++) {
                input.put((String) inputs.get(n)[0], values.get(n + 1));
            }
            E nameValue = values.get(0) instanceof Core.Text t && t.parts().size() == 1 && t.parts().get(0) instanceof Core.Const c
                    && c.value() instanceof String ? t.parts().get(0) : values.get(0);
            Type type;
            String key;
            if (how.equals("asMap")) {
                type = new Core.MapT(Core.AnyT.ANY);
                key = null;
            } else {
                Tree literal = end.getArguments().get(0);
                if (!(literal instanceof MemberSelectTree cls) || !cls.getIdentifier().contentEquals("class")) {
                    throw unread("a task read as a type not written there", end);
                }
                JT result = jt(trees.getTypeMirror(sub(p, cls.getExpression())));
                if (result.kind() == NK.ANY) {
                    throw outside("a task whose result is typed Object: where its value is in the task's output is the host's reading", end);
                }
                key = wrapped(result) ? "result" : null;
                type = key == null ? Core.base(core(result)) : core(new JT(result.kind(), true, result.type()));
            }
            String result = temp();
            emit(new Core.Step(result, true, new Core.Task(nameValue, input, type, key, site)));
            return new Core.Var(result);
        }

        /**
         * {@code http(ref).get(uri).header(k, v).body(x).as(Type.class)} and
         * {@code llm(ref).model(m).system(s).prompt(p).as(Type.class)}: a step the server does itself.
         */
        private E serverStep(TreePath p, MethodInvocationTree end, String kind, String site) {
            List<Object[]> parts = new ArrayList<>(); // the key in the request, the path of its value
            List<Object[]> headers = new ArrayList<>();
            String method = null;
            MethodInvocationTree call = end;
            TreePath at = p;
            while (true) {
                if (!(call.getMethodSelect() instanceof MemberSelectTree ms) || !(ms.getExpression() instanceof MethodInvocationTree before)) {
                    throw unread("a " + kind + "(...) not written as one chain", end);
                }
                TreePath beforePath = sub(at, before);
                String word = before.getMethodSelect() instanceof MemberSelectTree bs ? bs.getIdentifier().toString()
                        : before.getMethodSelect().toString();
                List<? extends ExpressionTree> given = before.getArguments();
                if (word.endsWith(kind) && given.size() == 1 && !(before.getMethodSelect() instanceof MemberSelectTree sel
                        && sel.getExpression() instanceof MethodInvocationTree)) {
                    break; // http(ref), llm(ref): the name of the step in the definition
                }
                switch (kind + "." + word) {
                    case "http.get", "http.post", "http.put", "http.delete" -> {
                        method = word.toUpperCase(java.util.Locale.ROOT);
                        parts.add(0, new Object[] {"uri", sub(beforePath, given.get(0))});
                    }
                    case "http.body" -> parts.add(0, new Object[] {"body", sub(beforePath, given.get(0))});
                    case "http.header" -> {
                        if (!(constant(sub(beforePath, given.get(0))) instanceof String key)) {
                            throw outside("a header whose name is known only when the workflow runs", end);
                        }
                        headers.add(0, new Object[] {key, sub(beforePath, given.get(1))});
                    }
                    case "llm.model" -> parts.add(0, new Object[] {"model", sub(beforePath, given.get(0))});
                    case "llm.system" -> parts.add(0, new Object[] {"system", sub(beforePath, given.get(0))});
                    case "llm.prompt" -> parts.add(0, new Object[] {"prompt", sub(beforePath, given.get(0))});
                    case "http.retries", "llm.retries" -> {
                        // how hard the server tries before it answers: no part of what is asked
                    }
                    default -> throw outside("the step " + kind + "(...)." + word + ": the language has no such part of the request", end);
                }
                at = beforePath;
                call = before;
            }
            List<TreePath> paths = new ArrayList<>();
            List<Supplier<E>> operands = new ArrayList<>();
            for (Object[] part : parts) {
                TreePath value = (TreePath) part[1];
                paths.add(value);
                operands.add(() -> placed(expr(value), value.getLeaf()));
            }
            for (Object[] header : headers) {
                TreePath value = (TreePath) header[1];
                paths.add(value);
                operands.add(() -> expr(value));
            }
            List<E> values = inOrder(paths, operands);
            LinkedHashMap<String, E> input = new LinkedHashMap<>();
            if (method != null) {
                input.put("method", new Core.Const(method, Scalar.TEXT));
            }
            for (int n = 0; n < parts.size(); n++) {
                input.put((String) parts.get(n)[0], values.get(n));
            }
            if (!headers.isEmpty()) {
                LinkedHashMap<String, E> named = new LinkedHashMap<>();
                for (int n = 0; n < headers.size(); n++) {
                    named.put((String) headers.get(n)[0], values.get(parts.size() + n));
                }
                input.put("headers", new Core.MakeMap(named));
            }
            Type type;
            if (end.getArguments().isEmpty()) {
                type = Core.AnyT.ANY; // asJson: the answer as it is
            } else {
                Tree literal = end.getArguments().get(0);
                if (!(literal instanceof MemberSelectTree cls) || !cls.getIdentifier().contentEquals("class")) {
                    throw unread("a step read as a type not written there", end);
                }
                JT result = jt(trees.getTypeMirror(sub(p, cls.getExpression())));
                type = result.kind() == NK.ANY ? Core.AnyT.ANY : result.kind() == NK.RECORD ? Core.base(core(result))
                        : core(new JT(result.kind(), true, result.type()));
            }
            String result = temp();
            emit(new Core.Step(result, true, new Core.Ask(kind, input, type, kind.equals("http") ? List.of("response", "body") : List.of("result"),
                    site)));
            return new Core.Var(result);
        }

        private boolean mentions(E e, String var) {
            return switch (e) {
                case Core.Var v -> v.name().equals(var);
                case Core.Field f -> mentions(f.of(), var);
                case Core.Op o -> o.args().stream().anyMatch(a -> mentions(a, var));
                case Core.If i -> mentions(i.test(), var) || mentions(i.then(), var) || mentions(i.otherwise(), var);
                case Core.MakeRecord r -> r.fields().values().stream().anyMatch(a -> mentions(a, var));
                case Core.MakeList l -> l.items().stream().anyMatch(a -> mentions(a, var));
                case Core.MakeMap m -> m.entries().values().stream().anyMatch(a -> mentions(a, var));
                case Core.Text t -> t.parts().stream().anyMatch(a -> mentions(a, var));
                case Core.Seq q -> mentions(q.first(), var) || mentions(q.then(), var);
                default -> false;
            };
        }

        /** Whether evaluating the expression can be a fault: it has an operation that is not defined everywhere. */
        private boolean canFail(E e) {
            return switch (e) {
                case Core.Field f -> canFail(f.of());
                case Core.Op o -> Ops.TABLE.get(o.op()).undefined() != null || o.args().stream().anyMatch(this::canFail);
                case Core.If i -> canFail(i.test()) || canFail(i.then()) || canFail(i.otherwise());
                case Core.MakeRecord r -> r.fields().values().stream().anyMatch(this::canFail);
                case Core.MakeList l -> l.items().stream().anyMatch(this::canFail);
                case Core.MakeMap m -> m.entries().values().stream().anyMatch(this::canFail);
                case Core.Text t -> t.parts().stream().anyMatch(this::canFail);
                case Core.Seq q -> canFail(q.first()) || canFail(q.then());
                default -> false;
            };
        }

        private Long duration(TreePath p) {
            if (p.getLeaf() instanceof MethodInvocationTree inv && trees.getElement(sub(p, inv.getMethodSelect())) instanceof ExecutableElement m
                    && ((TypeElement) m.getEnclosingElement()).getQualifiedName().contentEquals("java.time.Duration")
                    && inv.getArguments().size() == 1 && constantValue(sub(p, inv.getArguments().get(0))) instanceof Number n) {
                long v = n.longValue();
                return switch (m.getSimpleName().toString()) {
                    case "ofMillis" -> v;
                    case "ofSeconds" -> v * 1000;
                    case "ofMinutes" -> v * 60_000;
                    case "ofHours" -> v * 3_600_000;
                    case "ofDays" -> v * 86_400_000;
                    default -> null;
                };
            }
            return null;
        }

        /** The code of a lambda, read in place: its statements, and the value it ends with (null: none). */
        private E lambda(TreePath p, JT type) {
            if (p.getLeaf() instanceof IdentifierTree id && lambdas.containsKey(id.getName().toString())) {
                return lambda(lambdas.get(id.getName().toString()), type);
            }
            if (p.getLeaf() instanceof MemberReferenceTree && trees.getElement(p) instanceof ExecutableElement tm
                    && annotation(tm, WORKER_TASK) != null && tm.getParameters().isEmpty()) {
                Core.Task task = task(tm, List.of(), p.getLeaf(), site(p.getLeaf()));
                String result = task.result() == Core.NullT.NULL ? null : temp();
                emit(new Core.Step(result, result != null, task));
                return result == null ? null : new Core.Var(result);
            }
            if (!(p.getLeaf() instanceof LambdaExpressionTree lambda) || !lambda.getParameters().isEmpty()) {
                throw unread("code given to a step that is not a lambda with no parameters, written there", p.getLeaf());
            }
            JT kept = returns;
            LinkedHashMap<String, Core.Branch> around = started;
            started = new LinkedHashMap<>();
            returns = type;
            scopes.push(new HashMap<>());
            try {
                TreePath body = sub(p, lambda.getBody());
                if (lambda.getBodyKind() == LambdaExpressionTree.BodyKind.EXPRESSION) {
                    if (type.kind() == NK.VOID) {
                        expressionStatement(body);
                        return null;
                    }
                    return coerce(expr(body), typeOf(body), type, lambda.getBody());
                }
                List<? extends StatementTree> statements = ((BlockTree) lambda.getBody()).getStatements();
                for (int n = 0; n < statements.size(); n++) {
                    StatementTree s = statements.get(n);
                    if (n == statements.size() - 1 && s instanceof ReturnTree r && r.getExpression() != null) {
                        TreePath value = sub(body, r.getExpression());
                        return coerce(expr(value), typeOf(value), type, s);
                    }
                    if (returnsInside(s)) {
                        throw unread("a lambda that returns before its end", s);
                    }
                    statement(sub(body, s));
                }
                return null;
            } finally {
                scopes.pop();
                returns = kept;
                boolean left = !started.isEmpty();
                started = around;
                if (left) {
                    throw new NotRead(Why.RULE, "order", "starts a branch with async that join never waits for");
                }
            }
        }

        private boolean returnsInside(Tree t) {
            boolean[] found = {false};
            new com.sun.source.util.TreeScanner<Void, Void>() {
                @Override
                public Void visitReturn(ReturnTree node, Void v) {
                    found[0] = true;
                    return null;
                }

                @Override
                public Void visitLambdaExpression(LambdaExpressionTree node, Void v) {
                    return null;
                }
            }.scan(t, null);
            return found[0];
        }

        private Core.Branch branch(TreePath p, MethodInvocationTree async) {
            TreePath body = sub(p, async.getArguments().get(0));
            JT type = jt(((DeclaredType) typeOf(p).type()).getTypeArguments().get(0));
            String var = temp();
            E[] result = new E[1];
            List<S> statements = arm(() -> result[0] = lambda(body, type));
            if (result[0] == null) {
                throw unread("a branch with no result", async);
            }
            return new Core.Branch(var, core(type), statements, result[0]);
        }

        private void join(TreePath p, MethodInvocationTree inv) {
            List<String> named = new ArrayList<>();
            for (ExpressionTree a : inv.getArguments()) {
                if (!(a instanceof IdentifierTree id) || !started.containsKey(id.getName().toString())) {
                    throw rule("order", "join waits for something other than the branches async started since the last join", inv);
                }
                named.add(id.getName().toString());
            }
            if (!new HashSet<>(named).equals(started.keySet())) {
                throw rule("order", "join does not wait for every branch async started: a branch left running is not in the order of the run", inv);
            }
            // the branches in the order join names them: Java takes their results, and their failures, in that order
            List<Core.Branch> branches = new ArrayList<>();
            for (String javaName : named) {
                Core.Branch branch = started.get(javaName);
                branches.add(branch);
                joined.put(javaName, branch.var());
            }
            started.clear();
            emit(new Core.Fork(branches));
        }

        /** {@code switchOn(name, value).when(...)...get()}: a switch whose cases are lambdas, with a value. */
        private E switchOn(TreePath p, MethodInvocationTree get, String site) {
            List<Object[]> cases = new ArrayList<>(); // label path (null: otherwise), body path
            TreePath at = p;
            MethodInvocationTree call = get;
            String name;
            TreePath value;
            while (true) {
                if (!(call.getMethodSelect() instanceof MemberSelectTree ms) || !(ms.getExpression() instanceof MethodInvocationTree before)) {
                    throw unread("a switchOn not written as one chain", get);
                }
                TreePath beforePath = sub(at, before);
                String method = before.getMethodSelect() instanceof MemberSelectTree bs ? bs.getIdentifier().toString()
                        : before.getMethodSelect().toString();
                if (method.equals("when")) {
                    cases.add(0, new Object[] {sub(beforePath, before.getArguments().get(0)), sub(beforePath, before.getArguments().get(1))});
                } else if (method.equals("otherwise")) {
                    cases.add(new Object[] {null, sub(beforePath, before.getArguments().get(0))});
                } else if (method.endsWith("switchOn")) {
                    if (!(constant(sub(beforePath, before.getArguments().get(0))) instanceof String n)) {
                        throw outside("names a switchOn with text known only when the workflow runs", get);
                    }
                    name = n;
                    value = sub(beforePath, before.getArguments().get(1));
                    break;
                } else {
                    throw unread("a switchOn not written as one chain", get);
                }
                at = beforePath;
                call = before;
            }
            String switchName = name;
            JT vt = typeOf(value);
            if (vt.kind() != NK.INT && vt.kind() != NK.CHAR && vt.kind() != NK.TEXT && vt.kind() != NK.ENUM && vt.kind() != NK.BOOL) {
                throw rule("operations", "switches on a " + vt.type() + ": a case is chosen by a value with one way to be written", get);
            }
            JT type = typeOf(p);
            boolean valued = type.kind() != NK.VOID && !(type.type() != null && type.type().toString().equals("java.lang.Void"));
            String subject = temp();
            emit(new Core.Let(subject, null, expr(value)));
            String result = valued ? temp() : null;
            if (valued) {
                emit(new Core.Let(result, Core.opt(core(type)), null));
            }
            List<Core.Case> arms = new ArrayList<>();
            Supplier<List<S>> otherwise = () -> List.of(new Core.Fail(null, text(List.of(
                    new Core.Const("switch " + switchName + " has no case for ", Scalar.TEXT), new Core.Var(subject)))));
            for (Object[] c : cases) {
                TreePath body = (TreePath) c[1];
                JT bodyType = valued ? type : new JT(NK.VOID, false, null);
                Supplier<List<S>> arm = () -> arm(() -> {
                    E v = lambda(body, bodyType);
                    if (valued) {
                        emit(new Core.Set(result, v == null ? new Core.Const(null, Core.NullT.NULL) : v));
                    }
                });
                if (c[0] == null) {
                    otherwise = arm;
                } else {
                    Object label = constant((TreePath) c[0]);
                    if (label == null) {
                        throw outside("a case of switchOn that is not a constant", get);
                    }
                    arms.add(new Core.Case(List.of(vt.kind() == NK.CHAR && label instanceof Integer i ? (Object) (char) (int) i : label), arm.get()));
                }
            }
            Core.Switch sw = new Core.Switch(vt.nullable() ? need(new Core.Var(subject), site) : new Core.Var(subject), arms, otherwise.get(), site);
            if (vt.nullable()) {
                // a value that is null has no case of its own: it takes the default
                emit(new Core.IfS(op("isnull", List.of(new Core.Var(subject)), site), otherwise.get(), List.of(sw)));
            } else {
                emit(sw);
            }
            return valued ? new Core.Var(result) : new Core.Const(null, Core.NullT.NULL);
        }
    }
}
