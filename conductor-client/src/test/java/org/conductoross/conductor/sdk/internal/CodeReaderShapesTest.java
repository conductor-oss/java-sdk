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

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.Workflow;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.human;
import static org.conductoross.conductor.sdk.Conductor.startWorkflow;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shapes of workflow code the reading once got wrong. Lines are found by the marks at their ends,
 * as the running code reports them.
 */
@SuppressWarnings("unchecked")
class CodeReaderShapesTest {

    static final Tasks TASKS = Conductor.stub(Tasks.class);

    public record Parcel(ReadFixtures.Tier tier, ReadFixtures.Region region, boolean fragile) {}

    public static class Tasks {
        @WorkerTask("cr_ship")
        public String ship(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("cr_wrap")
        public String wrap(@InputParam("x") String x) {
            return x;
        }

        @WorkerTask("cr_done")
        public String done(@InputParam("x") String x) {
            return x;
        }
    }

    public static class Sub {
        @Workflow(name = "cr_sub_careful")
        public String careful(String x) {
            return x;
        }

        @Workflow(name = "cr_sub_quick")
        public String quick(String x) {
            return x;
        }
    }

    public static class Flows {
        @Workflow(name = "cr_two_enums")
        public String twoEnums(Parcel p) {
            switch (p.tier()) {
                case GOLD -> TASKS.ship("gold");
                case SILVER -> TASKS.wrap("silver");
            }
            switch (p.region()) {
                case EU -> TASKS.ship("eu");
                case US -> TASKS.wrap("us");
                default -> TASKS.done("elsewhere");
            }
            return "done";
        }

        @Workflow(name = "cr_nondeterministic_lambdas")
        public String nondeterministicLambdas(List<String> items) {
            fanOut(items, item -> {
                pause();
                return TASKS.ship(item + UUID.randomUUID()); // RAW_FANOUT
            });
            awaitCondition(() -> Instant.now().getEpochSecond() > 0, Duration.ofMinutes(1)); // RAW_AWAIT
            return "done";
        }

        private static void pause() {
            try {
                Thread.sleep(1); // SLEEP_FANOUT
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }

        @Workflow(name = "cr_start_by_name")
        public String startByName(String x) {
            startWorkflow("cr_billing", 3, Map.of("x", x));
            return "done";
        }

        @Workflow(name = "cr_keys")
        public String keys(String x) {
            switchOn("k", x)
                    .when('A', () -> TASKS.ship("char"))
                    .when(1L, () -> TASKS.ship("long"))
                    .when(1.0f, () -> TASKS.ship("float"))
                    .when(0.0, () -> TASKS.ship("double"))
                    .when(ReadFixtures.LIMIT, () -> TASKS.ship("boxed field"))
                    .when(ReadFixtures.DEFAULT_TIER, () -> TASKS.ship("enum field"))
                    .when(ReadFixtures.Tier.GOLD, () -> TASKS.ship("enum"))
                    .run();
            return "done";
        }

        @Workflow(name = "cr_human_chain")
        public String humanChain(String x) {
            return human("cr_ok")
                    .await(String.class, Duration.ofHours(1)) // HUMAN_AWAIT
                    .orElse("none");
        }

        @Workflow(name = "cr_if_then_chain")
        public String ifThenChain(Parcel p) {
            TASKS.ship("validate"); // CHAIN_FIRST
            if (p.fragile()) {
                TASKS.wrap("fragile");
            }
            switchOn("region", p.region())
                    .when(ReadFixtures.Region.EU, () -> TASKS.ship("eu"))
                    .otherwise(() -> TASKS.done("other"))
                    .run(); // CHAIN_RUN
            return "done";
        }

        @Workflow(name = "cr_join_after_if")
        public String joinAfterIf(Parcel p) throws Exception {
            Future<String> f = Conductor.async(() -> TASKS.ship("lane")); // JOIN_ASYNC
            if (p.fragile()) {
                TASKS.wrap("fragile");
            }
            Conductor.join(f); // JOIN_JOIN
            String r = f.get(); // JOIN_GET
            Future<String> local = Conductor.async(() -> "computed here"); // ASYNC_LOCAL
            return TASKS.done(r + local.resultNow()); // AFTER_LOCAL
        }

        @Workflow(name = "cr_child_by_variable")
        public String childByVariable(Parcel p) {
            Functions.Fn1<Sub, String, String> sub = p.fragile() ? Sub::careful : Sub::quick;
            String r = child(sub, "x"); // CHILD_CALL
            startWorkflow(sub, "y"); // START_CALL
            return TASKS.done(r); // CHILD_NEXT
        }

        @Workflow(name = "cr_compensate")
        public String compensate(Parcel p) {
            try {
                TASKS.ship("charge"); // CATCH_CHARGE
            } catch (TaskFailure e) {
                if (p.fragile()) {
                    TASKS.wrap("retry later");
                }
                TASKS.done("release"); // CATCH_RELEASE
            }
            return "done";
        }

        @Workflow(name = "cr_fork_then_loop")
        public String forkThenLoop(List<String> items) {
            Conductor.async(() -> TASKS.ship("lane"));
            for (String item : items) {
                TASKS.done(item);
            }
            return "done";
        }

        @Workflow(name = "cr_forks_in_loop")
        public String forksInLoop(List<String> items) {
            for (String item : items) {
                Conductor.async(() -> TASKS.ship(item));
            }
            Conductor.join();
            return "done";
        }
    }

    // ------------------------------------------------------------------ helpers

    private static int line(String mark) {
        try {
            List<String> source = Files.readAllLines(
                    Path.of("src/test/java/org/conductoross/conductor/sdk/internal/CodeReaderShapesTest.java"));
            for (int i = 0; i < source.size(); i++) {
                if (source.get(i).trim().endsWith("// " + mark)) {
                    return i + 1;
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError(mark);
    }

    private static Method method(String name) {
        for (Method m : Flows.class.getMethods()) {
            if (m.getName().equals(name)) {
                return m;
            }
        }
        throw new AssertionError(name);
    }

    private static List<Map<String, Object>> discover(String name) {
        return Replayer.discover(WorkflowSpec.forMethod(method(name)));
    }

    private static CodeReader.Paths paths(String name) {
        Method m = method(name);
        return CodeReader.shape(Flows.class, m.getName(), Type.getMethodDescriptor(m)).paths();
    }

    /** The ifs and switches passed between two calls, as {@code name=arm}. */
    private static List<String> passed(String name, String from, String to) {
        return paths(name).passed(line(from), line(to)).stream()
                .map(p -> p.branch().name() + "=" + p.arm().key())
                .toList();
    }

    private static List<String> refs(List<Map<String, Object>> entries) {
        return entries.stream().map(e -> String.valueOf(e.get("taskReferenceName"))).toList();
    }

    private static Map<String, Object> metadata(Map<String, Object> entry) {
        return (Map<String, Object>) entry.get("metadata");
    }

    private static List<String> caseKeys(Map<String, Object> sw) {
        return new ArrayList<>(((Map<String, Object>) sw.get("decisionCases")).keySet());
    }

    // ------------------------------------------------------------------ labels and values

    @Test
    void switchesOverTwoEnumsOfAnotherFileAreEachLabelledByTheirOwnConstants() {
        List<Map<String, Object>> entries = discover("twoEnums");
        assertEquals(List.of("switch_tier", "switch_region"), refs(entries));
        assertEquals(List.of("GOLD", "SILVER"), caseKeys(entries.get(0)));
        assertEquals(List.of("EU", "US"), caseKeys(entries.get(1)));
    }

    @Test
    void switchOnCaseKeysAreTheValuesTheRunningCodeKeysThemBy() {
        List<String> runtime = Stream.of('A', 1L, 1.0f, 0.0, ReadFixtures.LIMIT, ReadFixtures.DEFAULT_TIER, ReadFixtures.Tier.GOLD)
                .map(k -> String.valueOf(Json.plain(k)))
                .toList();
        assertEquals(runtime, caseKeys(discover("keys").get(0)));
    }

    @Test
    void aWorkflowStartedByNameIsDrawnWithTheVersionGiven() {
        Map<String, Object> input = (Map<String, Object>) discover("startByName").get(0).get("inputParameters");
        assertEquals(3, ((Map<String, Object>) input.get("startWorkflow")).get("version"));
    }

    // ------------------------------------------------------------------ code that runs again

    @Test
    void randomSourcesAndSleepsInAFanOutBodyAndAnAwaitedConditionAreFound() throws Exception {
        Method m = method("nondeterministicLambdas");
        List<CodeReader.RawSource> raw = CodeReader.rawSources(m);
        assertEquals(List.of("UUID.randomUUID()", "Instant.now()"), raw.stream().map(CodeReader.RawSource::call).toList());
        assertTrue(raw.get(0).site().endsWith(":" + line("RAW_FANOUT")), raw.toString());
        assertTrue(raw.get(1).site().endsWith(":" + line("RAW_AWAIT")), raw.toString());
        assertEquals(List.of("CodeReaderShapesTest$Flows.pause:" + line("SLEEP_FANOUT")), CodeReader.threadSleeps(m));
    }

    // ------------------------------------------------------------------ where calls are made

    @Test
    @Disabled("not fixed yet: CodeReader review finding #1")
    void aBuilderChainIsDrawnAtTheLineOfTheCallThatSendsIt() {
        Map<String, Object> ok = discover("humanChain").get(0);
        assertEquals("CodeReaderShapesTest$Flows.humanChain:" + line("HUMAN_AWAIT"), metadata(ok).get("site"));
    }

    @Test
    @Disabled("not fixed yet: CodeReader review finding #1")
    void anIfPassedBeforeAMultiLineSwitchOnIsKnownToHaveTakenItsArm() {
        assertTrue(paths("ifThenChain").reachable(line("CHAIN_FIRST"), line("CHAIN_RUN")));
        assertEquals(List.of("if_fragile=false"), passed("ifThenChain", "CHAIN_FIRST", "CHAIN_RUN"));
    }

    @Test
    @Disabled("not fixed yet: CodeReader review finding #5")
    void joinsGetsAndAsyncsAreCallsTheCodeIsFollowedAt() {
        assertEquals(List.of("if_fragile=false"), passed("joinAfterIf", "JOIN_ASYNC", "JOIN_JOIN"));
        CodeReader.Paths paths = paths("joinAfterIf");
        assertTrue(paths.reachable(line("JOIN_JOIN"), line("JOIN_GET")));
        assertTrue(paths.reachable(line("JOIN_GET"), line("ASYNC_LOCAL")));
        assertTrue(paths.reachable(line("ASYNC_LOCAL"), line("AFTER_LOCAL")));
    }

    @Test
    @Disabled("not fixed yet: CodeReader review finding #5")
    void aChildOrStartOfAWorkflowNotKnownUntilRunTimeIsStillACall() {
        CodeReader.Paths paths = paths("childByVariable");
        assertTrue(paths.reachable(line("CHILD_CALL"), line("START_CALL")));
        assertTrue(paths.reachable(line("START_CALL"), line("CHILD_NEXT")));
    }

    @Test
    @Disabled("not fixed yet: CodeReader review finding #4")
    void aCallReachedThroughACatchAfterAFailedCallIsReachable() {
        assertTrue(paths("compensate").reachable(line("CATCH_CHARGE"), line("CATCH_RELEASE")));
        assertEquals(List.of("if_fragile=false"), passed("compensate", "CATCH_CHARGE", "CATCH_RELEASE"));
    }

    // ------------------------------------------------------------------ loops

    @Test
    @Disabled("not fixed yet: CodeReader review finding #8")
    void aForkIsInTheLoopsOfItsAsyncNotOfTheCallThatFollows() {
        List<Map<String, Object>> entries = discover("forkThenLoop");
        assertEquals(List.of("fork", "fork_join", "cr_done"), refs(entries));
        assertNull(metadata(entries.get(0)).get("loops"), "the async is outside the loop");
        assertNull(metadata(entries.get(1)).get("loops"));
        assertEquals(1, ((List<?>) metadata(entries.get(2)).get("loops")).size());

        List<Map<String, Object>> inLoop = discover("forksInLoop");
        assertEquals(List.of("fork", "fork_join"), refs(inLoop));
        assertEquals(1, ((List<?>) metadata(inLoop.get(0)).get("loops")).size(), "the async is inside the loop");
    }

    /** A class named {@code gen.Looper} whose method {@code run} loops over lines {@code first} and {@code first + 1}. */
    private static byte[] looper(int first) {
        ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_MAXS);
        cw.visit(Opcodes.V1_6, Opcodes.ACC_PUBLIC, "gen/Looper", null, "java/lang/Object", null);
        MethodVisitor mv = cw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "run", "()V", null, null);
        mv.visitCode();
        Label start = new Label();
        Label head = new Label();
        Label out = new Label();
        mv.visitLabel(start);
        mv.visitLineNumber(first - 1, start);
        mv.visitInsn(Opcodes.ICONST_0);
        mv.visitVarInsn(Opcodes.ISTORE, 0);
        mv.visitLabel(head);
        mv.visitLineNumber(first, head);
        mv.visitVarInsn(Opcodes.ILOAD, 0);
        mv.visitInsn(Opcodes.ICONST_3);
        mv.visitJumpInsn(Opcodes.IF_ICMPGE, out);
        Label body = new Label();
        mv.visitLabel(body);
        mv.visitLineNumber(first + 1, body);
        mv.visitIincInsn(0, 1);
        mv.visitJumpInsn(Opcodes.GOTO, head);
        mv.visitLabel(out);
        mv.visitLineNumber(first + 2, out);
        mv.visitInsn(Opcodes.RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();
        return cw.toByteArray();
    }

    /** A loader of one generated class, which also serves its bytes, as a loader of application code does. */
    private static final class OneClass extends ClassLoader {
        private final byte[] bytes;

        OneClass(byte[] bytes) {
            super(null);
            this.bytes = bytes;
        }

        @Override
        protected Class<?> findClass(String name) throws ClassNotFoundException {
            if (!name.equals("gen.Looper")) {
                throw new ClassNotFoundException(name);
            }
            return defineClass(name, bytes, 0, bytes.length);
        }

        @Override
        public InputStream getResourceAsStream(String name) {
            return name.equals("gen/Looper.class") ? new ByteArrayInputStream(bytes) : null;
        }
    }

    @Test
    @Disabled("not fixed yet: CodeReader review finding #9")
    void theLoopsOfAClassAreReadForEachLoaderOfIt() throws Exception {
        Class<?> before = new OneClass(looper(11)).loadClass("gen.Looper");
        Class<?> after = new OneClass(looper(21)).loadClass("gen.Looper");
        assertEquals(List.of("Looper_loop_11"), CodeLoops.around(before, "run", "()V", 12));
        assertEquals(List.of("Looper_loop_21"), CodeLoops.around(after, "run", "()V", 22),
                "a class reloaded with other code, as a restarted application has it");
    }
}
