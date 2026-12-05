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
package conformance;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.Functions.Fn1;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import conformance.Conformance.Item;
import conformance.Conformance.Pair;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every case {@link Conformance} runs against a server, run in memory: its result, and, for a case
 * whose graph Conformance checks, the steps that ran. The graph is the server's; in memory the same
 * steps show in {@link TestRun#ranTasks()}, with the same reference names, as follows:
 *
 * <ul>
 *   <li>a preview ({@code *} in Conformance's graphs) never runs, so it is not listed;
 *   <li>a plain {@code if} is code, not a step: the recursion's {@code if_n} switches are not listed;
 *   <li>a fork's lanes run first, one after the other, then the fork and its join are listed;
 *   <li>forEach and repeatUntil list their task once per pass, under one name ({@code loop_task},
 *       {@code poll_check}): the passes are the count;
 *   <li>a value recorded with once, now or random is listed under its name.
 * </ul>
 *
 * {@code T.tslow} sleeps on its worker; here it is answered at once. {@code T}'s other counters are
 * keyed by the execution's id, so the cases do not depend on each other.
 */
class ConformanceTest {

    interface Before {
        void apply(DurableTestEnvironment env, TestRun<String> run);
    }

    record Case(String id, Fn1<Conformance, String, String> fn, String input, String want, List<String> ran, Before before) {}

    static final List<Case> CASES = new ArrayList<>();

    /** A case whose graph Conformance checks: the result and the steps that ran. */
    static void c(String id, Fn1<Conformance, String, String> fn, String in, String want, String... ran) {
        CASES.add(new Case(id, fn, in, want, List.of(ran), (env, run) -> {}));
    }

    /** A case whose graph Conformance does not check: the result. */
    static void r(String id, Fn1<Conformance, String, String> fn, String in, String want) {
        r(id, fn, in, want, (env, run) -> {});
    }

    static void r(String id, Fn1<Conformance, String, String> fn, String in, String want, Before before) {
        CASES.add(new Case(id, fn, in, want, null, before));
    }

    static final Before SIGNAL_HI = (env, run) -> run.signal(Conformance::go, "hi");
    static final Before POSTED = (env, run) -> env.external("cb").complete("posted");

    // the cases of Conformance.defs(), in its order, with its ids, inputs and results; the cases that
    // fail the workflow, and the ones the in-memory run does not match, are the tests below the table
    static {
        c("seq", Conformance::seq, "1", "b(a(1))", "ta", "tb");
        c("javaloop", Conformance::javaLoop, "1", "a(a(a(1)))", "ta", "ta_2", "ta_3");
        c("javaif", Conformance::javaIf, "2", "b(2)", "tb");
        c("helper", Conformance::helper, "1", "b(a(b(a(1))))", "ta", "tb", "ta_2", "tb_2");
        c("sw-1", Conformance::sw, "1", "e(b(a(1)))", "ta", "sw", "tb", "te");
        c("sw-2", Conformance::sw, "2", "e(c(a(2)))", "ta", "sw", "tc", "te");
        c("sw-default", Conformance::sw, "9", "e(d(a(9)))", "ta", "sw", "td", "te");
        c("sw-empty", Conformance::swEmpty, "1", "c(none)", "sw", "tc");
        c("sw-empty-other", Conformance::swEmpty, "2", "c(b(2))", "sw", "tb", "tc");
        c("sw-multi", Conformance::swMulti, "1", "d(c(b(1)))", "sw", "tb", "tc", "td");
        c("sw-first", Conformance::swFirst, "1", "c(1)", "sw", "ta", "tc");
        c("sw-last", Conformance::swLast, "2", "b(2)", "sw", "tb");
        c("sw-seq", Conformance::swSeq, "1", "e(c(a(1)))", "s1", "ta", "s2", "tc", "te");
        c("sw-nest", Conformance::swNest, "1", "f(d(b(a(1))))", "outer", "ta", "inner", "tb", "td", "tf");
        c("sw-nest-untaken", Conformance::swNest, "2", "f(e(2))", "outer", "te", "tf");
        c("sw-nest-last", Conformance::swNestLast, "1", "c(a(1))", "outer", "inner", "ta", "tc");
        c("sw-int", Conformance::swInt, "x", "a(x)", "sw", "ta");
        c("sw-bool", Conformance::swBool, "x", "a(x)", "sw", "ta");
        c("sw-null", Conformance::swNull, "x", "a(x)", "sw", "ta");
        c("sw-enum", Conformance::swEnum, "x", "b(x)", "tcolor", "sw", "tb");
        c("sw-javaloop", Conformance::swJavaLoop, "x", "c(b(a(x)))", "sw", "ta", "sw_2", "tb", "tc");
        c("sw-sleep", Conformance::swSleep, "1", "c(a(1))", "sw", "sleep", "ta", "tc");
        c("sw-var", Conformance::swVar, "1", "count=6", "sw", "ta", "tb");
        c("fork", Conformance::fork, "1", "c(a(1)b(1))", "ta", "tb", "fork", "fork_join", "tc");
        c("fork-one", Conformance::forkOne, "1", "b(a(1))", "ta", "fork", "fork_join", "tb");
        c("fork-long", Conformance::forkLong, "1", "c(b(a(1)))d(1)", "ta", "tb", "tc", "td", "fork", "fork_join");
        c("fork-value", Conformance::forkValue, "1", "va(1)", "ta", "fork", "fork_join");
        r("fork-nojoin", Conformance::forkNoJoin, "1", "a(1)b(1)");
        r("fork-main", Conformance::forkMain, "1", "a(1)b(1)");
        c("fork-2", Conformance::fork2, "1", "b(a(1))", "ta", "fork", "fork_join", "tb", "fork_2", "fork_2_join");
        c("fork-javaloop", Conformance::forkJavaLoop, "x", "a(x0)b(x0)a(x1)b(x1)",
                "ta", "tb", "fork", "fork_join", "ta_2", "tb_2", "fork_2", "fork_2_join");
        c("fork-sw", Conformance::forkSw, "1", "e(c(a(1))d(1))", "sw", "ta", "tc", "td", "fork", "fork_join", "te");
        c("fork-sw-2", Conformance::forkSw2, "1", "a(1)c(1)", "s1", "ta", "s2", "tc", "fork", "fork_join");
        c("fork-in-case", Conformance::forkInCase, "1", "d(c(a(1)b(1)))", "sw", "ta", "tb", "fork", "fork_join", "tc", "td");
        c("fork-in-case-untaken", Conformance::forkInCase, "2", "d(e(2))", "sw", "te", "td");
        c("fork-last-in-case", Conformance::forkLastInCase, "1", "d(1)", "sw", "ta", "fork", "fork_join", "td");
        r("fork-async", Conformance::forkAsync, "1", "a(1)");
        c("fork-sleep", Conformance::forkSleep, "1", "a(1)b(1)", "sleep", "ta", "tb", "fork", "fork_join");
        c("fan-0", Conformance::fan, "0", "b([])", "tlist", "tb");
        c("fan-1", Conformance::fan, "1", "b([a(i0)])", "tlist", "ta", "fan", "fan_join", "tb");
        c("fan-3", Conformance::fan, "3", "b([a(i0), a(i1), a(i2)])", "tlist", "ta", "ta_2", "ta_3", "fan", "fan_join", "tb");
        r("fan-multi", Conformance::fanMulti, "x", "[b(a(i0)), b(a(i1))]");
        c("fan-in-case", Conformance::fanInCase, "1", "b([a(i0), a(i1)])", "sw", "tlist", "ta", "ta_2", "fan", "fan_join", "tb");
        c("fan-in-case-untaken", Conformance::fanInCase, "2", "b(e(2))", "sw", "te", "tb");
        r("fan-lane", Conformance::fanLane, "x", "[a(q)]");
        c("fan-twice", Conformance::fanTwice, "x", "[a(p)][b(q)]", "ta", "fanout", "fanout_join", "tb", "fanout_2", "fanout_2_join");
        c("fan-javaloop", Conformance::fanJavaLoop, "x", "[a(i0)][a(i1)]", "ta", "fan", "fan_join", "ta_2", "fan_2", "fan_2_join");
        c("fan-sw", Conformance::fanSw, "x", "[a(1), b(2)]", "sw", "ta", "sw_2", "tb", "fan", "fan_join");
        c("each", Conformance::each, "x", "b([a(p), a(q), a(r)])", "loop", "loop_task", "loop_task", "loop_task", "tb");
        c("each-empty", Conformance::eachEmpty, "x", "b([])", "tb");
        c("each-case", Conformance::eachCase, "1", "b([a(p)])", "sw", "loop", "loop_task", "tb");
        c("each-lane", Conformance::eachLane, "x", "[a(p), a(q)]b(x)", "loop", "loop_task", "loop_task", "tb", "fork", "fork_join");
        c("each-javaloop", Conformance::eachJavaLoop, "x", "[a(i0)][a(i1)]", "loop", "loop_task", "loop_2", "loop_2_task");
        c("rep", Conformance::rep, "x", "a(n=3)", "poll", "poll_check", "poll_check", "poll_check", "ta");
        c("rep-case", Conformance::repCase, "1", "a(n=3)", "sw", "poll", "poll_check", "poll_check", "poll_check", "ta");
        c("rep-lane", Conformance::repLane, "x", "n=3b(x)", "poll", "poll_check", "poll_check", "poll_check", "tb", "fork", "fork_join");
        c("rep-after", Conformance::repAfter, "x", "a(3,3)",
                "poll", "poll_check", "poll_check", "poll_check", "poll_2", "poll_2_check", "poll_2_check", "poll_2_check", "ta");
        c("fail-caught", Conformance::failCaught, "1", "b(1)", "tboom", "tb");
        c("dowhile", Conformance::doWhileLoop, "1", "b(a(a(a(1))))", "ta", "ta_2", "ta_3", "tb");
        c("dowhile-once", Conformance::doWhileOnce, "1", "a(1)", "ta");
        c("dowhile-sw", Conformance::doWhileSw, "x", "c(b(a(x)))", "sw", "ta", "sw_2", "tb", "tc");
        c("dowhile-nest", Conformance::doWhileNest, "1", "b(a(a(b(a(a(1))))))", "ta", "ta_2", "tb", "ta_3", "ta_4", "tb_2");
        c("dowhile-fork", Conformance::doWhileFork, "x", "a(x0)b(x0)a(x1)b(x1)",
                "ta", "tb", "fork", "fork_join", "ta_2", "tb_2", "fork_2", "fork_2_join");
        c("dowhile-cond", Conformance::doWhileCond, "1", "a(a(a(1)))", "ta", "tb", "ta_2", "tb_2", "ta_3", "tb_3");
        c("fail-case", Conformance::failCase, "1", "c(caught)", "sw", "tboom", "tc");
        c("fail-lane-caught", Conformance::failLaneCaught, "1", "a(1)b(1)", "tboom", "ta", "tb", "fork", "fork_join");
        c("fail-join-caught", Conformance::failJoinCaught, "1", "c(caught:b(1))", "tboom", "tb", "fork", "fork_join", "tc");
        c("fail-compensate", Conformance::failCompensate, "1", "c(a(1))", "ta", "tboom", "tboom_2", "tc");
        c("child", Conformance::childCall, "1", "b(a(kid:1))", "c_kid", "tb");
        c("child-case", Conformance::childCase, "1", "b(a(kid:1))", "sw", "c_kid", "tb");
        c("child-lane", Conformance::childLane, "x", "a(kid:l)a(kid:r)", "c_kid", "c_kid_2", "fork", "fork_join");
        c("child-fail", Conformance::childFail, "1", "b(1)", "c_kidfail", "tb");
        c("once", Conformance::onceStable, "x", "stable", "id", "ta", "id2", "tb");
        c("nowrandom", Conformance::nowRandom, "x", "stable", "now", "random", "ta");
        c("sleep", Conformance::sleepIt, "x", "a(x)", "sleep", "ta");
        c("var", Conformance::var, "x", "count=111 log=[one, two]", "ta", "tb");
        c("var-lane", Conformance::varLane, "x", "[L, R]", "ta", "tb", "fork", "fork_join");
        // the signal arrives before the code starts: the wait for it (the server's condition step)
        // cannot be shown in memory, only that the code sees the signal
        r("signal", Conformance::signal, "x", "b(true[sig:hi])", SIGNAL_HI);
        c("cond-timeout", Conformance::condTimeout, "x", "a(false)", "condition", "ta");
        c("wfid", Conformance::wfId, "x", "same", "ta");
        c("void", Conformance::voidTask, "x", "a(x)", "tvoid", "ta");
        c("null", Conformance::nullTask, "x", "a(was-null)", "tnull", "ta");
        c("pojo", Conformance::pojo, "x", "a(x[t1, t2])", "titem", "ta");
        c("pojo-list", Conformance::pojoList, "x", "a(x2[q]Item)", "titems", "ta");
        c("map", Conformance::map, "x", "a(8)", "tmap", "ta");
        c("int", Conformance::num, "x", "a(42)", "tint", "ta");
        c("named", Conformance::named, "x", "b(a(x))", "zed", "tb");
        c("ref-dup", Conformance::refDup, "x", "b(x)", "zed", "zed_2");
        c("ref-loop", Conformance::refLoop, "x", "a(a(a(x)))", "zed", "zed_2", "zed_3");
        c("ref-unrolled", Conformance::refUnrolled, "x", "a(a(a(x)))", "zed", "zed_2", "zed_3");
        c("instant", Conformance::instant, "x", "a(2026-01-02T03:04:05Z)", "tinstant", "ta");
        c("uuid", Conformance::uuid, "x", "a(00000000-0000-0000-0000-000000000007)", "tuuid", "ta");
        c("array", Conformance::arr, "x", "a(xy)", "tarr", "ta");
        c("bool", Conformance::bool, "x", "a(true)", "tbool", "ta");
        c("enum-in", Conformance::colorInput, "x", "got:RED", "tcolorin");
        c("pojo-in", Conformance::itemInput, "x", "z[k]", "titemin");
        c("pojolist-in", Conformance::itemsInput, "x", "a(2)", "titemsin", "ta");
        c("two-args", Conformance::twoArgs, "x", "p5", "ttwo");
        c("dollar-input", Conformance::d1, "x", "a(${workflow.input.x})", "ta");
        c("dollar-odd", Conformance::d2, "x", "a($${x} $ {y} ${)", "ta");
        c("dollar-output", Conformance::d3, "x", "a(${workflow.input})", "tdollar", "ta");
        c("dollar-switch", Conformance::d4, "x", "a(x)", "sw", "ta");
        c("dollar-child", Conformance::d5, "x", "a(kid:${workflow.input})", "c_kid");
        c("dollar-each", Conformance::d6, "x", "[a(${a}), a($${b})]", "loop", "loop_task", "loop_task");
        c("dollar-fan", Conformance::d7, "x", "[a(${a})]", "ta", "fan", "fan_join");
        c("dollar-once", Conformance::d8, "x", "b(${workflow.input})", "v", "ta", "tb");
        c("dollar-var", Conformance::d9, "x", "b(${workflow.input})", "ta", "tb");
        c("dollar-named", Conformance::d10, "x", "a(${workflow.input})", "ta");
        r("dollar-wfinput", Conformance::d11, "${workflow.input}", "${workflow.input}");
        c("dollar-pojo", Conformance::d12, "x", "${a}[${b}]", "titemin");
        c("unicode", Conformance::uni, "x", "a(é\"\n'\\\t世)", "ta");
        c("null-input", Conformance::nullIn, "x", "a(null)", "ta");
        c("key-special", Conformance::key, "x", "a(x)", "sw", "ta");
        c("key-empty", Conformance::keyEmpty, "x", "a(x)", "sw", "ta");
        c("fan-order", Conformance::fanOrder, "x", "[s800, s1, s300]", "tslow", "tslow_2", "tslow_3", "fan", "fan_join");
        r("fan-large", Conformance::fanLarge, "x", "true:40");
        c("flaky", Conformance::flakyWf, "x", "a(ok after 3)", "tflaky", "ta");
        c("var-untaken", Conformance::varUntaken, "2", "count=100", "sw", "tb");
        c("local-list", Conformance::localList, "a", "[a(a)]", "sw", "ta");
        r("preview-all", Conformance::previewAll, "z", "d(z)");
        r("await-lane", Conformance::awaitLane, "x", "a(true)b(x)[sig:hi]", SIGNAL_HI);
        r("await-case", Conformance::awaitCase, "1", "b(a(true))", SIGNAL_HI);
        r("two-signals", Conformance::twoSig, "x", "[sig:1, sig:2]", (env, run) -> {
            run.signal(Conformance::go, "1");
            run.signal(Conformance::go, "2");
        });
        r("ext-case", Conformance::extCase, "1", "a(posted)", POSTED);
        r("ext-lane", Conformance::extLane, "x", "postedb(x)", POSTED);
        r("empty", Conformance::emptyWf, "x", "vx");
        c("recursion", Conformance::recur, "x", "4", "ta", "ta_2", "ta_3", "ta_4");
        r("long", Conformance::longSeq, "x", "a(59)");
        c("finally", Conformance::tryFinally, "x", "cb(x)", "tboom", "tb");
        c("break", Conformance::breakLoop, "x", "i=2", "ta", "ta_2", "ta_3");
        c("fail-info", Conformance::failInfo, "x", "tboom|FAILED_WITH_TERMINAL_ERROR", "tboom");
        c("grandchild", Conformance::grand, "x", "b(a(kid:x))", "c_mid");
        r("start-wf", Conformance::startWf, "x", "a(x)");
        r("sleep-zero", Conformance::sleepZero, "x", "a(x)");
        r("sleep-past", Conformance::sleepPast, "x", "a(x)");
        r("rep-exhausted", Conformance::repNo, "x", "returned done=false");
        c("once-loop", Conformance::onceLoop, "x", "n0n1", "v", "ta", "v_2", "ta_2");
        c("catch-throwable", Conformance::catchThrow, "x", "a(x)", "ta");
        c("finally-var", Conformance::finallyVar, "x", "count=1", "ta", "tb");
        c("finally-lane", Conformance::finallyLane, "x", "a(x)", "ta", "tb", "fork", "fork_join");
        c("preview-lanes", Conformance::previewLanes, "taken", "done", "sw", "td");
        c("forget-slow", Conformance::forgetSlow, "x", "a(x)", "tslow", "fork", "fork_join", "ta");
        c("forget-fails", Conformance::forgetFails, "x", "a(x)", "tboom", "fork", "fork_join", "ta");
        r("wait-out-of-order", Conformance::outOfOrder, "x", "s2500s800");
        c("join-one-of-two", Conformance::joinOneOfTwo, "x", "a(x)b(x)", "ta", "tslow", "fork", "fork_join", "tb");
        c("nested", Conformance::nested, "x", "c(b(a(x)))", "ta", "fork", "fork_join", "tb", "fork_2", "fork_2_join", "tc");
        c("async-in-case", Conformance::asyncInCase, "1", "b(1)", "sw", "ta", "fork", "fork_join", "tb", "tc");
        c("once-before-join", Conformance::onceBeforeJoin, "x", "va(x)", "ta", "fork", "fork_join", "v");
        r("fan-in-lane-two", Conformance::fanInLaneTwo, "x", "[a(p), a(q)]b(x)");
    }

    static DurableTestEnvironment env() {
        DurableTestEnvironment env = DurableTestEnvironment.inMemory()
                .workflows(Conformance.class)
                .tasks(new Conformance.T());
        env.task("tslow").answer(input -> "s" + input.get("x"));
        return env;
    }

    @TestFactory
    Stream<DynamicTest> everyCaseOfConformance() {
        return CASES.stream().map(k -> DynamicTest.dynamicTest(k.id(), () -> {
            DurableTestEnvironment env = env();
            TestRun<String> run = env.start(k.fn(), k.input());
            k.before().apply(env, run);
            assertEquals(k.want(), run.result());
            if (k.ran() != null) {
                assertEquals(k.ran(), run.ranTasks());
            }
        }));
    }

    @Test
    void emptyNull() {
        assertEquals(null, env().start(Conformance::emptyNull, "x").result());
    }

    /** The workflows the cases start as children, started on their own. */
    @Test
    void childWorkflows() {
        DurableTestEnvironment env = env();
        assertEquals("a(kid:x)", env.start(Conformance::kid, "x").result());
        TestRun<String> mid = env.start(Conformance::mid, "x");
        assertEquals("b(a(kid:x))", mid.result());
        assertEquals(List.of("c_kid", "tb"), mid.ranTasks());
        assertFails(Conformance::kidFail, "x", "boom x");
    }

    @Test
    void typedWorkflows() {
        DurableTestEnvironment env = env();
        assertEquals(new Pair("a(i)", 2), env.start(Conformance::pojoWf, new Item("i", List.of("a", "b"))).result());
        assertEquals(42, env.start(Conformance::intWf, 20).result());
        assertEquals(List.of("a(p)", "a(q)"), env.start(Conformance::listWf, List.of("p", "q")).result());
    }

    // ---- the cases that fail the workflow: a server fails it, with a reason that holds the text

    static void assertFails(Fn1<Conformance, String, String> fn, String in, String reason) {
        WorkflowFailedException e = assertThrows(WorkflowFailedException.class, () -> env().start(fn, in).result());
        assertTrue(e.getMessage().contains(reason), e.getMessage());
    }

    @Test
    void swNoCase() {
        assertFails(Conformance::swNoCase, "9", "no case");
    }

    @Test
    void failUncaught() {
        assertFails(Conformance::failUncaught, "1", "boom");
    }

    @Test
    void failLane() {
        assertFails(Conformance::failLane, "1", "boom");
    }

    @Test
    void failJava() {
        assertFails(Conformance::failJava, "1", "plain 1");
    }

    @Test
    void doWhileThrow() {
        assertFails(Conformance::doWhileThrow, "x", "For input string");
    }

    @Test
    void emptyFail() {
        assertFails(Conformance::emptyFail, "x", "nope");
    }

    @Test
    void theStepsOfAFailedRun() {
        TestRun<String> run = env().start(Conformance::failUncaught, "1");
        assertThrows(WorkflowFailedException.class, run::result);
        assertEquals(List.of("ta", "tboom"), run.ranTasks());
    }

    // ---- the graphs the in-memory run does not show as the server runs them

    @Test
    void unjoined() {
        TestRun<String> run = env().start(Conformance::unjoined, "x");
        assertEquals("done", run.result());
        assertEquals(List.of("ta", "fork", "fork_join"), run.ranTasks());
    }

    @Test
    void forgetTwoSteps() {
        TestRun<String> run = env().start(Conformance::forgetTwoSteps, "x");
        assertEquals("done", run.result());
        assertEquals(List.of("ta", "tb", "fork", "fork_join"), run.ranTasks());
    }

    // A server adds a JOIN fork_wait when the joined lane is still running after its fork went on,
    // which depends on timing; in memory each lane has run to its end when it is joined.
    @Test
    void waitLater() {
        TestRun<String> run = env().start(Conformance::waitLater, "x");
        assertEquals("c(b(x))", run.result());
        assertEquals(List.of("tslow", "fork", "fork_join", "tb", "tc"), run.ranTasks());
    }

    @Test
    void nestedBubbles() {
        TestRun<String> run = env().start(Conformance::nestedBubbles, "x");
        assertEquals("c(x)", run.result());
        assertEquals(List.of("tslow", "fork", "fork_join", "tc"), run.ranTasks());
    }
}
