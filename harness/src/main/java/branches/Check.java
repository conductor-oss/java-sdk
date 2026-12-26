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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.WorkflowHandle;
import org.conductoross.conductor.sdk.testing.DurableReplay;

import com.netflix.conductor.client.http.ConductorClientRequest;

import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

/**
 * Runs every workflow of {@link Branches} on a server and checks each execution: its result, its
 * run, and that it replays against the code.
 *
 * <p>A plain Java if or switch is code (02-protocol.md §9): the run is the calls the code made, in
 * order, with no SWITCH, DO_WHILE, preview or loop tag. {@code b;e} is task {@code b} then task
 * {@code e}, {@code throw} the mark where the code threw.
 *
 * <p>{@code BranchesServerTest} runs every case against a server in Docker ({@code ./gradlew
 * :harness:serverTest}), and {@link BranchesChaos} under worker faults ({@code
 * workflow-chaos.sh}).
 */
public class Check {

    record Case(String id, Function<Conductor, WorkflowHandle<String>> start, String want, String tree) {}

    static final List<Case> CASES = new ArrayList<>();

    static void c(String id, Function<Conductor, WorkflowHandle<String>> start, String want, String tree) {
        CASES.add(new Case(id, start, want, tree));
    }

    static void defs() {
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
        c("guard-throw-bad", k -> k.start(Branches::guardThrow, "bad"), "FAILED:rejected bad", "reject;throw");
        c("guard-throw-empty", k -> k.start(Branches::guardThrow, ""), "FAILED:empty input", "throw");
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
        c("switch-enum-qualified-labels", k -> k.start(Branches::switchEnumQualified, "3"), "e(b(3))", "color;b;e");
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
        c("mix-ternary-in-arm-1", k -> k.start(Branches::mixTernaryInArm, "1"), "e(c(1))", "c;e");
        c("mix-ternary-in-arm-5", k -> k.start(Branches::mixTernaryInArm, "5"), "e(d(5))", "d;e");
        c("mix-loop-in-arm", k -> k.start(Branches::mixLoopInArm, "x"), "e(c(b(a(x))))",
                "a;b;c;e");
        c("mix-task-condition-in-else-v", k -> k.start(Branches::mixTaskConditionInElse, "v1"), "e(a(v1))", "a;e");
        c("mix-task-condition-in-else-y", k -> k.start(Branches::mixTaskConditionInElse, "y1"), "e(b(y1))",
                "flag;b;e");
        c("mix-task-condition-in-else-n", k -> k.start(Branches::mixTaskConditionInElse, "n1"), "e(c(n1))",
                "flag;c;e");
        c("mix-deep-104", k -> k.start(Branches::mixDeep, "104"), "e(b(104))", "b;e");
        c("mix-deep-105", k -> k.start(Branches::mixDeep, "105"), "e(a(105))", "a;e");
        c("mix-deep-5", k -> k.start(Branches::mixDeep, "5"), "e(c(5))", "c;e");
        c("mix-deep-102", k -> k.start(Branches::mixDeep, "102"), "e(d(102))", "d;e");
        c("mix-deep-neg", k -> k.start(Branches::mixDeep, "-3"), "e(-3)", "e");
        c("mix-else-if-in-do-while", k -> k.start(Branches::mixElseIfInDoWhile, "3"), "e(c(a(b(3))))",
                "b;a;c;e");
    }

    // ---------------------------------------------------------------- the run

    /** How long a case waits for its result: {@code -Dcheck.resultTimeoutSeconds}, 60 by default. */
    static final Duration RESULT_TIMEOUT = Duration.ofSeconds(Long.getLong("check.resultTimeoutSeconds", 60));

    /**
     * The run's entries in order: each task by name, {@code throw} for the mark. Whatever plain code
     * must not draw shows as itself, so it fails the comparison: a SWITCH, a DO_WHILE, a preview,
     * an entry tagged with loops.
     */
    @SuppressWarnings("unchecked")
    static String render(List<Map<String, Object>> entries) {
        List<String> out = new ArrayList<>();
        for (Map<String, Object> e : entries == null ? List.<Map<String, Object>>of() : entries) {
            Map<String, Object> md = (Map<String, Object>) e.getOrDefault("metadata", Map.of());
            String type = (String) e.get("type");
            String step;
            if (Boolean.TRUE.equals(md.get("preview")) || md.get("previewAfter") != null) {
                step = "PREVIEW " + e.get("taskReferenceName");
            } else if ("SWITCH".equals(type) || "DO_WHILE".equals(type)) {
                step = type + " " + e.get("taskReferenceName");
            } else if ("TERMINATE".equals(type)) {
                step = "throw";
            } else {
                step = String.valueOf(e.get("name")).replaceFirst("^br_", "");
            }
            if (md.get("loops") instanceof List<?> loops && !loops.isEmpty()) {
                step += " IN LOOPS " + loops;
            }
            out.add(step);
        }
        return String.join(";", out);
    }

    // ---------------------------------------------------------------- running

    @SuppressWarnings("unchecked")
    static String run(Conductor conductor, Case k, Path dir) {
        WorkflowHandle<String> h = k.start.apply(conductor);
        String got;
        try {
            got = h.result(RESULT_TIMEOUT);
        } catch (Throwable t) {
            got = "THROW:" + t.getMessage();
        }
        Map<String, Object> wf = conductor.client().execute(
                ConductorClientRequest.builder().method(ConductorClientRequest.Method.GET).path("/workflow/" + h.workflowId())
                        .addQueryParam("includeTasks", true).build(),
                new TypeReference<Map<String, Object>>() {}).getData();
        List<String> bad = new ArrayList<>();
        String status = String.valueOf(wf.get("status"));
        if (k.want.startsWith("FAILED:")) {
            String why = String.valueOf(wf.get("reasonForIncompletion"));
            if (!"FAILED".equals(status) || !why.contains(k.want.substring(7))) {
                bad.add("want " + k.want + ", got " + status + " " + why);
            }
        } else if (!"COMPLETED".equals(status) || !k.want.equals(got)) {
            bad.add("result: want " + k.want + ", got " + status + " " + got);
        }
        List<Map<String, Object>> def = (List<Map<String, Object>>) ((Map<String, Object>) wf.get("workflowDefinition")).get("tasks");
        String ran = render(def);
        if (!k.tree.equals(ran)) {
            bad.add("run:\n        want " + k.tree + "\n        got  " + ran);
        }
        try {
            Path p = dir.resolve(k.id + ".json");
            Files.write(p, new ObjectMapper().writeValueAsBytes(wf));
            if ("COMPLETED".equals(status) || "FAILED".equals(status)) {
                DurableReplay.assertCompatible(Branches.class, p);
            }
        } catch (Throwable t) {
            bad.add("replay: " + t.getMessage());
        }
        String link = "http://localhost:5173/execution/" + h.workflowId();
        return (bad.isEmpty() ? "PASS " : "FAIL ") + link + (bad.isEmpty() ? "" : "\n      " + String.join("\n      ", bad));
    }
}
