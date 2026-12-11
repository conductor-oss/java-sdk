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
package compiled;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.Execution;
import org.junit.jupiter.api.parallel.ExecutionMode;
import org.junit.jupiter.api.parallel.Isolated;

import com.netflix.conductor.client.http.ConductorClientRequest;

import compiled.AdversarialFixtures.Level;
import compiled.AdversarialFixtures.Zone;
import servertest.LiveServer;
import tools.jackson.core.type.TypeReference;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Adversarial pairs: each fixture runs as a native workflow and as a compiled one with the same
 * input, and the two must end alike (same result, or same failure reason). Each test reports every
 * pair, then fails on the first that differs. The report is also written to
 * {@code build/adversarial-report.txt}.
 */
@Tag("fuzz") // each failing test is an open finding: run with :harness:compiledFuzz
@Isolated("the shared server is at capacity while the other suites register: this one runs on its own")
@Execution(ExecutionMode.CONCURRENT)
class AdversarialTest {

    private static final Duration WAIT = Duration.ofMinutes(1);
    private static final Path REPORT = Path.of("build/adversarial-report.txt");
    private static LiveServer.Hosted hosted;
    private static Conductor conductor;

    static final Class<?>[] WORKFLOWS = {
        AdversarialFixtures.NullOrEmpty.class, AdversarialFixtures.NullTernaryLength.class,
        AdversarialFixtures.GuardedDivision.class, AdversarialFixtures.TernaryDivision.class,
        AdversarialFixtures.Dollar.class, AdversarialFixtures.EscapedValue.class, AdversarialFixtures.ThrowPlaceholder.class,
        AdversarialFixtures.PlaceholderWorkflow.class, AdversarialFixtures.ConcatEquals.class,
        AdversarialFixtures.ValueOfLength.class, AdversarialFixtures.WidenToDouble.class,
        AdversarialFixtures.DoubleIntValue.class, AdversarialFixtures.InlineDouble.class, AdversarialFixtures.PhiDouble.class,
        AdversarialFixtures.NumberResult.class, AdversarialFixtures.EnumToString.class,
        AdversarialFixtures.EnumEqualsString.class, AdversarialFixtures.StringEqualsEnum.class,
        AdversarialFixtures.MixedEquals.class, AdversarialFixtures.CharSwitchOn.class, AdversarialFixtures.ListOfNull.class,
        AdversarialFixtures.MapInput.class, AdversarialFixtures.CastInput.class, AdversarialFixtures.MapNullReturn.class,
        AdversarialFixtures.BackslashKey.class, AdversarialFixtures.RefThrow.class,
        AdversarialFixtures.RecordAlias.class, AdversarialFixtures.RefWorkflow.class, AdversarialFixtures.MethodRefCall.class,
        AdversarialFixtures.OptionalMap.class, AdversarialFixtures.NestedNullCheck.class,
        AdversarialFixtures.NarrowingUnbox.class, AdversarialFixtures.EnumFailCase.class, AdversarialFixtures.Coverage.class,
        AdversarialFixtures.GlueThenLambda.class, AdversarialFixtures.LambdaSiteCount.class, AdversarialFixtures.VoidValidator.class,
        AdversarialFixtures.UnusedParse.class, AdversarialFixtures.LateThrow.class, AdversarialFixtures.StaticConfig.class,
        AdversarialFixtures.NullConcat.class, AdversarialFixtures.CustomExceptions.class, AdversarialFixtures.SealedSwitch.class,
        AdversarialFixtures.BoolArmsShow.class, AdversarialFixtures.BoolArmsNot.class, AdversarialFixtures.BoolArmsEqualsTrue.class,
        AdversarialFixtures.BoolTernaryShow.class, AdversarialFixtures.BoolEqualsTrue.class, AdversarialFixtures.BoolEqualsCondition.class,
        AdversarialFixtures.CharArmsShow.class, AdversarialFixtures.DoubleInRecord.class,
        AdversarialFixtures.DoubleCastInRecord.class, AdversarialFixtures.DoubleTernaryInRecord.class,
        AdversarialFixtures.BoolSelectShow.class, AdversarialFixtures.CharSelectShow.class,
        AdversarialFixtures.CharWidenShow.class, AdversarialFixtures.DoubleSelectInRecord.class,
    };

    /**
     * Compiled workflows the server refuses to register: not hosted (one refused definition stops a
     * host registering any of its workflows). Their native method is hosted on its own, below.
     */
    static final Class<?>[] REFUSED_BY_SERVER = {AdversarialFixtures.PlaceholderCompare.class, AdversarialFixtures.DottedTask.class};

    /** Workflows only compiled, to check the compiler refuses or compiles them, and never crashes. */
    static final Class<?>[] COMPILE_ONLY = {AdversarialFixtures.LongFieldIncrement.class, AdversarialFixtures.OptionalConstant.class,
        AdversarialFixtures.MultiArray.class, AdversarialFixtures.LongArrayIncrement.class, AdversarialFixtures.GlueThenSwitchOn.class,
        AdversarialFixtures.TernaryLambda.class};

    private static LiveServer.Hosted nativeOnly;

    /**
     * Fixtures the compiler refuses, by name, with why: a refusal is safe (the host does not start
     * with code it cannot run exactly), so they are not hosted and their pairs are not run.
     */
    static final Map<String, String> REFUSED = new java.util.concurrent.ConcurrentHashMap<>();

    @BeforeAll
    static void host() throws IOException {
        Files.deleteIfExists(REPORT);
        List<Class<?>> compiling = new ArrayList<>();
        for (Class<?> type : WORKFLOWS) {
            var spec = org.conductoross.conductor.sdk.internal.WorkflowSpec.of(type).stream()
                    .filter(x -> x.method.getName().equals("compiledRun")).findFirst().orElseThrow();
            try {
                org.conductoross.conductor.sdk.internal.compiled.Compiler.compile(spec);
                compiling.add(type);
            } catch (org.conductoross.conductor.sdk.internal.compiled.CompileRefusal r) {
                REFUSED.put(type.getSimpleName(), String.valueOf(r.refusals().get(0)));
            }
        }
        Class<?>[] hostedTypes = compiling.toArray(Class<?>[]::new);
        hosted = LiveServer.get().conductor();
        conductor = hosted.conductor();
        conductor.workflows(hostedTypes)
                .settings(key -> key.endsWith(".threadCount") ? "4" : System.getProperty(key))
                .tasks(new AdversarialFixtures.Tasks())
                .start();
        hosted.awaitDefinitions(hostedTypes);
        // the application fills its configuration once the host has started
        AdversarialFixtures.StaticConfig.FLAGS.put("mode", "fast");
        // the workflows whose compiled definition the server refuses, hosted with compiling off: both
        // methods then run natively, which shows the code itself runs
        nativeOnly = LiveServer.get().conductor();
        nativeOnly.conductor().workflows(REFUSED_BY_SERVER)
                .settings(key -> key.endsWith(".compiled") ? "false" : key.endsWith(".threadCount") ? "4" : System.getProperty(key))
                .tasks(new AdversarialFixtures.Tasks(), new AdversarialFixtures.DotTasks())
                .start();
        nativeOnly.awaitDefinitions(REFUSED_BY_SERVER);
    }

    @AfterAll
    static void stop() {
        if (nativeOnly != null) {
            nativeOnly.close();
        }
        if (hosted != null) {
            hosted.close();
        }
    }

    private static void report(String text) {
        System.out.print(text);
        try {
            Files.writeString(REPORT, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            // also on stdout
        }
    }

    /** The compiled definition of a fixture, registered as the host would register it: the server's answer. */
    private static String register(Class<?> type) {
        var spec = org.conductoross.conductor.sdk.internal.WorkflowSpec.of(type).stream()
                .filter(s -> s.method.getName().equals("compiledRun")).findFirst().orElseThrow();
        Map<String, Object> def = new LinkedHashMap<>(org.conductoross.conductor.sdk.internal.compiled.Compiler.compile(spec).definition);
        def.put("name", def.get("name") + "_probe");
        try {
            hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.PUT)
                    .path("/metadata/workflow").body(List.of(def)).build());
            return "registered";
        } catch (com.netflix.conductor.client.exception.ConductorClientException e) {
            return "refused: " + e.getMessage() + " " + e.getValidationErrors();
        }
    }

    /** The native run of a fixture whose compiled definition the server refuses, and the server's answer to it. */
    private static void refusedPair(String name, Class<?> type, WorkflowHandle<?> nativeRun, String input) {
        String n = outcome(nativeRun);
        String c = register(type);
        report("REG  " + name + " input " + input + "\n  native (both methods hosted natively): " + n
                + "\n  compiled definition: " + c + "\n");
        assertEquals("registered", c);
    }

    /** How a run ended: its result, or its failure. */
    private static String outcome(WorkflowHandle<?> run) {
        try {
            return "result " + run.result(WAIT);
        } catch (RuntimeException e) {
            return "failed " + e.getMessage();
        }
    }

    /** Starts a workflow by name with any input, as another client or the UI would. */
    private static String startRaw(String name, Map<String, Object> input) {
        return hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.POST)
                .path("/workflow/" + name).body(input).build(), new TypeReference<String>() {}).getData();
    }

    /** The tasks an execution ran, with their input, by task name. */
    @SuppressWarnings("unchecked")
    static List<String> ranTasks(String workflowId) {
        Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                .path("/workflow/" + workflowId).addQueryParam("includeTasks", "true").build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        List<Map<String, Object>> tasks = (List<Map<String, Object>>) wf.get("tasks");
        return tasks.stream().filter(t -> String.valueOf(t.get("taskDefName")).startsWith("adv")
                && !String.valueOf(t.get("taskDefName")).contains(".glue."))
                .map(t -> t.get("taskDefName") + new java.util.TreeMap<>((Map<String, Object>) t.get("inputData")).toString())
                .toList();
    }

    /** Runs started in pairs, native and compiled, all before any is awaited; then compared. */
    private static final class Pairs {
        final String name;
        final List<String> inputs = new ArrayList<>();
        final List<WorkflowHandle<?>[]> runs = new ArrayList<>();

        Pairs(String name) {
            this.name = name;
        }

        void same(String input, Supplier<WorkflowHandle<?>> nativeRun, Supplier<WorkflowHandle<?>> compiledRun) {
            if (REFUSED.containsKey(name)) {
                return;
            }
            inputs.add(input);
            runs.add(new WorkflowHandle<?>[] {nativeRun.get(), compiledRun.get()});
        }

        void check() {
            if (REFUSED.containsKey(name)) {
                report("REFUSED " + name + ": " + REFUSED.get(name) + "\n");
                return;
            }
            List<String> report = new ArrayList<>();
            String firstDiff = null;
            for (int i = 0; i < runs.size(); i++) {
                WorkflowHandle<?>[] pair = runs.get(i);
                String n = outcome(pair[0]);
                String c = outcome(pair[1]);
                // the same ending, and the same tasks run with the same input
                List<String> nt = ranTasks(pair[0].workflowId());
                List<String> ct = ranTasks(pair[1].workflowId());
                boolean same = n.equals(c) && nt.equals(ct);
                String line = (same ? "SAME " : "DIFF ") + name + " input " + inputs.get(i) + "\n  native:   " + n
                        + "\n  compiled: " + c;
                if (!same) {
                    line += "\n  native tasks:   " + nt + " (" + pair[0].workflowId() + ")"
                            + "\n  compiled tasks: " + ct + " (" + pair[1].workflowId() + ")";
                    if (firstDiff == null) {
                        firstDiff = line;
                    }
                }
                report.add(line);
            }
            String text = String.join("\n", report) + "\n";
            System.out.print(text);
            try {
                Files.writeString(REPORT, text, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            } catch (IOException e) {
                // the report is also on stdout
            }
            assertEquals(null, firstDiff, text);
        }
    }

    private static Map<String, Object> map(Object... kv) {
        Map<String, Object> m = new LinkedHashMap<>();
        for (int i = 0; i < kv.length; i += 2) {
            m.put((String) kv[i], kv[i + 1]);
        }
        return m;
    }

    // ------------------------------------------------------------------ null checks that short-circuit

    @Test
    void nullOrEmpty() {
        Pairs p = new Pairs("NullOrEmpty");
        for (String s : new String[] {null, "", "x"}) {
            p.same(String.valueOf(s), () -> conductor.start(AdversarialFixtures.NullOrEmpty::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.NullOrEmpty::compiledRun, s));
        }
        p.check();
    }

    @Test
    void nullTernaryLength() {
        Pairs p = new Pairs("NullTernaryLength");
        for (String s : new String[] {null, "abc"}) {
            p.same(String.valueOf(s), () -> conductor.start(AdversarialFixtures.NullTernaryLength::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.NullTernaryLength::compiledRun, s));
        }
        p.check();
    }

    @Test
    void guardedDivision() {
        Pairs p = new Pairs("GuardedDivision");
        for (int[] in : new int[][] {{5, 0}, {5, 2}, {1, 2}}) {
            p.same(in[0] + "," + in[1], () -> conductor.start(AdversarialFixtures.GuardedDivision::nativeRun, in[0], in[1]),
                    () -> conductor.start(AdversarialFixtures.GuardedDivision::compiledRun, in[0], in[1]));
        }
        p.check();
    }

    @Test
    void ternaryDivision() {
        Pairs p = new Pairs("TernaryDivision");
        for (Object[] in : List.of(new Object[] {false, 1, 0}, new Object[] {true, 4, 2}, new Object[] {true, 1, 0})) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.TernaryDivision::nativeRun, (Boolean) in[0], (Integer) in[1], (Integer) in[2]),
                    () -> conductor.start(AdversarialFixtures.TernaryDivision::compiledRun, (Boolean) in[0], (Integer) in[1], (Integer) in[2]));
        }
        p.check();
    }

    // ------------------------------------------------------------------ $ and ${ in text

    @Test
    void dollar() {
        Pairs p = new Pairs("Dollar");
        p.same("42, ana", () -> conductor.start(AdversarialFixtures.Dollar::nativeRun, 42, "ana"),
                () -> conductor.start(AdversarialFixtures.Dollar::compiledRun, 42, "ana"));
        p.check();
    }

    @Test
    void escapedValue() {
        Pairs p = new Pairs("EscapedValue");
        for (String s : new String[] {"cost $${x}", "a ${b} c"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.EscapedValue::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.EscapedValue::compiledRun, s));
        }
        p.check();
    }

    @Test
    void throwPlaceholder() {
        Pairs p = new Pairs("ThrowPlaceholder");
        for (int n : new int[] {2, 0}) {
            p.same(String.valueOf(n), () -> conductor.start(AdversarialFixtures.ThrowPlaceholder::nativeRun, n),
                    () -> conductor.start(AdversarialFixtures.ThrowPlaceholder::compiledRun, n));
        }
        p.check();
    }

    @Test
    void placeholderWorkflow() {
        Pairs p = new Pairs("PlaceholderWorkflow");
        for (String s : new String[] {"hello", "${workflow.input.text}"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.PlaceholderWorkflow::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.PlaceholderWorkflow::compiledRun, s));
        }
        p.check();
    }

    /**
     * Not hosted with the others: its compiled definition binds the constant {@code "${user}"}
     * unescaped, and the server refuses the definition. A host with it registers none of its
     * workflows (the registration is one batch, retried forever).
     */
    @Test
    void placeholderCompareRegisters() {
        refusedPair("PlaceholderCompare", AdversarialFixtures.PlaceholderCompare.class,
                nativeOnly.conductor().start(AdversarialFixtures.PlaceholderCompare::nativeRun, "hi"), "hi");
    }

    @Test
    void dottedTaskRegisters() {
        refusedPair("DottedTask", AdversarialFixtures.DottedTask.class,
                nativeOnly.conductor().start(AdversarialFixtures.DottedTask::nativeRun, "a"), "a");
    }

    /** The compiler compiles or refuses; it never throws anything else. */
    @Test
    void compilerDoesNotCrash() {
        List<String> crashes = new ArrayList<>();
        for (Class<?> type : COMPILE_ONLY) {
            for (var spec : org.conductoross.conductor.sdk.internal.WorkflowSpec.of(type)) {
                String outcome;
                try {
                    org.conductoross.conductor.sdk.internal.compiled.Compiler.compile(spec);
                    outcome = "compiled";
                } catch (org.conductoross.conductor.sdk.internal.compiled.CompileRefusal r) {
                    outcome = "refused " + r.refusals();
                } catch (RuntimeException e) {
                    outcome = "CRASHED " + e;
                    crashes.add(type.getSimpleName() + ": " + e);
                }
                report("COMPILE " + type.getSimpleName() + "\n  " + outcome + "\n");
            }
        }
        assertEquals(List.of(), crashes);
    }

    // ------------------------------------------------------------------ numbers written as text

    @Test
    void concatEquals() {
        Pairs p = new Pairs("ConcatEquals");
        for (int n : new int[] {5, 6}) {
            p.same(String.valueOf(n), () -> conductor.start(AdversarialFixtures.ConcatEquals::nativeRun, n),
                    () -> conductor.start(AdversarialFixtures.ConcatEquals::compiledRun, n));
        }
        p.check();
    }

    @Test
    void valueOfLength() {
        Pairs p = new Pairs("ValueOfLength");
        for (int n : new int[] {5, 500}) {
            p.same(String.valueOf(n), () -> conductor.start(AdversarialFixtures.ValueOfLength::nativeRun, n),
                    () -> conductor.start(AdversarialFixtures.ValueOfLength::compiledRun, n));
        }
        p.check();
    }

    @Test
    void widenToDouble() {
        Pairs p = new Pairs("WidenToDouble");
        p.same("5", () -> conductor.start(AdversarialFixtures.WidenToDouble::nativeRun, 5),
                () -> conductor.start(AdversarialFixtures.WidenToDouble::compiledRun, 5));
        p.check();
    }

    @Test
    void doubleIntValue() {
        Pairs p = new Pairs("DoubleIntValue");
        for (double d : new double[] {2.5, 3.0}) {
            p.same(String.valueOf(d), () -> conductor.start(AdversarialFixtures.DoubleIntValue::nativeRun, d),
                    () -> conductor.start(AdversarialFixtures.DoubleIntValue::compiledRun, d));
        }
        p.check();
    }

    @Test
    void inlineDouble() {
        Pairs p = new Pairs("InlineDouble");
        p.same("1.5", () -> conductor.start(AdversarialFixtures.InlineDouble::nativeRun, 1.5),
                () -> conductor.start(AdversarialFixtures.InlineDouble::compiledRun, 1.5));
        p.check();
    }

    @Test
    void phiDouble() {
        Pairs p = new Pairs("PhiDouble");
        for (boolean flag : new boolean[] {true, false}) {
            p.same(flag + ", 1.5", () -> conductor.start(AdversarialFixtures.PhiDouble::nativeRun, flag, 1.5),
                    () -> conductor.start(AdversarialFixtures.PhiDouble::compiledRun, flag, 1.5));
        }
        p.check();
    }

    @Test
    void numberResult() {
        Pairs p = new Pairs("NumberResult");
        p.same("1.5", () -> conductor.start(AdversarialFixtures.NumberResult::nativeRun, 1.5),
                () -> conductor.start(AdversarialFixtures.NumberResult::compiledRun, 1.5));
        p.check();
    }

    // ------------------------------------------------------------------ enums and equality

    @Test
    void enumToString() {
        Pairs p = new Pairs("EnumToString");
        p.same("HIGH", () -> conductor.start(AdversarialFixtures.EnumToString::nativeRun, Level.HIGH),
                () -> conductor.start(AdversarialFixtures.EnumToString::compiledRun, Level.HIGH));
        p.check();
    }

    @Test
    void enumEqualsString() {
        Pairs p = new Pairs("EnumEqualsString");
        for (Zone z : Zone.values()) {
            p.same(z.name(), () -> conductor.start(AdversarialFixtures.EnumEqualsString::nativeRun, z),
                    () -> conductor.start(AdversarialFixtures.EnumEqualsString::compiledRun, z));
        }
        p.check();
    }

    @Test
    void stringEqualsEnum() {
        Pairs p = new Pairs("StringEqualsEnum");
        p.same("EU", () -> conductor.start(AdversarialFixtures.StringEqualsEnum::nativeRun, Zone.EU),
                () -> conductor.start(AdversarialFixtures.StringEqualsEnum::compiledRun, Zone.EU));
        p.check();
    }

    @Test
    void mixedEquals() {
        Pairs p = new Pairs("MixedEquals");
        p.same("2", () -> conductor.start(AdversarialFixtures.MixedEquals::nativeRun, 2),
                () -> conductor.start(AdversarialFixtures.MixedEquals::compiledRun, 2));
        p.check();
    }

    @Test
    void charSwitchOn() {
        Pairs p = new Pairs("CharSwitchOn");
        for (char c : new char[] {'A', 'B'}) {
            p.same(String.valueOf(c), () -> conductor.start(AdversarialFixtures.CharSwitchOn::nativeRun, c),
                    () -> conductor.start(AdversarialFixtures.CharSwitchOn::compiledRun, c));
        }
        p.check();
    }

    // ------------------------------------------------------------------ collections and untyped input

    @Test
    void listOfNull() {
        Pairs p = new Pairs("ListOfNull");
        for (String s : new String[] {null, "b"}) {
            p.same(String.valueOf(s), () -> conductor.start(AdversarialFixtures.ListOfNull::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.ListOfNull::compiledRun, s));
        }
        p.check();
    }

    @Test
    void mapInput() {
        Pairs p = new Pairs("MapInput");
        for (Map<String, Object> in : List.of(map("a", 1.5), map("a", 3))) {
            p.same(in.toString(), () -> conductor.attach(AdversarialFixtures.MapInput::nativeRun, startRaw("adv_map_input_native", in)),
                    () -> conductor.attach(AdversarialFixtures.MapInput::compiledRun, startRaw("adv_map_input", in)));
        }
        p.check();
    }

    @Test
    void castInput() {
        Pairs p = new Pairs("CastInput");
        for (Map<String, Object> in : List.of(map("name", 42), map("name", "ana"))) {
            p.same(in.toString(), () -> conductor.attach(AdversarialFixtures.CastInput::nativeRun, startRaw("adv_cast_input_native", in)),
                    () -> conductor.attach(AdversarialFixtures.CastInput::compiledRun, startRaw("adv_cast_input", in)));
        }
        p.check();
    }

    @Test
    void mapNullReturn() {
        Pairs p = new Pairs("MapNullReturn");
        p.same("ana", () -> conductor.start(AdversarialFixtures.MapNullReturn::nativeRun, "ana"),
                () -> conductor.start(AdversarialFixtures.MapNullReturn::compiledRun, "ana"));
        p.check();
    }

    @Test
    void backslashKey() {
        Pairs p = new Pairs("BackslashKey");
        Map<String, Object> in = map("a\\b", "x", "it's", "y");
        p.same(in.toString(), () -> conductor.attach(AdversarialFixtures.BackslashKey::nativeRun, startRaw("adv_backslash_key_native", in)),
                () -> conductor.attach(AdversarialFixtures.BackslashKey::compiledRun, startRaw("adv_backslash_key", in)));
        p.check();
    }

    // ------------------------------------------------------------------ batch 2

    @Test
    void recordAlias() {
        Pairs p = new Pairs("RecordAlias");
        p.same("x", () -> conductor.start(AdversarialFixtures.RecordAlias::nativeRun, "x"),
                () -> conductor.start(AdversarialFixtures.RecordAlias::compiledRun, "x"));
        p.check();
    }

    @Test
    void refWorkflow() {
        Pairs p = new Pairs("RefWorkflow");
        for (String s : new String[] {"see [code]", "nothing"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.RefWorkflow::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.RefWorkflow::compiledRun, s));
        }
        p.check();
    }

    @Test
    void methodRefCall() {
        Pairs p = new Pairs("MethodRefCall");
        p.same("ana", () -> conductor.start(AdversarialFixtures.MethodRefCall::nativeRun, "ana"),
                () -> conductor.start(AdversarialFixtures.MethodRefCall::compiledRun, "ana"));
        p.check();
    }

    @Test
    void optionalMap() {
        Pairs p = new Pairs("OptionalMap");
        for (String s : new String[] {"ana", null}) {
            p.same(String.valueOf(s), () -> conductor.start(AdversarialFixtures.OptionalMap::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.OptionalMap::compiledRun, s));
        }
        p.check();
    }

    @Test
    void nestedNullCheck() {
        Pairs p = new Pairs("NestedNullCheck");
        for (AdversarialFixtures.Holder h : List.of(new AdversarialFixtures.Holder("h1", null),
                new AdversarialFixtures.Holder("h2", new AdversarialFixtures.Person("Ana", "gold")),
                new AdversarialFixtures.Holder("h3", new AdversarialFixtures.Person("Bo", "basic")))) {
            p.same(h.toString(), () -> conductor.start(AdversarialFixtures.NestedNullCheck::nativeRun, h),
                    () -> conductor.start(AdversarialFixtures.NestedNullCheck::compiledRun, h));
        }
        p.check();
    }

    @Test
    void narrowingUnbox() {
        Pairs p = new Pairs("NarrowingUnbox");
        for (Integer n : new Integer[] {300, 5}) {
            p.same(String.valueOf(n), () -> conductor.start(AdversarialFixtures.NarrowingUnbox::nativeRun, n),
                    () -> conductor.start(AdversarialFixtures.NarrowingUnbox::compiledRun, n));
        }
        p.check();
    }

    @Test
    void enumFailCase() {
        Pairs p = new Pairs("EnumFailCase");
        for (AdversarialFixtures.Outcome o : AdversarialFixtures.Outcome.values()) {
            p.same(o.name(), () -> conductor.start(AdversarialFixtures.EnumFailCase::nativeRun, o),
                    () -> conductor.start(AdversarialFixtures.EnumFailCase::compiledRun, o));
        }
        p.check();
    }

    /** Expected to match: Integer caching, try/catch, a helper, a lambda called twice, chars, longs, exceptions in conditions. */
    @Test
    void coverage() {
        Pairs p = new Pairs("Coverage");
        for (Object[] in : List.of(new Object[] {"7", 2, 'x', 9007199254740993L}, new Object[] {"ab", -1, 'a', 1L},
                new Object[] {"2", 1000, 'b', -5L}, new Object[] {"12345", 0, 'x', 0L})) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.Coverage::nativeRun, (String) in[0], (Integer) in[1], (Character) in[2], (Long) in[3]),
                    () -> conductor.start(AdversarialFixtures.Coverage::compiledRun, (String) in[0], (Integer) in[1], (Character) in[2], (Long) in[3]));
        }
        p.check();
    }

    // ------------------------------------------------------------------ batch 3

    @Test
    void glueThenLambda() {
        Pairs p = new Pairs("GlueThenLambda");
        for (String s : new String[] {"see [code]", "nothing"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.GlueThenLambda::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.GlueThenLambda::compiledRun, s));
        }
        p.check();
    }

    @Test
    void lambdaSiteCount() {
        Pairs p = new Pairs("LambdaSiteCount");
        for (boolean flag : new boolean[] {false, true}) {
            p.same(flag + ", see [code]", () -> conductor.start(AdversarialFixtures.LambdaSiteCount::nativeRun, flag, "see [code]"),
                    () -> conductor.start(AdversarialFixtures.LambdaSiteCount::compiledRun, flag, "see [code]"));
        }
        p.check();
    }

    @Test
    void voidValidator() {
        Pairs p = new Pairs("VoidValidator");
        for (int n : new int[] {0, 3}) {
            p.same(String.valueOf(n), () -> conductor.start(AdversarialFixtures.VoidValidator::nativeRun, n),
                    () -> conductor.start(AdversarialFixtures.VoidValidator::compiledRun, n));
        }
        p.check();
    }

    @Test
    void unusedParse() {
        Pairs p = new Pairs("UnusedParse");
        for (String s : new String[] {"x", "12"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.UnusedParse::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.UnusedParse::compiledRun, s));
        }
        p.check();
    }

    @Test
    void lateThrow() {
        Pairs p = new Pairs("LateThrow");
        for (String s : new String[] {"x", "12"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.LateThrow::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.LateThrow::compiledRun, s));
        }
        p.check();
    }

    @Test
    void staticConfig() {
        Pairs p = new Pairs("StaticConfig (mode=fast set after the host started)");
        p.same("x", () -> conductor.start(AdversarialFixtures.StaticConfig::nativeRun, "x"),
                () -> conductor.start(AdversarialFixtures.StaticConfig::compiledRun, "x"));
        p.check();
    }

    // ------------------------------------------------------------------ batch 4

    @Test
    void nullConcat() {
        Pairs p = new Pairs("NullConcat");
        for (String s : new String[] {null, "ana"}) {
            p.same(String.valueOf(s), () -> conductor.start(AdversarialFixtures.NullConcat::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.NullConcat::compiledRun, s));
        }
        p.check();
    }

    /** How an execution started by name ended, as the server records it: status, output, reason. */
    @SuppressWarnings("unchecked")
    private static String rawOutcome(String workflowId) {
        long deadline = System.nanoTime() + WAIT.toNanos();
        while (true) {
            Map<String, Object> wf = hosted.client().execute(ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET)
                    .path("/workflow/" + workflowId).addQueryParam("includeTasks", "false").build(),
                    new TypeReference<Map<String, Object>>() {}).getData();
            String status = String.valueOf(wf.get("status"));
            if (!status.equals("RUNNING") && !status.equals("PAUSED") || System.nanoTime() > deadline) {
                // a completed run's reason is not compared: a compiled return from inside an arm is a
                // TERMINATE, whose run the server gives the reason "Workflow is COMPLETED by TERMINATE task"
                return status + " output=" + new java.util.TreeMap<>((Map<String, Object>) wf.getOrDefault("output", Map.of()))
                        + (status.equals("COMPLETED") ? "" : " reason=" + wf.get("reasonForIncompletion"));
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return "interrupted";
            }
        }
    }

    /** Expected to match. Started by name: a method that throws a checked exception has no method reference to start it by. */
    @Test
    void customExceptions() {
        List<String> report = new ArrayList<>();
        String firstDiff = null;
        for (int n : new int[] {0, 1, 2}) {
            String nid = startRaw("adv_custom_exceptions_native", map("n", n));
            String cid = startRaw("adv_custom_exceptions", map("n", n));
            String no = rawOutcome(nid);
            String co = rawOutcome(cid);
            List<String> nt = ranTasks(nid);
            List<String> ct = ranTasks(cid);
            boolean same = no.equals(co) && nt.equals(ct);
            String line = (same ? "SAME " : "DIFF ") + "CustomExceptions input " + n + "\n  native:   " + no + "\n  compiled: " + co;
            if (!same) {
                line += "\n  native tasks:   " + nt + "\n  compiled tasks: " + ct;
                firstDiff = firstDiff == null ? line : firstDiff;
            }
            report.add(line);
        }
        report(String.join("\n", report) + "\n");
        assertEquals(null, firstDiff);
    }

    @Test
    void sealedSwitch() {
        Pairs p = new Pairs("SealedSwitch");
        for (Object[] in : List.of(new Object[] {"circle", 3}, new Object[] {"square", 4}, new Object[] {null, 1})) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.SealedSwitch::nativeRun, (String) in[0], (Integer) in[1]),
                    () -> conductor.start(AdversarialFixtures.SealedSwitch::compiledRun, (String) in[0], (Integer) in[1]));
        }
        p.check();
    }

    // ------------------------------------------------------------------ names the compiler uses too

    @Test
    void refThrow() {
        Pairs p = new Pairs("RefThrow");
        for (String s : new String[] {"see [code]", "nothing"}) {
            p.same(s, () -> conductor.start(AdversarialFixtures.RefThrow::nativeRun, s),
                    () -> conductor.start(AdversarialFixtures.RefThrow::compiledRun, s));
        }
        p.check();
    }

    /** Each arm, and the task's answer both ways: true ("ab"), false ("abc") and false for a null. */
    private static final List<Object[]> BOOL_INPUTS = List.of(new Object[] {5, "abc"}, new Object[] {1, "ab"},
            new Object[] {1, "abc"}, new Object[] {0, null}, new Object[] {3, "ab"});

    // ------------------------------------------------------------------ a boolean the JVM holds as 1 or 0

    @Test
    void boolArmsShow() {
        Pairs p = new Pairs("BoolArmsShow");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolArmsShow::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolArmsShow::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void boolArmsNot() {
        Pairs p = new Pairs("BoolArmsNot");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolArmsNot::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolArmsNot::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void boolArmsEqualsTrue() {
        Pairs p = new Pairs("BoolArmsEqualsTrue");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolArmsEqualsTrue::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolArmsEqualsTrue::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void boolTernaryShow() {
        Pairs p = new Pairs("BoolTernaryShow");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolTernaryShow::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolTernaryShow::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void boolEqualsTrue() {
        Pairs p = new Pairs("BoolEqualsTrue");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolEqualsTrue::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolEqualsTrue::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void boolEqualsCondition() {
        Pairs p = new Pairs("BoolEqualsCondition");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolEqualsCondition::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolEqualsCondition::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void charArmsShow() {
        Pairs p = new Pairs("CharArmsShow");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.CharArmsShow::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.CharArmsShow::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void doubleInRecord() {
        Pairs p = new Pairs("DoubleInRecord");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.DoubleInRecord::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.DoubleInRecord::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void doubleCastInRecord() {
        Pairs p = new Pairs("DoubleCastInRecord");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.DoubleCastInRecord::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.DoubleCastInRecord::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void doubleTernaryInRecord() {
        Pairs p = new Pairs("DoubleTernaryInRecord");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.DoubleTernaryInRecord::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.DoubleTernaryInRecord::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void boolSelectShow() {
        Pairs p = new Pairs("BoolSelectShow");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.BoolSelectShow::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.BoolSelectShow::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void charSelectShow() {
        Pairs p = new Pairs("CharSelectShow");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.CharSelectShow::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.CharSelectShow::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void charWidenShow() {
        Pairs p = new Pairs("CharWidenShow");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.CharWidenShow::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.CharWidenShow::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }

    @Test
    void doubleSelectInRecord() {
        Pairs p = new Pairs("DoubleSelectInRecord");
        for (Object[] in : BOOL_INPUTS) {
            p.same(java.util.Arrays.toString(in),
                    () -> conductor.start(AdversarialFixtures.DoubleSelectInRecord::nativeRun, (Integer) in[0], (String) in[1]),
                    () -> conductor.start(AdversarialFixtures.DoubleSelectInRecord::compiledRun, (Integer) in[0], (String) in[1]));
        }
        p.check();
    }
}
