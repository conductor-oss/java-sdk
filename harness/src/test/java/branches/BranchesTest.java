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
package branches;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.testing.DurableTestEnvironment;
import org.conductoross.conductor.sdk.testing.TestRun;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every case {@link Check} runs against a server, run in memory: the result, and the tasks that
 * ran, in order, with their reference names numbered as against a server ({@code br_a}, {@code
 * br_a_2}). A plain {@code if} or {@code switch} is code, not a step, on a server as in memory; what
 * the server's execution holds besides is checked by Check.
 */
class BranchesTest {

    record Case(String id, Function<DurableTestEnvironment, TestRun<String>> start, String want, String tree) {}

    static final List<Case> CASES = new ArrayList<>();

    static void c(String id, Function<DurableTestEnvironment, TestRun<String>> start, String want, String tree) {
        CASES.add(new Case(id, start, want, tree));
    }

    // the cases of Check.defs(), with the same ids, inputs, results and runs; the two that fail
    // the workflow are the tests below the table
    static {
        // if
        c("if-only-taken", k -> k.start(Branches::ifOnly, "1"), "d(a(1))", "a;d");
        c("if-only-passed", k -> k.start(Branches::ifOnly, "2"), "d(2)", "d");
        c("if-else-then", k -> k.start(Branches::ifElse, "1"), "d(a(1))", "a;d");
        c("if-else-else", k -> k.start(Branches::ifElse, "2"), "d(b(2))", "b;d");
        c("else-if-1", k -> k.start(Branches::elseIf, "1"), "e(a(1))", "a;e");
        c("else-if-2", k -> k.start(Branches::elseIf, "2"), "e(b(2))", "b;e");
        c("else-if-3", k -> k.start(Branches::elseIf, "3"), "e(c(3))", "c;e");
        c("else-if-else", k -> k.start(Branches::elseIf, "4"), "e(d(4))", "d;e");
        c("else-if-no-else-2", k -> k.start(Branches::elseIfNoElse, "2"), "e(b(2))", "b;e");
        c("else-if-no-else-none", k -> k.start(Branches::elseIfNoElse, "3"), "e(3)", "e");
        c("nested-if-3", k -> k.start(Branches::nestedIf, "3"), "e(a(3))", "a;e");
        c("nested-if-2", k -> k.start(Branches::nestedIf, "2"), "e(b(2))", "b;e");
        c("nested-if-1", k -> k.start(Branches::nestedIf, "1"), "e(c(1))", "c;e");
        c("no-braces-then", k -> k.start(Branches::noBraces, "1"), "e(a(1))", "a;e");
        c("no-braces-else", k -> k.start(Branches::noBraces, "2"), "e(b(2))", "b;e");
        c("task-condition-true", k -> k.start(Branches::taskCondition, "y1"), "e(a(y1))", "flag;a;e");
        c("task-condition-false", k -> k.start(Branches::taskCondition, "n1"), "e(b(n1))", "flag;b;e");
        c("and-or-and", k -> k.start(Branches::andOr, "1"), "e(a(1))", "a;e");
        c("and-or-or", k -> k.start(Branches::andOr, "9"), "e(a(9))", "a;e");
        c("and-or-false", k -> k.start(Branches::andOr, "5"), "e(b(5))", "b;e");
        c("negated-true", k -> k.start(Branches::negated, "1"), "e(a(1))", "a;e");
        c("negated-false", k -> k.start(Branches::negated, "5"), "e(b(5))", "b;e");
        c("empty-then", k -> k.start(Branches::emptyThen, "1"), "e(1)", "e");
        c("empty-then-else", k -> k.start(Branches::emptyThen, "2"), "e(b(2))", "b;e");
        c("guard-return-taken", k -> k.start(Branches::guardReturn, "1"), "a(1)", "a");
        c("guard-return-passed", k -> k.start(Branches::guardReturn, "2"), "c(b(2))", "b;c");
        c("guard-continue", k -> k.start(Branches::guardContinue, List.of("o-1", "bad-2", "o-3")), "shipped 2",
                "charge;ship;reject;charge;ship");
        c("guard-break", k -> k.start(Branches::guardBreak, List.of("o-1", "stop", "o-3")), "done 1",
                "charge;reject");
        c("guard-throw-ok", k -> k.start(Branches::guardThrow, "ok"), "a(ok)", "a");
        c("ternary-one-line", k -> k.start(Branches::ternaryOneLine, "1"), "e(a(1))", "a;e");
        c("ternary-lines-then", k -> k.start(Branches::ternaryLines, "1"), "e(a(1))", "a;e");
        c("ternary-lines-else", k -> k.start(Branches::ternaryLines, "2"), "e(b(2))", "b;e");
        c("instanceof-big", k -> k.start(Branches::instanceOf, "9"), "e(a(9))", "value;a;e");
        c("instanceof-small", k -> k.start(Branches::instanceOf, "3"), "e(b(3))", "value;b;e");
        c("instanceof-text", k -> k.start(Branches::instanceOf, "z"), "e(b(z))", "value;b;e");
        c("if-in-loop", k -> k.start(Branches::ifInLoop, "x"), "a(b(a(x)))", "a;b;a");
        c("return-both-then", k -> k.start(Branches::returnBoth, "1"), "a(d(1))", "d;a");
        c("return-both-else", k -> k.start(Branches::returnBoth, "2"), "b(d(2))", "d;b");
        // switch statements
        c("switch-old-1", k -> k.start(Branches::switchOld, "1"), "e(a(1))", "a;e");
        c("switch-old-2", k -> k.start(Branches::switchOld, "2"), "e(b(2))", "b;e");
        c("switch-old-default", k -> k.start(Branches::switchOld, "7"), "e(c(7))", "c;e");
        c("switch-stacked", k -> k.start(Branches::switchStacked, "2"), "e(a(2))", "a;e");
        c("switch-stacked-default", k -> k.start(Branches::switchStacked, "3"), "e(b(3))", "b;e");
        c("switch-fallthrough-1", k -> k.start(Branches::switchFallthrough, "1"), "e(b(a(1)))", "a;b;e");
        c("switch-fallthrough-2", k -> k.start(Branches::switchFallthrough, "2"), "e(b(2))", "b;e");
        c("switch-arrow-1", k -> k.start(Branches::switchArrow, "1"), "e(a(1))", "a;e");
        c("switch-arrow-block", k -> k.start(Branches::switchArrow, "2"), "e(c(b(2)))", "b;c;e");
        c("switch-arrow-default", k -> k.start(Branches::switchArrow, "3"), "e(d(3))", "d;e");
        c("switch-labels-2", k -> k.start(Branches::switchLabels, "2"), "e(a(2))", "a;e");
        c("switch-labels-4", k -> k.start(Branches::switchLabels, "4"), "e(b(4))", "b;e");
        c("switch-labels-default", k -> k.start(Branches::switchLabels, "9"), "e(c(9))", "c;e");
        c("switch-default-first-1", k -> k.start(Branches::switchDefaultFirst, "1"), "e(a(1))", "a;e");
        c("switch-default-first-default", k -> k.start(Branches::switchDefaultFirst, "7"), "e(c(7))", "c;e");
        c("switch-no-default-1", k -> k.start(Branches::switchNoDefault, "1"), "e(a(1))", "a;e");
        c("switch-no-default-none", k -> k.start(Branches::switchNoDefault, "3"), "e(3)", "e");
        c("switch-empty-case", k -> k.start(Branches::switchEmptyCase, "1"), "e(1)", "e");
        c("switch-empty-case-2", k -> k.start(Branches::switchEmptyCase, "2"), "e(b(2))", "b;e");
        c("switch-string-Aa", k -> k.start(Branches::switchString, "Aa"), "e(a(Aa))", "a;e");
        c("switch-string-BB", k -> k.start(Branches::switchString, "BB"), "e(b(BB))", "b;e");
        c("switch-string-labels", k -> k.start(Branches::switchString, "green"), "e(c(green))", "c;e");
        c("switch-string-default", k -> k.start(Branches::switchString, "zz"), "e(d(zz))", "d;e");
        c("switch-enum-red", k -> k.start(Branches::switchEnum, "1"), "e(a(1))", "color;a;e");
        c("switch-enum-blue", k -> k.start(Branches::switchEnum, "3"), "e(c(3))", "color;c;e");
        c("switch-enum-qualified", k -> k.start(Branches::switchEnumQualified, "1"), "e(a(1))", "color;a;e");
        c("switch-enum-qualified-labels", k -> k.start(Branches::switchEnumQualified, "3"), "e(b(3))",
                "color;b;e");
        c("switch-char-a", k -> k.start(Branches::switchChar, "a1"), "e(a(a1))", "a;e");
        c("switch-char-default", k -> k.start(Branches::switchChar, "z"), "e(c(z))", "c;e");
        c("switch-boxed", k -> k.start(Branches::switchBoxed, "2"), "e(b(2))", "b;e");
        c("switch-task-value", k -> k.start(Branches::switchTaskValue, "2"), "e(b(2))", "pick;b;e");
        c("switch-task-value-default", k -> k.start(Branches::switchTaskValue, "5"), "e(c(5))", "pick;c;e");
        c("switch-return-1", k -> k.start(Branches::switchReturn, "1"), "a(1)", "a");
        c("switch-return-none", k -> k.start(Branches::switchReturn, "3"), "c(3)", "c");
        c("switch-in-loop", k -> k.start(Branches::switchInLoop, List.of("vip-1", "bad-2", "std-3")), "shipped 2",
                "charge;ship;reject;ship");
        c("switch-nested-11", k -> k.start(Branches::switchNested, "11"), "e(a(11))", "a;e");
        c("switch-nested-12", k -> k.start(Branches::switchNested, "12"), "e(b(12))", "b;e");
        c("switch-nested-25", k -> k.start(Branches::switchNested, "25"), "e(c(25))", "c;e");
        // switch expressions
        c("switch-expression-1", k -> k.start(Branches::switchExpression, "1"), "e(a(1))", "a;e");
        c("switch-expression-default", k -> k.start(Branches::switchExpression, "5"), "e(c(5))", "c;e");
        c("switch-yield-1", k -> k.start(Branches::switchYield, "1"), "e(a(1))", "a;e");
        c("switch-yield-block", k -> k.start(Branches::switchYield, "2"), "e(c(b(2)))", "b;c;e");
        c("switch-expression-block", k -> k.start(Branches::switchExpressionBlock, "2"), "e(c(b(2)))", "b;c;e");
        c("switch-expression-no-call", k -> k.start(Branches::switchExpressionBlock, "z"), "e(z)", "e");
        c("switch-expression-enum", k -> k.start(Branches::switchExpressionEnum, "2"), "e(b(2))", "color;b;e");
        // pattern matching
        c("switch-sealed-circle", k -> k.start(Branches::switchSealed, "circle"), "e(a(circle 1))", "a;e");
        c("switch-sealed-triangle", k -> k.start(Branches::switchSealed, "tri"), "e(c(triangle 3))", "c;e");
        c("switch-guarded-big", k -> k.start(Branches::switchGuarded, "9"), "e(a(big 9))", "value;a;e");
        c("switch-guarded-small", k -> k.start(Branches::switchGuarded, "3"), "e(b(small 3))", "value;b;e");
        c("switch-guarded-text", k -> k.start(Branches::switchGuarded, "z"), "e(c(text z))", "value;c;e");
        c("switch-null", k -> k.start(Branches::switchNull, "none"), "e(a(null))", "a;e");
        c("switch-null-value", k -> k.start(Branches::switchNull, "1"), "e(b(1))", "b;e");
        c("switch-null-default", k -> k.start(Branches::switchNullDefault, "none"), "e(b(null))", "b;e");
        // nested mixes
        c("mix-if-in-case-even", k -> k.start(Branches::mixIfInCase, "12"), "e(a(12))", "a;e");
        c("mix-if-in-case-odd", k -> k.start(Branches::mixIfInCase, "11"), "e(b(11))", "b;e");
        c("mix-if-in-case-2", k -> k.start(Branches::mixIfInCase, "25"), "e(c(25))", "c;e");
        c("mix-if-in-case-default", k -> k.start(Branches::mixIfInCase, "35"), "e(d(35))", "d;e");
        c("mix-switch-in-if-v2", k -> k.start(Branches::mixSwitchInIf, "v2"), "e(b(v2))", "b;e");
        c("mix-switch-in-if-v9", k -> k.start(Branches::mixSwitchInIf, "v9"), "e(c(v9))", "c;e");
        c("mix-switch-in-if-1", k -> k.start(Branches::mixSwitchInIf, "1"), "e(d(1))", "d;e");
        c("mix-switch-in-if-9", k -> k.start(Branches::mixSwitchInIf, "9"), "e(9)", "e");
        c("mix-else-if-switches-5", k -> k.start(Branches::mixElseIfSwitches, "5"), "e(a(5))", "a;e");
        c("mix-else-if-switches-31", k -> k.start(Branches::mixElseIfSwitches, "31"), "e(c(31))",
                "c;e");
        c("mix-else-if-switches-200", k -> k.start(Branches::mixElseIfSwitches, "200"), "e(d(b(200)))",
                "b;d;e");
        c("mix-else-if-switches-201", k -> k.start(Branches::mixElseIfSwitches, "201"), "e(d(c(201)))",
                "c;d;e");
        c("mix-pattern-in-loop", k -> k.start(Branches::mixPatternInLoop, List.of("99", "skip-1", "7", "hi")), "count 3",
                "value;a;value;reject;"
                        + "value;b;value;c");
        c("mix-guard-in-arm-5", k -> k.start(Branches::mixGuardInArm, "5"), "e(b(a(5)))", "a;b;e");
        c("mix-guard-in-arm-500", k -> k.start(Branches::mixGuardInArm, "500"), "rejected 500", "reject");
        c("mix-guard-in-arm-neg", k -> k.start(Branches::mixGuardInArm, "-1"), "e(c(-1))", "c;e");
        c("mix-guard-in-case-a1", k -> k.start(Branches::mixGuardInCase, "a1"), "e(b(a(a1)))", "a;b;e");
        c("mix-guard-in-case-along", k -> k.start(Branches::mixGuardInCase, "along"), "e(rejected a(along))",
                "a;reject;e");
        c("mix-guard-in-case-c1", k -> k.start(Branches::mixGuardInCase, "c1"), "e(c(c1))", "c;e");
        c("mix-ternary-in-arm-12", k -> k.start(Branches::mixTernaryInArm, "12"), "e(a(12))", "a;e");
        c("mix-ternary-in-arm-13", k -> k.start(Branches::mixTernaryInArm, "13"), "e(b(13))", "b;e");
        c("mix-ternary-in-arm-1", k -> k.start(Branches::mixTernaryInArm, "1"), "e(c(1))",
                "c;e");
        c("mix-ternary-in-arm-5", k -> k.start(Branches::mixTernaryInArm, "5"), "e(d(5))", "d;e");
        c("mix-loop-in-arm", k -> k.start(Branches::mixLoopInArm, "x"), "e(c(b(a(x))))",
                "a;b;c;e");
        c("mix-task-condition-in-else-v", k -> k.start(Branches::mixTaskConditionInElse, "v1"), "e(a(v1))", "a;e");
        c("mix-task-condition-in-else-y", k -> k.start(Branches::mixTaskConditionInElse, "y1"), "e(b(y1))",
                "flag;b;e");
        c("mix-task-condition-in-else-n", k -> k.start(Branches::mixTaskConditionInElse, "n1"), "e(c(n1))",
                "flag;c;e");
        c("mix-deep-104", k -> k.start(Branches::mixDeep, "104"), "e(b(104))",
                "b;e");
        c("mix-deep-105", k -> k.start(Branches::mixDeep, "105"), "e(a(105))", "a;e");
        c("mix-deep-5", k -> k.start(Branches::mixDeep, "5"), "e(c(5))", "c;e");
        c("mix-deep-102", k -> k.start(Branches::mixDeep, "102"), "e(d(102))", "d;e");
        c("mix-deep-neg", k -> k.start(Branches::mixDeep, "-3"), "e(-3)", "e");
        c("mix-else-if-in-do-while", k -> k.start(Branches::mixElseIfInDoWhile, "3"), "e(c(a(b(3))))",
                "b;a;c;e");
    }

    static DurableTestEnvironment env() {
        return DurableTestEnvironment.inMemory().workflows(Branches.class).tasks(new BranchTasks());
    }

    @TestFactory
    Stream<DynamicTest> everyCaseOfCheck() {
        return CASES.stream().map(k -> DynamicTest.dynamicTest(k.id(), () -> {
            TestRun<String> run = k.start().apply(env());
            assertEquals(k.want(), run.result());
            assertEquals(tasksOf(k.tree()), run.ranTasks());
        }));
    }

    /** The run's tasks, in order, as reference names: {@code b;e} is [br_b, br_e]; the mark is not a task. */
    static List<String> tasksOf(String run) {
        Map<String, Integer> seen = new HashMap<>();
        List<String> refs = new ArrayList<>();
        for (String step : run.split(";")) {
            if (step.isEmpty() || step.equals("throw")) {
                continue;
            }
            int n = seen.merge(step, 1, Integer::sum);
            refs.add("br_" + step + (n == 1 ? "" : "_" + n));
        }
        return refs;
    }

    @Test
    void theRunsTasksAreReadInOrderAndNumbered() {
        assertEquals(List.of("br_b", "br_e"), tasksOf("b;e"));
        assertEquals(List.of("br_a", "br_b", "br_a_2"), tasksOf("a;b;a"));
        assertEquals(List.of("br_reject"), tasksOf("reject;throw"));
    }

    // ---- the cases that fail the workflow: a server fails it with the exception's message as its reason

    @Test
    void guardThrowBad() {
        TestRun<String> run = env().start(Branches::guardThrow, "bad");
        WorkflowFailedException e = assertThrows(WorkflowFailedException.class, run::result);
        assertTrue(e.getMessage().contains("rejected bad"), e.getMessage());
    }

    @Test
    void guardThrowEmpty() {
        TestRun<String> run = env().start(Branches::guardThrow, "");
        WorkflowFailedException e = assertThrows(WorkflowFailedException.class, run::result);
        assertTrue(e.getMessage().contains("empty input"), e.getMessage());
    }
}
