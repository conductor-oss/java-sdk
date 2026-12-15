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

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The specification of the compiled workflow language ({@code language.json}) is what the compiler
 * accepts: an entry taken out of it takes its construct out of the language, code it does not list
 * is refused, and the page in the docs is the same file.
 */
class LanguageTest {

    private static final Language LANGUAGE = Language.get();

    /** The workflows of {@link CompilerTest} that compile. */
    private static List<WorkflowSpec> compiling() {
        List<WorkflowSpec> out = new ArrayList<>();
        for (Class<?> type : CompilerTest.class.getDeclaredClasses()) {
            if (Arrays.stream(type.getDeclaredMethods()).noneMatch(m -> m.isAnnotationPresent(Workflow.class))) {
                continue;
            }
            for (WorkflowSpec spec : WorkflowSpec.of(type)) {
                try {
                    Compiler.compile(spec);
                    out.add(spec);
                } catch (CompileRefusal refused) {
                    // a fixture of what is refused
                }
            }
        }
        assertTrue(out.size() >= 15, "the fixtures that compile: " + out.size());
        return out;
    }

    /**
     * The specification is what admits: for every workflow that compiles and every entry it was
     * admitted by, the same compiler given the specification without that entry refuses it.
     */
    @Test
    void anEntryTakenOutOfTheSpecificationTakesItsConstructOutOfTheLanguage() {
        List<String> stillCompiled = new ArrayList<>();
        int checked = 0;
        for (WorkflowSpec spec : compiling()) {
            Compiler.Compiled compiled = Compiler.compile(spec);
            assertFalse(compiled.admittedBy.isEmpty());
            for (String entry : compiled.admittedBy) {
                checked++;
                try {
                    Compiler.compile(spec, LANGUAGE.without(entry));
                    stillCompiled.add(spec.name + " without " + entry);
                } catch (CompileRefusal refused) {
                    // as it must be
                }
            }
        }
        assertTrue(stillCompiled.isEmpty(), "compiled without an entry that admitted it:\n  " + String.join("\n  ", stillCompiled));
        assertTrue(checked > 300, "entries checked: " + checked);
    }

    /** A compile records entries of the specification and nothing else, and its definition names the specification's version. */
    @Test
    @SuppressWarnings("unchecked")
    void aCompiledWorkflowIsAdmittedByEntriesOfTheSpecification() {
        Set<String> entries = LANGUAGE.entries().stream().map(Language.Entry::key).collect(Collectors.toSet());
        for (WorkflowSpec spec : compiling()) {
            Compiler.Compiled compiled = Compiler.compile(spec);
            Set<String> unknown = new TreeSet<>(compiled.admittedBy);
            unknown.removeAll(entries);
            assertTrue(unknown.isEmpty(), spec.name + " was admitted by " + unknown);
            assertTrue(compiled.admittedBy.contains("form program.method"), spec.name);
            Map<String, Object> metadata = (Map<String, Object>) ((Map<String, Object>) compiled.definition.get("metadata")).get("compiled");
            assertEquals(LANGUAGE.version(), metadata.get("language"));
        }
    }

    // ------------------------------------------------------------------ what the specification does not list

    public record Order(String id, int quantity, float weight) {}

    public static class NotListed {
        private final CompilerTest.Tasks tasks;

        public NotListed(CompilerTest.Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "lt_trim", compiled = true)
        public String aStringMethod(@InputParam("name") String name) {
            return tasks.greet(name.trim());
        }

        @Workflow(name = "lt_math", compiled = true)
        public String aMethodOnConstants(@InputParam("name") String name) {
            int most = 3;
            return tasks.greet(name + Math.max(most, 2));
        }

        @Workflow(name = "lt_float", compiled = true)
        public String aFloat(@InputParam("name") String name) {
            float half = 0.5f;
            return tasks.greet(name + (half > 0 ? "+" : "-"));
        }

        @Workflow(name = "lt_exception", compiled = true)
        public String anExceptionClass(@InputParam("name") String name) {
            if (name.isEmpty()) {
                throw new java.util.NoSuchElementException("no name");
            }
            return tasks.greet(name);
        }

        @Workflow(name = "lt_static", compiled = true)
        public String aStaticField(@InputParam("name") String name) {
            Boolean yes = Boolean.TRUE;
            return tasks.greet(name + yes);
        }

        @Workflow(name = "lt_void", compiled = true)
        public void aVoidMethod(@InputParam("name") String name) {
            tasks.greet(name);
        }

        @Workflow(name = "lt_type", compiled = true)
        public String aTypeOfValue(Order order) {
            return tasks.greet(order.id());
        }

        @Workflow(name = "lt_sdk", compiled = true)
        public String anSdkCall(@InputParam("name") String name) {
            return tasks.greet(name + org.conductoross.conductor.sdk.Conductor.now());
        }
    }

    private static String refusal(String method) {
        return refusal(NotListed.class, method);
    }

    private static String refusal(Class<?> type, String method) {
        WorkflowSpec spec = WorkflowSpec.of(type).stream().filter(w -> w.method.getName().equals(method)).findFirst().orElseThrow();
        return assertThrows(CompileRefusal.class, () -> Compiler.compile(spec), method).getMessage();
    }

    @Test
    void whatTheSpecificationDoesNotListIsRefusedWhereItIs() {
        String notInLanguage = ", which is not in the compiled workflow language";
        assertTrue(refusal("aStringMethod").contains("calls String.trim" + notInLanguage), refusal("aStringMethod"));
        assertTrue(refusal("aMethodOnConstants").contains("calls Math.max" + notInLanguage), refusal("aMethodOnConstants"));
        assertTrue(refusal("aFloat").contains("a float"), refusal("aFloat"));
        assertTrue(refusal("anExceptionClass").contains("makes a new NoSuchElementException this way" + notInLanguage),
                refusal("anExceptionClass"));
        assertTrue(refusal("aStaticField").contains("reads static field TRUE"), refusal("aStaticField"));
        assertTrue(refusal("aVoidMethod").contains("returns nothing (a void method)" + notInLanguage), refusal("aVoidMethod"));
        assertTrue(refusal("aTypeOfValue").contains("reads a float from outside the workflow"), refusal("aTypeOfValue"));
        for (String method : List.of("aStringMethod", "aMethodOnConstants", "aFloat", "anExceptionClass", "aStaticField", "aVoidMethod",
                "aTypeOfValue", "anSdkCall")) {
            // each names the line of the code it refuses
            assertTrue(refusal(method).matches("(?s).*LanguageTest\\$NotListed\\." + method + ":\\d+: .*"), refusal(method));
        }
    }

    // ------------------------------------------------------------------ a rule's conditions

    public record Loose(String name, CompilerTest.Region region, Object any, long count, int n, boolean flag, List<String> items,
            Map<String, String> labels) {}

    /** Code a rule admits, outside the conditions the rule gives. */
    public static class OutsideConditions {
        private final CompilerTest.Tasks tasks;

        public OutsideConditions(CompilerTest.Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "lt_enum_equals", compiled = true)
        public String enumEqualsAValueOfNoKnownClass(Loose in) {
            return in.region().equals(in.any()) ? tasks.greet("a") : tasks.greet("b");
        }

        @Workflow(name = "lt_text_equals", compiled = true)
        public String textEqualsAValueOfNoKnownClass(Loose in) {
            return in.name().equals(in.any()) ? tasks.greet("a") : tasks.greet("b");
        }

        @Workflow(name = "lt_map_key", compiled = true)
        public String aMapKeyKnownLater(Loose in) {
            return tasks.take(Map.of(in.name(), "a"));
        }

        @Workflow(name = "lt_map_get", compiled = true)
        public String aMapReadAtAKeyKnownLater(Loose in) {
            return tasks.greet(in.labels().get(in.name()));
        }

        @Workflow(name = "lt_message", compiled = true)
        public String aMessageKnownLater(Loose in) {
            return tasks.greet(Objects.requireNonNull(in.name(), in.name()));
        }

        @Workflow(name = "lt_duration", compiled = true)
        public String aDurationKnownLater(Loose in) {
            sleep(Duration.ofSeconds(in.count()));
            return tasks.greet(in.name());
        }

        @Workflow(name = "lt_long", compiled = true)
        public String aLongComputedLater(Loose in) {
            return tasks.take(in.count() + 1L);
        }

        @Workflow(name = "lt_any", compiled = true)
        public String aValueOfAnyTypeRead(Loose in) {
            return tasks.greet("any " + in.any());
        }

        @Workflow(name = "lt_chosen", compiled = true)
        public String aListChosenByACondition(Loose in) {
            return tasks.take(in.flag() ? in.items() : List.of("none"));
        }

        @Workflow(name = "lt_loop", compiled = true)
        public String aLoopThatEndsOnAValueKnownLater(Loose in) {
            int turns = 0;
            while (turns < in.n()) {
                turns++;
            }
            return tasks.take(turns);
        }

        // on one line: what a loop holds is read from its instructions, not from its lines
        @Workflow(name = "lt_loop_task", compiled = true)
        public String aLoopThatCallsATask(Loose in) {
            String out = in.name();
            for (int i = 0; i < 2; i++) { out = tasks.greet(out); }
            return out;
        }

        @Workflow(name = "lt_loop_lambda", compiled = true)
        public String aLoopThatCallsALambdaThatCallsATask(Loose in) {
            java.util.function.Supplier<String> greet = () -> tasks.greet(in.name());
            String out = "";
            for (int i = 0; i < 2; i++) { out = greet.get(); }
            return out;
        }

        @Workflow(name = "lt_loop_step", compiled = true)
        public String aLoopThatSleeps(Loose in) {
            for (int i = 0; i < 2; i++) { sleep(Duration.ofSeconds(1)); }
            return tasks.greet(in.name());
        }

        @Workflow(name = "lt_switch_on", compiled = true)
        public String aSwitchOnALong(Loose in) {
            return switchOn("route", in.count()).when(1L, () -> tasks.greet("a")).otherwise(() -> tasks.greet("b")).get();
        }
    }

    /** A construct that meets a rule but not its conditions is refused too, and a listed method is refused with its rule's conditions. */
    @Test
    void codeOutsideARulesConditionsIsRefused() {
        Class<?> type = OutsideConditions.class;
        String form = " in a form a compiled workflow does not have (it is admitted when ";
        assertTrue(refusal(type, "enumEqualsAValueOfNoKnownClass").contains("Region.equals" + form + "the enum is a plain enum; the class"
                + " of the argument is known when the workflow is compiled"), refusal(type, "enumEqualsAValueOfNoKnownClass"));
        assertTrue(refusal(type, "textEqualsAValueOfNoKnownClass").contains("calls String.equals" + form + "the class of the argument is"
                + " known when the workflow is compiled"), refusal(type, "textEqualsAValueOfNoKnownClass"));
        assertTrue(refusal(type, "aMapKeyKnownLater").contains("calls Map.of" + form + "the keys are String constants, each once"),
                refusal(type, "aMapKeyKnownLater"));
        assertTrue(refusal(type, "aMapReadAtAKeyKnownLater").contains("calls Map.get" + form + "the keys are String constants"),
                refusal(type, "aMapReadAtAKeyKnownLater"));
        assertTrue(refusal(type, "aMessageKnownLater").contains("calls Objects.requireNonNull" + form + "the message is a String constant"),
                refusal(type, "aMessageKnownLater"));
        // on constants only
        assertTrue(refusal(type, "aDurationKnownLater").contains("calls Duration.ofSeconds" + form + "the receiver and every argument are"
                + " constants"), refusal(type, "aDurationKnownLater"));
        assertTrue(refusal(type, "aLongComputedLater").contains("computes with a long"), refusal(type, "aLongComputedLater"));
        assertTrue(refusal(type, "aValueOfAnyTypeRead").contains("writes a Object into text"), refusal(type, "aValueOfAnyTypeRead"));
        assertTrue(refusal(type, "aListChosenByACondition").contains("a value chosen by a condition the server cannot compute"),
                refusal(type, "aListChosenByACondition"));
        assertTrue(refusal(type, "aLoopThatEndsOnAValueKnownLater").contains("a loop that ends on a value known only when the workflow runs"),
                refusal(type, "aLoopThatEndsOnAValueKnownLater"));
        for (String loop : List.of("aLoopThatCallsATask", "aLoopThatCallsALambdaThatCallsATask", "aLoopThatSleeps")) {
            assertTrue(refusal(type, loop).contains("a loop that calls a task or the server is not compiled yet (use forEach or fanOut"),
                    refusal(type, loop));
        }
        assertTrue(refusal(type, "aSwitchOnALong").contains("switches on a value whose text the server does not write as Java does"),
                refusal(type, "aSwitchOnALong"));
    }

    // ------------------------------------------------------------------ the specification itself

    /** Every method and constructor the specification names is one the JDK or the SDK has. */
    @Test
    void everyMethodTheSpecificationNamesExists() throws Exception {
        for (Language.Entry entry : LANGUAGE.entries()) {
            if (entry.kind() != Language.Kind.CALL && entry.kind() != Language.Kind.STEP && entry.kind() != Language.Kind.MAKE) {
                continue;
            }
            String what = entry.key().substring(entry.key().indexOf(' ') + 1);
            Class<?> owner = Class.forName(what.substring(0, what.indexOf('#')));
            String name = what.substring(what.indexOf('#') + 1, what.indexOf('('));
            String params = what.substring(what.indexOf('(') + 1, what.length() - 1);
            List<String> found = new ArrayList<>();
            if (entry.kind() == Language.Kind.MAKE) {
                for (Constructor<?> c : owner.getConstructors()) {
                    found.add(signature(c.getParameterTypes()));
                }
            } else {
                for (Method m : owner.getMethods()) {
                    if (m.getName().equals(name)) {
                        found.add(signature(m.getParameterTypes()));
                    }
                }
            }
            boolean exists = params.equals("*") ? found.stream().anyMatch(s -> !s.contains("[]")) : found.contains(params);
            assertTrue(exists, entry.key() + " names no method of " + owner.getName() + ": it has " + name + found);
        }
    }

    /** Parameter types as the specification writes them: {@code String, int}, {@code Functions.Fn1, Object}. */
    private static String signature(Class<?>[] params) {
        return Arrays.stream(params).map(p -> {
            String name = p.getName();
            return p.isArray() ? p.getComponentType().getSimpleName() + "[]" : name.substring(name.lastIndexOf('.') + 1).replace('$', '.');
        }).collect(Collectors.joining(", "));
    }

    /** Every instruction of the JVM is admitted by one rule or by none: the ones the specification lists, and only those. */
    @Test
    void aJvmInstructionIsInTheLanguageOnlyWhenTheSpecificationListsIt() {
        Set<String> listed = LANGUAGE.entries().stream().filter(e -> e.kind() == Language.Kind.INSTRUCTION)
                .map(e -> e.key().substring("insn ".length())).collect(Collectors.toSet());
        int admitted = 0;
        for (int opcode = 0; opcode <= 201; opcode++) {
            Language.Entry entry = LANGUAGE.instruction(opcode);
            if (entry != null) {
                admitted++;
                assertTrue(listed.contains(Language.name(opcode)), Language.name(opcode));
            }
        }
        assertEquals(listed.size(), admitted);
        // a few the language leaves out, by name: arrays, fields that are set, floats, monitors, instanceof
        for (String out : List.of("NEWARRAY", "PUTFIELD", "PUTSTATIC", "FADD", "MONITORENTER", "INSTANCEOF", "RETURN", "ARRAYLENGTH")) {
            assertFalse(listed.contains(out), out);
        }
    }

    /** {@code docs/compiled-workflows-spec.md} is the specification: {@code ./gradlew :conductor-client:compiledLanguageDoc} writes it from spec.json. */
    @Test
    void theSpecificationsPageIsGeneratedFromIt() throws Exception {
        Path page = Path.of("..", "docs", "compiled-workflows-spec.md");
        assertEquals(Spec.get().markdown(), Files.readString(page),
                "docs/compiled-workflows-spec.md differs from spec.json: run ./gradlew :conductor-client:compiledLanguageDoc");
    }

    /**
     * The binding binds the whole specification: each construct is read by a rule of the binding,
     * or the binding says why it is not; and each rule is read as constructs of the specification
     * (the loader refuses one that names none, or one the specification does not have).
     */
    @Test
    void everyConstructOfTheSpecificationIsReadByTheBinding() {
        Set<String> read = new TreeSet<>();
        for (Language.Entry e : LANGUAGE.entries()) {
            assertFalse(e.rule().reads().isEmpty(), e.rule().id());
            read.addAll(e.rule().reads());
        }
        Set<String> unbound = new TreeSet<>(Spec.get().constructs());
        unbound.removeAll(read);
        assertEquals(LANGUAGE.unread().keySet(), unbound, "constructs of the specification the binding neither reads nor says why");
        for (String construct : LANGUAGE.unread().keySet()) {
            assertFalse(read.contains(construct), construct + " is read, and listed as not read");
        }
    }

    /** Without a construct of the specification, the code made of it is refused, and other code is not. */
    @Test
    void codeMadeOfAConstructTheSpecificationDoesNotHaveIsRefused() {
        WorkflowSpec divides = WorkflowSpec.of(Divides.class).get(0);
        Compiler.Compiled compiled = Compiler.compile(divides);
        assertTrue(compiled.reads.contains("op:int.div"), String.valueOf(compiled.reads));
        CompileRefusal refused = assertThrows(CompileRefusal.class, () -> Compiler.compile(divides, LANGUAGE.withoutConstruct("op:int.div")));
        assertTrue(refused.getMessage().contains("IDIV"), refused.getMessage());
        // the definition says which specification, and which of its constructs, it is made of
        Map<?, ?> meta = (Map<?, ?>) ((Map<?, ?>) compiled.definition.get("metadata")).get("compiled");
        assertEquals(Spec.get().version(), meta.get("spec"));
        assertEquals(List.copyOf(compiled.reads), meta.get("reads"));
        assertTrue(compiled.reads.containsAll(List.of("stmt:workflow", "op:int.div", "stmt:return")), String.valueOf(compiled.reads));
        // a construct the workflow is not made of changes nothing
        Compiler.compile(divides, LANGUAGE.withoutConstruct("step:llm"));
        assertThrows(IllegalArgumentException.class, () -> LANGUAGE.withoutConstruct("op:text.hash"));
    }

    public static class Divides {
        @Workflow(name = "lt_divides", compiled = true)
        public int run(@InputParam("a") int a, @InputParam("b") int b) {
            return a / b;
        }
    }

    /** {@code docs/compiled-workflows-java.md} is the specification: {@code ./gradlew :conductor-client:compiledLanguageDoc} writes it. */
    @Test
    void thePageInTheDocsIsTheSpecification() throws Exception {
        Path page = Path.of("..", "docs", "compiled-workflows-java.md");
        assertTrue(Files.exists(page), page.toAbsolutePath() + " is missing: run ./gradlew :conductor-client:compiledLanguageDoc");
        assertEquals(LANGUAGE.markdown(), Files.readString(page),
                "docs/compiled-workflows-java.md differs from language.json: run ./gradlew :conductor-client:compiledLanguageDoc");
    }
}
