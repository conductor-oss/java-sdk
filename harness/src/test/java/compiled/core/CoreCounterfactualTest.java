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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The recorded runs agree with the core language's rules and with no other reading of them: for
 * each rule of the interpreter and each row of the operator table, a reading that differs there
 * (the rule not kept, the operation with another result, the operation defined where the table
 * says it is not) is told apart from the rules by a compiled run of {@link CoreRows}, which this
 * test makes. A reading no such run tells apart fails the test: nothing would check that row.
 */
@Tag("server")
class CoreCounterfactualTest {

    /** The rules of the interpreter that can be left out one at a time. */
    private static final List<String> RULES = List.of("the input is checked against its type", "an answer is checked against its type",
            "a number is its value, however it is written", "the first failure at once is the run's", "a failure in turn ends the run there",
            "the arm not chosen is not evaluated", "operands are evaluated in the order written", "a part that is null is written null",
            "a result that is no record is the output's result", "on the server, what a branch computes last is found at the join");

    @Test
    void everyRuleAndOperationIsToldApartByARecordedRun() throws IOException {
        Evidence evidence = Evidence.get();
        // the runs that agree with the rules: a reading is told apart by one of these that it disagrees with
        List<Evidence.Recording> agreeing = new ArrayList<>();
        for (Evidence.Recording r : evidence.recordings) {
            Replay.Verdict v = Replay.check(r.program(), r.record(), !r.compiled()).verdict();
            if (v == Replay.Verdict.SAME || v == Replay.Verdict.SAME_BUT_LINE || v == Replay.Verdict.SAME_BUT_SPELLING) {
                agreeing.add(r);
            }
        }
        Map<String, Run.Variant> readings = new LinkedHashMap<>();
        for (String rule : RULES) {
            readings.put("rule: " + rule, new Run.Variant(rule, Map.of(), Set.of(rule)));
        }
        for (Ops.Def def : Ops.TABLE.values()) {
            Ops.Fn other = otherResult(def);
            if (other != null) {
                readings.put("operation: " + def.name() + " with another result", new Run.Variant(def.name(), Map.of(def.name(), other), Set.of()));
            }
            if (def.undefined() != null) {
                readings.put("operation: " + def.name() + " defined where " + def.undefined(),
                        new Run.Variant(def.name(), Map.of(def.name(), everywhere(def)), Set.of()));
            }
        }
        List<String> lines = new ArrayList<>();
        List<String> notShown = new ArrayList<>();
        List<String> notShownHere = new ArrayList<>();
        for (Map.Entry<String, Run.Variant> reading : readings.entrySet()) {
            int compiled = 0;
            int own = 0;
            int nativeRuns = 0;
            String example = null;
            for (Evidence.Recording r : agreeing) {
                boolean differs;
                try {
                    Replay.Verdict v = Replay.check(r.program(), r.record(), !r.compiled(), reading.getValue()).verdict();
                    differs = v == Replay.Verdict.DIFFERENT || v == Replay.Verdict.ONE_OF_THE_FAILURES;
                } catch (RuntimeException e) {
                    differs = true;
                }
                if (differs) {
                    if (r.compiled()) {
                        compiled++;
                        own += r.own() ? 1 : 0;
                    } else {
                        nativeRuns++;
                    }
                    example = example == null || r.compiled() && r.own() && !example.startsWith("core_") ? r.workflow() : example;
                }
            }
            lines.add(String.format("%-78s compiled runs %4d (made here %3d), native runs %4d%s", reading.getKey(), compiled, own, nativeRuns,
                    example == null ? "" : "  (" + example + ")"));
            if (compiled == 0) {
                notShown.add(reading.getKey());
            }
            if (own == 0) {
                notShownHere.add(reading.getKey());
            }
        }
        List<String> out = new ArrayList<>();
        out.add("readings that differ from the rules in one place, and the recorded runs that tell each apart (of " + agreeing.size() + ")");
        out.addAll(lines);
        out.add("");
        out.add("told apart by no compiled run: " + notShown.size());
        notShown.forEach(n -> out.add("  " + n));
        out.add("told apart by no compiled run made here (" + (evidence.kept ? "the suites' runs on the server are read too" : "the only runs read")
                + "): " + notShownHere.size());
        notShownHere.forEach(n -> out.add("  " + n));
        Path dir = Path.of("build/core-replay");
        Files.createDirectories(dir);
        Files.write(dir.resolve("counterfactuals.txt"), out);
        out.forEach(System.out::println);
        assertTrue(!agreeing.isEmpty(), "no recorded runs");
        // by the runs made here alone, so the test needs no other suite to have run
        assertTrue(notShownHere.isEmpty(), "readings no compiled run of CoreRows tells apart from the rules: " + notShownHere);
    }

    /** The operation with a result of the same kind that is never the right one. */
    private static Ops.Fn otherResult(Ops.Def def) {
        Ops.Fn fn = def.fn();
        return switch (def.result()) {
            case BOOL -> a -> !((Boolean) fn.apply(a));
            case INT -> a -> ((Number) fn.apply(a)).intValue() + 1;
            case DOUBLE -> a -> {
                double d = ((Number) fn.apply(a)).doubleValue();
                return Double.isNaN(d) || Double.isInfinite(d) ? 0.0 : d + 1.0;
            };
            case TEXT, TEXT_OR_NULL -> a -> fn.apply(a) + "?";
            case BOOL_OR_NULL -> a -> fn.apply(a) instanceof Boolean b ? !b : (Object) Boolean.TRUE;
            // an item of a list or a map: none where there is one, and one where there is none
            case ITEM, ITEM_OR_NULL -> a -> fn.apply(a) == null ? "?" : null;
            default -> null;
        };
    }

    /** The operation with a result where the table says it has none. */
    private static Ops.Fn everywhere(Ops.Def def) {
        Ops.Fn fn = def.fn();
        return a -> {
            try {
                return fn.apply(a);
            } catch (Ops.Fault fault) {
                return switch (def.result()) {
                    case INT -> 0;
                    case DOUBLE -> 0.0;
                    case BOOL, BOOL_OR_NULL -> false;
                    case SAME -> a[0];
                    default -> null;
                };
            }
        };
    }
}
