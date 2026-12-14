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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import tools.jackson.databind.ObjectMapper;

import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.conductoross.conductor.sdk.Conductor.task;

/**
 * Adversarial fixtures: each runs as native and as compiled with identical bodies, and the two must
 * end alike. Each class targets one place where Java and the server could disagree.
 */
@SuppressWarnings({"unlikely-arg-type", "EqualsBetweenInconvertibleTypes"})
public final class AdversarialFixtures {

    private AdversarialFixtures() {}

    public static class Tasks {
        @WorkerTask("adv_echo")
        public String echo(@InputParam("text") String text) {
            return text;
        }

        @WorkerTask("adv_count")
        public int count(@InputParam("text") String text) {
            return text == null ? -1 : text.length();
        }

        /** The value it was given and its Java type, as a worker decoding an untyped input sees it. */
        @WorkerTask("adv_show")
        public String show(@InputParam("v") Object v) {
            return v == null ? "null" : v + ":" + v.getClass().getSimpleName();
        }

        @WorkerTask("adv_names")
        public String names(@InputParam("names") List<String> names) {
            return String.valueOf(names);
        }

        @WorkerTask("adv_raw")
        @SuppressWarnings("unchecked")
        public Map<String, Object> raw(@InputParam("json") String json) throws Exception {
            return new ObjectMapper().readValue(json, Map.class);
        }
    }

    public enum Zone { EU, US }

    /** An enum whose text is not its name. */
    public enum Level {
        LOW, HIGH;

        @Override
        public String toString() {
            return name().toLowerCase(java.util.Locale.ROOT);
        }
    }

    // ------------------------------------------------------------------ null checks that short-circuit

    public static class NullOrEmpty {
        private final Tasks tasks;

        public NullOrEmpty(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_null_or_empty_native")
        public String nativeRun(@InputParam("s") String s) {
            if (s == null || s.isEmpty()) {
                return tasks.echo("blank");
            }
            return tasks.echo("got " + s);
        }

        @Workflow(name = "adv_null_or_empty", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            if (s == null || s.isEmpty()) {
                return tasks.echo("blank");
            }
            return tasks.echo("got " + s);
        }
    }

    public static class NullTernaryLength {
        private final Tasks tasks;

        public NullTernaryLength(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_null_ternary_native")
        public String nativeRun(@InputParam("s") String s) {
            int n = s == null ? 0 : s.length();
            return tasks.echo("n=" + n);
        }

        @Workflow(name = "adv_null_ternary", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            int n = s == null ? 0 : s.length();
            return tasks.echo("n=" + n);
        }
    }

    public static class GuardedDivision {
        private final Tasks tasks;

        public GuardedDivision(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_guarded_div_native")
        public String nativeRun(@InputParam("a") int a, @InputParam("b") int b) {
            if (b != 0 && a / b > 1) {
                return tasks.echo("big");
            }
            return tasks.echo("small");
        }

        @Workflow(name = "adv_guarded_div", compiled = true)
        public String compiledRun(@InputParam("a") int a, @InputParam("b") int b) {
            if (b != 0 && a / b > 1) {
                return tasks.echo("big");
            }
            return tasks.echo("small");
        }
    }

    public static class TernaryDivision {
        private final Tasks tasks;

        public TernaryDivision(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_ternary_div_native")
        public String nativeRun(@InputParam("flag") boolean flag, @InputParam("a") int a, @InputParam("b") int b) {
            int r = flag ? a / b : -1;
            return tasks.echo("r=" + r);
        }

        @Workflow(name = "adv_ternary_div", compiled = true)
        public String compiledRun(@InputParam("flag") boolean flag, @InputParam("a") int a, @InputParam("b") int b) {
            int r = flag ? a / b : -1;
            return tasks.echo("r=" + r);
        }
    }

    // ------------------------------------------------------------------ $ and ${ in text

    public static class Dollar {
        private final Tasks tasks;

        public Dollar(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_dollar_native")
        public String nativeRun(@InputParam("amount") int amount, @InputParam("who") String who) {
            return tasks.echo("Total: $" + amount + " for " + who);
        }

        @Workflow(name = "adv_dollar", compiled = true)
        public String compiledRun(@InputParam("amount") int amount, @InputParam("who") String who) {
            return tasks.echo("Total: $" + amount + " for " + who);
        }
    }

    public static class EscapedValue {
        private final Tasks tasks;

        public EscapedValue(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_escaped_value_native")
        public String nativeRun(@InputParam("text") String text) {
            return tasks.echo("[" + text + "]");
        }

        @Workflow(name = "adv_escaped_value", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            return tasks.echo("[" + text + "]");
        }
    }

    public static class ThrowPlaceholder {
        private final Tasks tasks;

        public ThrowPlaceholder(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_throw_placeholder_native")
        public String nativeRun(@InputParam("n") int n) {
            if (n > 1) {
                throw new IllegalStateException("missing ${config} for this run");
            }
            return tasks.echo("ok");
        }

        @Workflow(name = "adv_throw_placeholder", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            if (n > 1) {
                throw new IllegalStateException("missing ${config} for this run");
            }
            return tasks.echo("ok");
        }
    }

    /** A constant that reads like a server expression, compared in a decision. */
    public static class PlaceholderWorkflow {
        private final Tasks tasks;

        public PlaceholderWorkflow(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_placeholder_workflow_native")
        public String nativeRun(@InputParam("text") String text) {
            if (text.equals("${workflow.input.text}")) {
                return tasks.echo("placeholder");
            }
            return tasks.echo("plain");
        }

        @Workflow(name = "adv_placeholder_workflow", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            if (text.equals("${workflow.input.text}")) {
                return tasks.echo("placeholder");
            }
            return tasks.echo("plain");
        }
    }

    /** Not hosted: the server refuses its compiled definition (see AdversarialTest). */
    public static class PlaceholderCompare {
        private final Tasks tasks;

        public PlaceholderCompare(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_placeholder_compare_native")
        public String nativeRun(@InputParam("text") String text) {
            if (text.equals("${user}")) {
                return tasks.echo("placeholder");
            }
            return tasks.echo("plain");
        }

        @Workflow(name = "adv_placeholder_compare", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            if (text.equals("${user}")) {
                return tasks.echo("placeholder");
            }
            return tasks.echo("plain");
        }
    }

    // ------------------------------------------------------------------ numbers written as text

    public static class ConcatEquals {
        private final Tasks tasks;

        public ConcatEquals(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_concat_equals_native")
        public String nativeRun(@InputParam("n") int n) {
            String s = "" + n;
            if (s.equals("5")) {
                return tasks.echo("five");
            }
            return tasks.echo("other");
        }

        @Workflow(name = "adv_concat_equals", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            String s = "" + n;
            if (s.equals("5")) {
                return tasks.echo("five");
            }
            return tasks.echo("other");
        }
    }

    public static class ValueOfLength {
        private final Tasks tasks;

        public ValueOfLength(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_valueof_length_native")
        public String nativeRun(@InputParam("n") int n) {
            String s = String.valueOf(n);
            if (s.length() > 2) {
                return tasks.echo("long");
            }
            return tasks.echo("short");
        }

        @Workflow(name = "adv_valueof_length", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            String s = String.valueOf(n);
            if (s.length() > 2) {
                return tasks.echo("long");
            }
            return tasks.echo("short");
        }
    }

    public static class WidenToDouble {
        private final Tasks tasks;

        public WidenToDouble(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_widen_double_native")
        public String nativeRun(@InputParam("n") int n) {
            double d = n;
            return tasks.echo("d=" + d);
        }

        @Workflow(name = "adv_widen_double", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            double d = n;
            return tasks.echo("d=" + d);
        }
    }

    public static class DoubleIntValue {
        private final Tasks tasks;

        public DoubleIntValue(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_double_intvalue_native")
        public String nativeRun(@InputParam("score") Double score) {
            int bucket = score.intValue();
            if (bucket == 2) {
                return tasks.echo("two");
            }
            return tasks.echo("bucket=" + bucket);
        }

        @Workflow(name = "adv_double_intvalue", compiled = true)
        public String compiledRun(@InputParam("score") Double score) {
            int bucket = score.intValue();
            if (bucket == 2) {
                return tasks.echo("two");
            }
            return tasks.echo("bucket=" + bucket);
        }
    }

    public static class InlineDouble {
        @Workflow(name = "adv_inline_double_native")
        public String nativeRun(@InputParam("rate") double rate) {
            return task("adv_show").input("v", rate * 2).as(String.class);
        }

        @Workflow(name = "adv_inline_double", compiled = true)
        public String compiledRun(@InputParam("rate") double rate) {
            return task("adv_show").input("v", rate * 2).as(String.class);
        }
    }

    public static class PhiDouble {
        private final Tasks tasks;

        public PhiDouble(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_phi_double_native")
        public String nativeRun(@InputParam("flag") boolean flag, @InputParam("rate") double rate) {
            double d;
            if (flag) {
                tasks.echo("doubling");
                d = rate * 2;
            } else {
                d = rate;
            }
            return tasks.echo("d=" + d);
        }

        @Workflow(name = "adv_phi_double", compiled = true)
        public String compiledRun(@InputParam("flag") boolean flag, @InputParam("rate") double rate) {
            double d;
            if (flag) {
                tasks.echo("doubling");
                d = rate * 2;
            } else {
                d = rate;
            }
            return tasks.echo("d=" + d);
        }
    }

    public static class NumberResult {
        @Workflow(name = "adv_number_result_native")
        public Number nativeRun(@InputParam("rate") double rate) {
            return rate * 2;
        }

        @Workflow(name = "adv_number_result", compiled = true)
        public Number compiledRun(@InputParam("rate") double rate) {
            return rate * 2;
        }
    }

    // ------------------------------------------------------------------ enums and equality

    public static class EnumToString {
        private final Tasks tasks;

        public EnumToString(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_enum_tostring_native")
        public String nativeRun(@InputParam("level") Level level) {
            return tasks.echo("level " + level);
        }

        @Workflow(name = "adv_enum_tostring", compiled = true)
        public String compiledRun(@InputParam("level") Level level) {
            return tasks.echo("level " + level);
        }
    }

    public static class EnumEqualsString {
        private final Tasks tasks;

        public EnumEqualsString(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_enum_equals_string_native")
        public String nativeRun(@InputParam("zone") Zone zone) {
            if (zone.equals("EU")) {
                return tasks.echo("eu");
            }
            return tasks.echo("not eu");
        }

        @Workflow(name = "adv_enum_equals_string", compiled = true)
        public String compiledRun(@InputParam("zone") Zone zone) {
            if (zone.equals("EU")) {
                return tasks.echo("eu");
            }
            return tasks.echo("not eu");
        }
    }

    public static class StringEqualsEnum {
        private final Tasks tasks;

        public StringEqualsEnum(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_string_equals_enum_native")
        public String nativeRun(@InputParam("zone") Zone zone) {
            if ("EU".equals(zone)) {
                return tasks.echo("eu");
            }
            return tasks.echo("not eu");
        }

        @Workflow(name = "adv_string_equals_enum", compiled = true)
        public String compiledRun(@InputParam("zone") Zone zone) {
            if ("EU".equals(zone)) {
                return tasks.echo("eu");
            }
            return tasks.echo("not eu");
        }
    }

    public static class MixedEquals {
        private final Tasks tasks;

        public MixedEquals(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_mixed_equals_native")
        public String nativeRun(@InputParam("n") int n) {
            if (Objects.equals(n, 2.0)) {
                return tasks.echo("eq");
            }
            return tasks.echo("ne");
        }

        @Workflow(name = "adv_mixed_equals", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            if (Objects.equals(n, 2.0)) {
                return tasks.echo("eq");
            }
            return tasks.echo("ne");
        }
    }

    public static class CharSwitchOn {
        private final Tasks tasks;

        public CharSwitchOn(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_char_switchon_native")
        public String nativeRun(@InputParam("grade") char grade) {
            return switchOn("grade", grade)
                    .when("A", () -> tasks.echo("top"))
                    .otherwise(() -> tasks.echo("rest"))
                    .get();
        }

        @Workflow(name = "adv_char_switchon", compiled = true)
        public String compiledRun(@InputParam("grade") char grade) {
            return switchOn("grade", grade)
                    .when("A", () -> tasks.echo("top"))
                    .otherwise(() -> tasks.echo("rest"))
                    .get();
        }
    }

    // ------------------------------------------------------------------ collections and untyped input

    public static class ListOfNull {
        private final Tasks tasks;

        public ListOfNull(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_list_of_null_native")
        public String nativeRun(@InputParam("name") String name) {
            return tasks.names(List.of("a", name));
        }

        @Workflow(name = "adv_list_of_null", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            return tasks.names(List.of("a", name));
        }
    }

    public static class MapInput {
        private final Tasks tasks;

        public MapInput(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_map_input_native")
        public String nativeRun(Map<String, Integer> scores) {
            int a = scores.get("a");
            if (a > 1) {
                return tasks.echo("big " + a);
            }
            return tasks.echo("small " + a);
        }

        @Workflow(name = "adv_map_input", compiled = true)
        public String compiledRun(Map<String, Integer> scores) {
            int a = scores.get("a");
            if (a > 1) {
                return tasks.echo("big " + a);
            }
            return tasks.echo("small " + a);
        }
    }

    public static class CastInput {
        private final Tasks tasks;

        public CastInput(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_cast_input_native")
        public String nativeRun(Map<String, Object> in) {
            String name = (String) in.get("name");
            return tasks.echo("Hello " + name);
        }

        @Workflow(name = "adv_cast_input", compiled = true)
        public String compiledRun(Map<String, Object> in) {
            String name = (String) in.get("name");
            return tasks.echo("Hello " + name);
        }
    }

    public static class MapNullReturn {
        private final Tasks tasks;

        public MapNullReturn(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_map_null_return_native")
        public Map<String, Object> nativeRun(@InputParam("name") String name) {
            Map<String, Object> m = new HashMap<>();
            m.put("name", tasks.echo(name));
            m.put("note", null);
            return m;
        }

        @Workflow(name = "adv_map_null_return", compiled = true)
        public Map<String, Object> compiledRun(@InputParam("name") String name) {
            Map<String, Object> m = new HashMap<>();
            m.put("name", tasks.echo(name));
            m.put("note", null);
            return m;
        }
    }

    public static class BackslashKey {
        private final Tasks tasks;

        public BackslashKey(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_backslash_key_native")
        public String nativeRun(Map<String, String> m) {
            return tasks.echo("v=" + m.get("a\\b") + " w=" + m.get("it's"));
        }

        @Workflow(name = "adv_backslash_key", compiled = true)
        public String compiledRun(Map<String, String> m) {
            return tasks.echo("v=" + m.get("a\\b") + " w=" + m.get("it's"));
        }
    }

    // ------------------------------------------------------------------ batch 2: lambdas, names, aliasing

    public record Basket(String owner, List<String> items) {}

    public record Person(String name, String tier) {}

    public record Holder(String id, Person person) {}

    public enum Outcome { ok, fail }

    /** A record holding a list the code changes after making the record. */
    public static class RecordAlias {
        @Workflow(name = "adv_record_alias_native")
        public String nativeRun(@InputParam("item") String item) {
            List<String> items = new java.util.ArrayList<>();
            Basket basket = new Basket("ana", items);
            items.add(item);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_record_alias", compiled = true)
        public String compiledRun(@InputParam("item") String item) {
            List<String> items = new java.util.ArrayList<>();
            Basket basket = new Basket("ana", items);
            items.add(item);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class HeldListReadAfterAnIf {
        @Workflow(name = "adv_held_list_read_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            if (n > 3) {
                task("adv_echo").input("text", "big").as(String.class);
            } else {
                task("adv_count").input("text", "small").as(Integer.class);
            }
            task("adv_names").input("names", items).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_held_list_read", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            if (n > 3) {
                task("adv_echo").input("text", "big").as(String.class);
            } else {
                task("adv_count").input("text", "small").as(Integer.class);
            }
            task("adv_names").input("names", items).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class HeldListChangedAfterADecision {
        @Workflow(name = "adv_held_list_changed_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            String label = n > 3 ? "big" : "small";
            items.add(label);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_held_list_changed", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            String label = n > 3 ? "big" : "small";
            items.add(label);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class FieldArms {
        private String label;

        @Workflow(name = "adv_field_arms_native")
        public String nativeRun(@InputParam("n") int n) {
            if (n > 3) {
                this.label = "big";
            } else {
                this.label = "small";
            }
            return task("adv_echo").input("text", this.label).as(String.class);
        }

        @Workflow(name = "adv_field_arms", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            if (n > 3) {
                this.label = "big";
            } else {
                this.label = "small";
            }
            return task("adv_echo").input("text", this.label).as(String.class);
        }
    }

    public static class FieldSwitch {
        private String label;

        @Workflow(name = "adv_field_switch_native")
        public String nativeRun(@InputParam("n") int n) {
            switch (n) {
                case 1:
                    this.label = "one";
                    break;
                case 2:
                    this.label = "two";
                    break;
                default:
                    this.label = "five";
            }
            return task("adv_echo").input("text", this.label).as(String.class);
        }

        @Workflow(name = "adv_field_switch", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            switch (n) {
                case 1:
                    this.label = "one";
                    break;
                case 2:
                    this.label = "two";
                    break;
                default:
                    this.label = "five";
            }
            return task("adv_echo").input("text", this.label).as(String.class);
        }
    }

    public static class FieldGlueMerge {
        private String label;

        @Workflow(name = "adv_field_glue_merge_native")
        public String nativeRun(@InputParam("text") String text) {
            if (text.matches("a.*")) {
                this.label = "a";
            } else {
                this.label = "b";
            }
            task("adv_echo").input("text", this.label).as(String.class);
            return task("adv_echo").input("text", this.label).as(String.class);
        }

        @Workflow(name = "adv_field_glue_merge", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            if (text.matches("a.*")) {
                this.label = "a";
            } else {
                this.label = "b";
            }
            task("adv_echo").input("text", this.label).as(String.class);
            return task("adv_echo").input("text", this.label).as(String.class);
        }
    }

    public static class FieldLaterArm {
        private String label;

        @Workflow(name = "adv_field_later_arm_native")
        public String nativeRun(@InputParam("n") int n) {
            if (n > 3) {
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                task("adv_echo").input("text", "y").as(String.class);
                this.label = "late";
            }
            return task("adv_show").input("v", this.label).as(String.class);
        }

        @Workflow(name = "adv_field_later_arm", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            if (n > 3) {
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                task("adv_echo").input("text", "y").as(String.class);
                this.label = "late";
            }
            return task("adv_show").input("v", this.label).as(String.class);
        }
    }

    public static class FieldList {
        private List<String> items;

        @Workflow(name = "adv_field_list_native")
        public String nativeRun(@InputParam("n") int n) {
            this.items = new java.util.ArrayList<>();
            this.items.add("a");
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            task("adv_echo").input("text", s).as(String.class);
            return task("adv_names").input("names", this.items).as(String.class);
        }

        @Workflow(name = "adv_field_list", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            this.items = new java.util.ArrayList<>();
            this.items.add("a");
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            task("adv_echo").input("text", s).as(String.class);
            return task("adv_names").input("names", this.items).as(String.class);
        }
    }

    public static class FieldAliasAfterSilent {
        private List<String> items;

        @Workflow(name = "adv_field_alias_silent_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> t = new java.util.ArrayList<>();
            t.add("a");
            this.items = t;
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            t.add("z");
            task("adv_echo").input("text", s).as(String.class);
            return task("adv_names").input("names", this.items).as(String.class);
        }

        @Workflow(name = "adv_field_alias_silent", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> t = new java.util.ArrayList<>();
            t.add("a");
            this.items = t;
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            t.add("z");
            task("adv_echo").input("text", s).as(String.class);
            return task("adv_names").input("names", this.items).as(String.class);
        }
    }

    public static class FieldAliasAfterCalls {
        private List<String> items;

        @Workflow(name = "adv_field_alias_calls_native")
        public String nativeRun(@InputParam("n") int n) {
            this.items = new java.util.ArrayList<>();
            this.items.add("a");
            List<String> t = this.items;
            if (n > 3) {
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                task("adv_count").input("text", "y").as(Integer.class);
            }
            t.add("z");
            task("adv_echo").input("text", "after").as(String.class);
            return task("adv_names").input("names", this.items).as(String.class);
        }

        @Workflow(name = "adv_field_alias_calls", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            this.items = new java.util.ArrayList<>();
            this.items.add("a");
            List<String> t = this.items;
            if (n > 3) {
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                task("adv_count").input("text", "y").as(Integer.class);
            }
            t.add("z");
            task("adv_echo").input("text", "after").as(String.class);
            return task("adv_names").input("names", this.items).as(String.class);
        }
    }

    public static class ListAddAll {
        @Workflow(name = "adv_list_add_all_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            boolean changed = java.util.Collections.addAll(items, "a", name);
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "changed " + changed;
        }

        @Workflow(name = "adv_list_add_all", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            boolean changed = java.util.Collections.addAll(items, "a", name);
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "changed " + changed;
        }
    }

    public static class ListHelper {
        static boolean fill(List<String> out, String name) {
            out.add("a");
            out.add(name);
            return true;
        }

        @Workflow(name = "adv_list_helper_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            boolean ok = fill(items, name);
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "ok " + ok;
        }

        @Workflow(name = "adv_list_helper", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            boolean ok = fill(items, name);
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "ok " + ok;
        }
    }

    public static class ListLambda {
        @Workflow(name = "adv_list_lambda_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            java.util.Collections.nCopies(n, "x").forEach(x -> items.add(x));
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return items.isEmpty() ? "none" : "some";
        }

        @Workflow(name = "adv_list_lambda", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            java.util.Collections.nCopies(n, "x").forEach(x -> items.add(x));
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return items.isEmpty() ? "none" : "some";
        }
    }

    public static class ListReplaceAll {
        @Workflow(name = "adv_list_replace_all_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            boolean replaced = java.util.Collections.replaceAll(items, "a", "z");
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "replaced " + replaced;
        }

        @Workflow(name = "adv_list_replace_all", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            boolean replaced = java.util.Collections.replaceAll(items, "a", "z");
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "replaced " + replaced;
        }
    }

    public static class ListConstructor {
        public static class Filler {
            public Filler(List<String> out, String name) {
                out.add("a");
                out.add(name);
            }
        }

        @Workflow(name = "adv_list_constructor_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            new Filler(items, name);
            task("adv_names").input("names", items).as(String.class);
            return task("adv_names").input("names", items).as(String.class);
        }

        @Workflow(name = "adv_list_constructor", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            new Filler(items, name);
            task("adv_names").input("names", items).as(String.class);
            return task("adv_names").input("names", items).as(String.class);
        }
    }

    public static class ListLambdaArg {
        @Workflow(name = "adv_list_lambda_arg_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            java.util.function.Consumer<List<String>> clear = l -> l.clear();
            clear.accept(items);
            task("adv_names").input("names", items).as(String.class);
            return task("adv_names").input("names", items).as(String.class);
        }

        @Workflow(name = "adv_list_lambda_arg", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            java.util.function.Consumer<List<String>> clear = l -> l.clear();
            clear.accept(items);
            task("adv_names").input("names", items).as(String.class);
            return task("adv_names").input("names", items).as(String.class);
        }
    }

    public static class ListReadOnly {
        @Workflow(name = "adv_list_read_only_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            String joined = String.join(",", items);
            task("adv_names").input("names", items).as(String.class);
            task("adv_echo").input("text", joined).as(String.class);
            return task("adv_names").input("names", items).as(String.class);
        }

        @Workflow(name = "adv_list_read_only", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            String joined = String.join(",", items);
            task("adv_names").input("names", items).as(String.class);
            task("adv_echo").input("text", joined).as(String.class);
            return task("adv_names").input("names", items).as(String.class);
        }
    }

    public static class ListInsideAList {
        static boolean grow(List<List<String>> lists, String name) {
            return lists.get(0).add(name);
        }

        @Workflow(name = "adv_list_inside_a_list_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            List<List<String>> lists = new java.util.ArrayList<>();
            lists.add(items);
            boolean grown = grow(lists, name);
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "grown " + grown;
        }

        @Workflow(name = "adv_list_inside_a_list", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            List<List<String>> lists = new java.util.ArrayList<>();
            lists.add(items);
            boolean grown = grow(lists, name);
            task("adv_names").input("names", items).as(String.class);
            task("adv_names").input("names", items).as(String.class);
            return "grown " + grown;
        }
    }

    public static class MapHelper {
        static boolean fill(Map<String, Object> out, String name) {
            return out.put("name", name) == null;
        }

        @Workflow(name = "adv_map_helper_native")
        public String nativeRun(@InputParam("name") String name) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            boolean added = fill(m, name);
            task("adv_show").input("v", m).as(String.class);
            task("adv_show").input("v", m).as(String.class);
            return "added " + added;
        }

        @Workflow(name = "adv_map_helper", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            boolean added = fill(m, name);
            task("adv_show").input("v", m).as(String.class);
            task("adv_show").input("v", m).as(String.class);
            return "added " + added;
        }
    }

    public static class ListHeldEscape {
        @Workflow(name = "adv_list_held_escape_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            java.util.Collections.addAll(items, name);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_list_held_escape", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            java.util.Collections.addAll(items, name);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class HeldInOneArm {
        @Workflow(name = "adv_held_in_one_arm_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            if (n > 3) {
                task("adv_show").input("v", new Basket("ana", items)).as(String.class);
            } else {
                task("adv_echo").input("text", "small").as(String.class);
            }
            return task("adv_names").input("names", items).as(String.class);
        }

        @Workflow(name = "adv_held_in_one_arm", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            if (n > 3) {
                task("adv_show").input("v", new Basket("ana", items)).as(String.class);
            } else {
                task("adv_echo").input("text", "small").as(String.class);
            }
            return task("adv_names").input("names", items).as(String.class);
        }
    }

    public static class NestedHeldGrown {
        @Workflow(name = "adv_nested_held_grown_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> inner = new java.util.ArrayList<>();
            inner.add("a");
            Basket basket = new Basket("ana", inner);
            List<List<String>> outer = new java.util.ArrayList<>();
            outer.add(inner);
            grow(outer, name);
            task("adv_echo").input("text", name).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_nested_held_grown", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> inner = new java.util.ArrayList<>();
            inner.add("a");
            Basket basket = new Basket("ana", inner);
            List<List<String>> outer = new java.util.ArrayList<>();
            outer.add(inner);
            grow(outer, name);
            task("adv_echo").input("text", name).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class HeldReadInACase {
        @Workflow(name = "adv_held_read_in_a_case_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            String picked = switchOn("pick", name).when("bob", () -> task("adv_names").input("names", items).as(String.class))
                    .otherwise(() -> task("adv_echo").input("text", "other").as(String.class)).get();
            return picked + task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_held_read_in_a_case", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            Basket basket = new Basket("ana", items);
            String picked = switchOn("pick", name).when("bob", () -> task("adv_names").input("names", items).as(String.class))
                    .otherwise(() -> task("adv_echo").input("text", "other").as(String.class)).get();
            return picked + task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class HeldLoggedAndRead {
        @Workflow(name = "adv_held_logged_and_read_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            Basket basket = new Basket("ana", items);
            System.out.println(items);
            String joined = task("adv_echo").input("text", String.join(",", items)).as(String.class);
            String copied = task("adv_names").input("names", new java.util.ArrayList<>(items)).as(String.class);
            return joined + copied + task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_held_logged_and_read", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> items = new java.util.ArrayList<>();
            items.add("a");
            items.add(name);
            Basket basket = new Basket("ana", items);
            System.out.println(items);
            String joined = task("adv_echo").input("text", String.join(",", items)).as(String.class);
            String copied = task("adv_names").input("names", new java.util.ArrayList<>(items)).as(String.class);
            return joined + copied + task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class CopiedFromThenFilled {
        @Workflow(name = "adv_copied_from_then_filled_native")
        public String nativeRun(@InputParam("name") String name) {
            List<String> extra = new java.util.ArrayList<>();
            extra.add("a");
            List<String> all = new java.util.ArrayList<>();
            all.addAll(extra);
            grow(List.of(extra), name);
            return task("adv_names").input("names", extra).as(String.class) + all.size();
        }

        @Workflow(name = "adv_copied_from_then_filled", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            List<String> extra = new java.util.ArrayList<>();
            extra.add("a");
            List<String> all = new java.util.ArrayList<>();
            all.addAll(extra);
            grow(List.of(extra), name);
            return task("adv_names").input("names", extra).as(String.class) + all.size();
        }
    }

    static void grow(List<List<String>> outer, String name) {
        outer.get(0).add(name);
    }

    public static class CatchBreaks {
        @Workflow(name = "adv_catch_breaks_native")
        public String nativeRun(@InputParam("s") String s) {
            done: {
                try {
                    Integer.parseInt(s);
                } catch (NumberFormatException e) {
                    break done;
                }
                task("adv_echo").input("text", "parsed").as(String.class);
            }
            return task("adv_echo").input("text", "end").as(String.class);
        }

        @Workflow(name = "adv_catch_breaks", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            done: {
                try {
                    Integer.parseInt(s);
                } catch (NumberFormatException e) {
                    break done;
                }
                task("adv_echo").input("text", "parsed").as(String.class);
            }
            return task("adv_echo").input("text", "end").as(String.class);
        }
    }

    public static class FinallyReturns {
        @Workflow(name = "adv_finally_returns_native")
        public String nativeRun(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } finally {
                if (s.isEmpty()) {
                    return "empty";
                }
            }
            return task("adv_echo").input("text", "v" + v).as(String.class);
        }

        @Workflow(name = "adv_finally_returns", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } finally {
                if (s.isEmpty()) {
                    return "empty";
                }
            }
            return task("adv_echo").input("text", "v" + v).as(String.class);
        }
    }

    public static class CastRethrow {
        @Workflow(name = "adv_cast_rethrow_native")
        public String nativeRun(@InputParam("s") String s) {
            int v = 0;
            try {
                v = 10 / Integer.parseInt(s);
            } catch (RuntimeException e) {
                throw (IllegalArgumentException) e;
            }
            return task("adv_echo").input("text", "v" + v).as(String.class);
        }

        @Workflow(name = "adv_cast_rethrow", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            int v = 0;
            try {
                v = 10 / Integer.parseInt(s);
            } catch (RuntimeException e) {
                throw (IllegalArgumentException) e;
            }
            return task("adv_echo").input("text", "v" + v).as(String.class);
        }
    }

    public static class HeldListArmsChangeThenRead {
        @Workflow(name = "adv_held_arms_read_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            Basket basket;
            if (n > 3) {
                items.add("big");
                basket = new Basket("ana", items);
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                items.add("small");
                basket = new Basket("bob", items);
                task("adv_count").input("text", "y").as(Integer.class);
            }
            task("adv_names").input("names", items).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_held_arms_read", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            Basket basket;
            if (n > 3) {
                items.add("big");
                basket = new Basket("ana", items);
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                items.add("small");
                basket = new Basket("bob", items);
                task("adv_count").input("text", "y").as(Integer.class);
            }
            task("adv_names").input("names", items).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    public static class HeldListArmsChangeThenChange {
        @Workflow(name = "adv_held_arms_change_native")
        public String nativeRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            Basket basket;
            if (n > 3) {
                items.add("big");
                basket = new Basket("ana", items);
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                items.add("small");
                basket = new Basket("bob", items);
                task("adv_count").input("text", "y").as(Integer.class);
            }
            items.add("z");
            task("adv_names").input("names", items).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }

        @Workflow(name = "adv_held_arms_change", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            List<String> items = new java.util.ArrayList<>();
            Basket basket;
            if (n > 3) {
                items.add("big");
                basket = new Basket("ana", items);
                task("adv_echo").input("text", "x").as(String.class);
            } else {
                items.add("small");
                basket = new Basket("bob", items);
                task("adv_count").input("text", "y").as(Integer.class);
            }
            items.add("z");
            task("adv_names").input("names", items).as(String.class);
            return task("adv_show").input("v", basket).as(String.class);
        }
    }

    /** A task whose name has a dot, as namespaced task names do. */
    public static class DottedTask {
        private final DotTasks tasks;

        public DottedTask(DotTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_dotted_native")
        public String nativeRun(@InputParam("text") String text) {
            String a = tasks.dotted(text);
            return tasks.dotted(a + "!");
        }

        @Workflow(name = "adv_dotted", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String a = tasks.dotted(text);
            return tasks.dotted(a + "!");
        }
    }

    public static class DotTasks {
        @WorkerTask("adv.dotted")
        public String dotted(@InputParam("text") String text) {
            return "<" + text + ">";
        }
    }

    /** A task given the reference name "workflow", then a decision only Java makes. */
    public static class RefWorkflow {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");

        @Workflow(name = "adv_ref_workflow_native")
        public String nativeRun(@InputParam("text") String text) {
            String first = task("adv_echo").ref("workflow").input("text", "first").as(String.class);
            if (CODE.matcher(text).find()) {
                return task("adv_echo").input("text", first + " code").as(String.class);
            }
            return task("adv_echo").input("text", first + " none").as(String.class);
        }

        @Workflow(name = "adv_ref_workflow", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String first = task("adv_echo").ref("workflow").input("text", "first").as(String.class);
            if (CODE.matcher(text).find()) {
                return task("adv_echo").input("text", first + " code").as(String.class);
            }
            return task("adv_echo").input("text", first + " none").as(String.class);
        }
    }

    /** A method reference to a task, called through the interface. */
    public static class MethodRefCall {
        private final Tasks tasks;

        public MethodRefCall(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_method_ref_native")
        public String nativeRun(@InputParam("name") String name) {
            java.util.function.Function<String, String> f = tasks::echo;
            return f.apply("hi " + name);
        }

        @Workflow(name = "adv_method_ref", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            java.util.function.Function<String, String> f = tasks::echo;
            return f.apply("hi " + name);
        }
    }

    /** A lambda that calls a task, handed to a JDK method. */
    public static class OptionalMap {
        private final Tasks tasks;

        public OptionalMap(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_optional_map_native")
        public String nativeRun(@InputParam("name") String name) {
            return java.util.Optional.ofNullable(name).map(n -> tasks.echo("hi " + n)).orElse("anonymous");
        }

        @Workflow(name = "adv_optional_map", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            return java.util.Optional.ofNullable(name).map(n -> tasks.echo("hi " + n)).orElse("anonymous");
        }
    }

    /** A null check on a record's component before reading through it. */
    public static class NestedNullCheck {
        private final Tasks tasks;

        public NestedNullCheck(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_nested_null_native")
        public String nativeRun(Holder holder) {
            if (holder.person() != null && holder.person().tier().equals("gold")) {
                return tasks.echo("vip " + holder.id());
            }
            return tasks.echo("regular " + holder.id());
        }

        @Workflow(name = "adv_nested_null", compiled = true)
        public String compiledRun(Holder holder) {
            if (holder.person() != null && holder.person().tier().equals("gold")) {
                return tasks.echo("vip " + holder.id());
            }
            return tasks.echo("regular " + holder.id());
        }
    }

    /** Narrowing unboxing: byteValue of an Integer. */
    public static class NarrowingUnbox {
        private final Tasks tasks;

        public NarrowingUnbox(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_narrowing_unbox_native")
        public String nativeRun(@InputParam("n") Integer n) {
            byte b = n.byteValue();
            return tasks.echo("b=" + b);
        }

        @Workflow(name = "adv_narrowing_unbox", compiled = true)
        public String compiledRun(@InputParam("n") Integer n) {
            byte b = n.byteValue();
            return tasks.echo("b=" + b);
        }
    }

    /** An enum constant named like the compiler's own failure case. */
    public static class EnumFailCase {
        private final Tasks tasks;

        public EnumFailCase(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_enum_fail_native")
        public String nativeRun(@InputParam("o") Outcome o) {
            return switch (o) {
                case ok -> tasks.echo("fine");
                case fail -> tasks.echo("broken");
            };
        }

        @Workflow(name = "adv_enum_fail", compiled = true)
        public String compiledRun(@InputParam("o") Outcome o) {
            return switch (o) {
                case ok -> tasks.echo("fine");
                case fail -> tasks.echo("broken");
            };
        }
    }

    // ------------------------------------------------------------------ batch 2: expected to match (coverage)

    public static class Coverage {
        private static int calls;
        private final Tasks tasks;

        public Coverage(Tasks tasks) {
            this.tasks = tasks;
        }

        private static String label(int n) {
            return n > 1 ? "many" : "one";
        }

        @Workflow(name = "adv_coverage_native")
        public String nativeRun(@InputParam("s") String s, @InputParam("n") int n, @InputParam("c") char c, @InputParam("id") long id) {
            java.util.function.Supplier<String> twice = () -> tasks.echo("lambda " + n);
            String l1 = twice.get();
            String l2 = twice.get();
            Integer a = n;
            Integer b = n;
            String same = a == b ? "same" : "different";
            int parsed;
            try {
                parsed = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                parsed = -1;
            }
            String sign = n > 0 ? "pos" : n < 0 ? "neg" : null;
            int code = c + 1;
            String r = tasks.echo(same + " " + parsed + " " + label(n) + " " + l1 + "/" + l2 + " " + sign + " " + (c == 'x')
                    + " " + code + " id=" + id);
            if (Integer.parseInt(s) > 3) {
                return tasks.echo(r + " big");
            }
            return tasks.echo(r + " small " + s.charAt(2));
        }

        @Workflow(name = "adv_coverage", compiled = true)
        public String compiledRun(@InputParam("s") String s, @InputParam("n") int n, @InputParam("c") char c, @InputParam("id") long id) {
            java.util.function.Supplier<String> twice = () -> tasks.echo("lambda " + n);
            String l1 = twice.get();
            String l2 = twice.get();
            Integer a = n;
            Integer b = n;
            String same = a == b ? "same" : "different";
            int parsed;
            try {
                parsed = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                parsed = -1;
            }
            String sign = n > 0 ? "pos" : n < 0 ? "neg" : null;
            int code = c + 1;
            String r = tasks.echo(same + " " + parsed + " " + label(n) + " " + l1 + "/" + l2 + " " + sign + " " + (c == 'x')
                    + " " + code + " id=" + id);
            if (Integer.parseInt(s) > 3) {
                return tasks.echo(r + " big");
            }
            return tasks.echo(r + " small " + s.charAt(2));
        }
    }

    // ------------------------------------------------------------------ batch 3: glue frontiers, effects, statics

    /** A decision only Java makes, then a call made inside a lambda. */
    public static class GlueThenLambda {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final Tasks tasks;

        public GlueThenLambda(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_glue_then_lambda_native")
        public String nativeRun(@InputParam("text") String text) {
            String kind = CODE.matcher(text).find() ? "code" : "plain";
            java.util.function.Supplier<String> say = () -> tasks.echo("kind " + kind);
            return say.get();
        }

        @Workflow(name = "adv_glue_then_lambda", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String kind = CODE.matcher(text).find() ? "code" : "plain";
            java.util.function.Supplier<String> say = () -> tasks.echo("kind " + kind);
            return say.get();
        }
    }

    /** Not hosted: refused, with an internal exception as the reason (see the report). */
    public static class GlueThenSwitchOn {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final Tasks tasks;

        public GlueThenSwitchOn(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_glue_then_switchon", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String kind = CODE.matcher(text).find() ? "code" : "plain";
            return switchOn("kind", kind)
                    .when("code", () -> tasks.echo("has code"))
                    .otherwise(() -> tasks.echo("no code"))
                    .get();
        }
    }

    /** A lambda called in one arm and again after the arms meet, then a decision only Java makes. */
    public static class LambdaSiteCount {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final Tasks tasks;

        public LambdaSiteCount(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_lambda_site_count_native")
        public String nativeRun(@InputParam("flag") boolean flag, @InputParam("text") String text) {
            java.util.function.Supplier<String> hello = () -> tasks.echo("hello");
            if (flag) {
                hello.get();
            }
            String h = hello.get();
            if (CODE.matcher(text).find()) {
                return tasks.echo(h + " code");
            }
            return tasks.echo(h + " none");
        }

        @Workflow(name = "adv_lambda_site_count", compiled = true)
        public String compiledRun(@InputParam("flag") boolean flag, @InputParam("text") String text) {
            java.util.function.Supplier<String> hello = () -> tasks.echo("hello");
            if (flag) {
                hello.get();
            }
            String h = hello.get();
            if (CODE.matcher(text).find()) {
                return tasks.echo(h + " code");
            }
            return tasks.echo(h + " none");
        }
    }

    /** A validation helper that throws: its value is never used. */
    public static class VoidValidator {
        private final Tasks tasks;

        public VoidValidator(Tasks tasks) {
            this.tasks = tasks;
        }

        private static void requirePositive(int n) {
            if (n <= 0) {
                throw new IllegalArgumentException("n must be positive, was " + n);
            }
        }

        @Workflow(name = "adv_void_validator_native")
        public String nativeRun(@InputParam("n") int n) {
            requirePositive(n);
            return tasks.echo("n=" + n);
        }

        @Workflow(name = "adv_void_validator", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            requirePositive(n);
            return tasks.echo("n=" + n);
        }
    }

    /** A JDK call used only to validate: its result is dropped. */
    public static class UnusedParse {
        private final Tasks tasks;

        public UnusedParse(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_unused_parse_native")
        public String nativeRun(@InputParam("s") String s) {
            Integer.parseInt(s);
            return tasks.echo("valid " + s);
        }

        @Workflow(name = "adv_unused_parse", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            Integer.parseInt(s);
            return tasks.echo("valid " + s);
        }
    }

    /** A value only Java computes, which throws, used after a task call. */
    public static class LateThrow {
        private final Tasks tasks;

        public LateThrow(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_late_throw_native")
        public String nativeRun(@InputParam("s") String s) {
            int v = Integer.parseInt(s);
            String before = tasks.echo("before");
            return tasks.echo(before + " " + v);
        }

        @Workflow(name = "adv_late_throw", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            int v = Integer.parseInt(s);
            String before = tasks.echo("before");
            return tasks.echo(before + " " + v);
        }
    }

    /** Configuration held in a static final map, which the application fills after the host starts. */
    public static class StaticConfig {
        public static final Map<String, String> FLAGS = new java.util.concurrent.ConcurrentHashMap<>();
        private final Tasks tasks;

        public StaticConfig(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_static_config_native")
        public String nativeRun(@InputParam("text") String text) {
            if ("fast".equals(FLAGS.get("mode"))) {
                return tasks.echo("fast " + text);
            }
            return tasks.echo("slow " + text);
        }

        @Workflow(name = "adv_static_config", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            if ("fast".equals(FLAGS.get("mode"))) {
                return tasks.echo("fast " + text);
            }
            return tasks.echo("slow " + text);
        }
    }

    // ------------------------------------------------------------------ batch 4

    /** A value written alone into a string: Java writes null as "null". */
    public static class NullConcat {
        private final Tasks tasks;

        public NullConcat(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_null_concat_native")
        public String nativeRun(@InputParam("name") String name) {
            return tasks.show("" + name);
        }

        @Workflow(name = "adv_null_concat", compiled = true)
        public String compiledRun(@InputParam("name") String name) {
            return tasks.show("" + name);
        }
    }

    /** A ternary that chooses between two lambdas which call tasks. */
    public static class TernaryLambda {
        private final Tasks tasks;

        public TernaryLambda(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_ternary_lambda_native")
        public String nativeRun(@InputParam("flag") boolean flag) {
            java.util.function.Supplier<String> pick = flag ? () -> tasks.echo("yes") : () -> tasks.echo("no");
            return pick.get();
        }

        @Workflow(name = "adv_ternary_lambda", compiled = true)
        public String compiledRun(@InputParam("flag") boolean flag) {
            java.util.function.Supplier<String> pick = flag ? () -> tasks.echo("yes") : () -> tasks.echo("no");
            return pick.get();
        }
    }

    public static class MyFailure extends Exception {
        public MyFailure(String message) {
            super(message);
        }
    }

    public static class DomainError extends RuntimeException {
        public DomainError(String message) {
            super(message);
        }
    }

    /** Expected to match: exceptions of the code's own classes, checked and unchecked. */
    public static class CustomExceptions {
        private final Tasks tasks;

        public CustomExceptions(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_custom_exceptions_native")
        public String nativeRun(@InputParam("n") int n) throws MyFailure {
            String r = tasks.echo("start " + n);
            if (n == 1) {
                throw new DomainError("domain " + r);
            }
            if (n == 2) {
                throw new MyFailure("checked " + r);
            }
            return r;
        }

        @Workflow(name = "adv_custom_exceptions", compiled = true)
        public String compiledRun(@InputParam("n") int n) throws MyFailure {
            String r = tasks.echo("start " + n);
            if (n == 1) {
                throw new DomainError("domain " + r);
            }
            if (n == 2) {
                throw new MyFailure("checked " + r);
            }
            return r;
        }
    }

    public sealed interface Shape permits Circle, Square {}

    public record Circle(int r) implements Shape {}

    public record Square(int side) implements Shape {}

    public static class SealedSwitch {
        private final Tasks tasks;

        public SealedSwitch(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_sealed_switch_native")
        public String nativeRun(@InputParam("kind") String kind, @InputParam("size") int size) {
            Shape s = kind.equals("circle") ? new Circle(size) : new Square(size);
            return switch (s) {
                case Circle c -> tasks.echo("circle " + c.r());
                case Square q -> tasks.echo("square " + q.side());
            };
        }

        @Workflow(name = "adv_sealed_switch", compiled = true)
        public String compiledRun(@InputParam("kind") String kind, @InputParam("size") int size) {
            Shape s = kind.equals("circle") ? new Circle(size) : new Square(size);
            return switch (s) {
                case Circle c -> tasks.echo("circle " + c.r());
                case Square q -> tasks.echo("square " + q.side());
            };
        }
    }

    public static class OptionalConstant {
        private static final java.util.Optional<String> DEFAULT = java.util.Optional.of("x");
        private final Tasks tasks;

        public OptionalConstant(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_optional_constant", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            return tasks.show(DEFAULT);
        }
    }

    public static class LongArrayIncrement {
        private final Tasks tasks;

        public LongArrayIncrement(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_long_array_inc", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            long[] counts = new long[2];
            long before = counts[0]++;
            return tasks.echo(s + before);
        }
    }

    // ------------------------------------------------------------------ crash candidates (compile only, never hosted)

    public static class LongFieldIncrement {
        private final Tasks tasks;
        private long seq;

        public LongFieldIncrement(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_long_field_inc", compiled = true)
        public String compiledRun(@InputParam("s") String s) {
            long n = seq++;
            return tasks.echo(s + n);
        }
    }

    public static class MultiArray {
        private final Tasks tasks;

        public MultiArray(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "adv_multi_array", compiled = true)
        public String compiledRun(@InputParam("n") int n) {
            int[][] grid = new int[2][3];
            grid[1][2] = n;
            return tasks.echo("g=" + grid[1][2]);
        }
    }

    // ------------------------------------------------------------------ names the compiler uses too

    public static class RefThrow {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");

        @Workflow(name = "adv_ref_throw_native")
        public String nativeRun(@InputParam("text") String text) {
            if (CODE.matcher(text).find()) {
                return task("adv_echo").ref("throw").input("text", "matched").as(String.class);
            }
            throw new IllegalStateException("no code in the text");
        }

        @Workflow(name = "adv_ref_throw", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            if (CODE.matcher(text).find()) {
                return task("adv_echo").ref("throw").input("text", "matched").as(String.class);
            }
            throw new IllegalStateException("no code in the text");
        }
    }
}
