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

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.WorkflowSpec;
import org.junit.jupiter.api.Test;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.switchOn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the compiler writes for a workflow method, and what it refuses. */
class CompilerTest {

    public static class Tasks {
        @WorkerTask("ct_greet")
        public String greet(@InputParam("name") String name) {
            return "Hello, " + name;
        }

        @WorkerTask("ct_shout")
        public String shout(@InputParam("text") String text) {
            return text.toUpperCase();
        }

        @WorkerTask("ct_billing")
        public String billing() {
            return "billing";
        }

        @WorkerTask("ct_shipping")
        public String shipping() {
            return "shipping";
        }

        @WorkerTask("ct_mark")
        public String mark(@InputParam("mark") char mark) {
            return String.valueOf(mark);
        }

        @WorkerTask("ct_code")
        public int code(@InputParam("n") int n) {
            return n + 63;
        }

        @WorkerTask("ct_book")
        public String book(@InputParam("carrier") String carrier, @InputParam("orderId") String orderId) {
            return carrier + ":" + orderId;
        }
    }

    public enum Region { EU, US, APAC }

    public record Order(String id, Region region, int weightKg, boolean express) {}

    public record Shipment(String carrier, String label, String delivery) {}

    public record Marked(boolean paged, char grade, char mark) {}

    /** A boolean and a char that arms set to constants: the JVM keeps both as ints. */
    public static class Merged {
        private final Tasks tasks;

        public Merged(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_merged")
        public Marked merged(@InputParam("name") String name) {
            boolean paged = false;
            char grade = 'B';
            if (name.length() > 3) {
                tasks.greet(name);
                paged = true;
                grade = 'A';
            }
            tasks.shout("grade " + grade + ", paged " + paged);
            return new Marked(paged, grade, 'x');
        }
    }

    /** A char that both arms set to constants, passed to a task. */
    public static class CharToTask {
        private final Tasks tasks;

        public CharToTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_char_to_task")
        public String run(@InputParam("n") int n) {
            char c;
            if (n > 2) {
                c = 'A';
            } else {
                c = 'B';
            }
            return tasks.mark(c);
        }
    }

    /** Chars Java computes, passed to a task. */
    public static class ComputedCharToTask {
        private final Tasks tasks;

        public ComputedCharToTask(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_computed_char_to_task")
        public String run(@InputParam("n") int n) {
            tasks.mark((char) (n + 63));
            tasks.mark(n > 3 ? (char) (n + 63) : 'Z');
            tasks.mark((char) tasks.code(n));
            return tasks.mark((char) ('A' + 2));
        }
    }

    public static class Hello {
        private final Tasks tasks;

        public Hello(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_hello")
        public String hello(@InputParam("name") String name) {
            String greeting = tasks.greet(name);
            sleep(Duration.ofSeconds(1));
            return tasks.shout(greeting);
        }
    }

    public static class Ship {
        private final Tasks tasks;

        public Ship(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_ship")
        public Shipment ship(Order order) {
            String carrier = switch (order.region()) {
                case EU -> tasks.book("dhl", order.id());
                case US -> tasks.book("ups", order.id());
                default -> tasks.book("local post", order.id());
            };
            String label;
            if (order.weightKg() > 30) {
                label = tasks.book("freight", order.id());
            } else {
                label = tasks.book("parcel", order.id());
            }
            String delivery = switchOn("delivery_speed", order.express() ? "express" : "standard")
                    .when("express", () -> tasks.book("next day", order.id()))
                    .otherwise(() -> tasks.book("3 to 5 days", order.id()))
                    .get();
            return new Shipment(carrier, label, delivery);
        }
    }

    public static class Glue {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final Tasks tasks;

        public Glue(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_glue")
        public String run(@InputParam("text") String text) {
            String reply = tasks.greet(text);
            Matcher m = CODE.matcher(reply);
            if (m.find()) {
                return tasks.shout(m.group(1));
            }
            return tasks.greet("no code in " + reply);
        }
    }

    /** switchOn cases that are method references to tasks, and one lambda serving two cases. */
    public static class Cases {
        private final Tasks tasks;

        public Cases(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_cases")
        public String run(@InputParam("team") String team) {
            String routed = switchOn("route", team).when("billing", tasks::billing).when("shipping", tasks::shipping).get();
            org.conductoross.conductor.sdk.Functions.CaseBody<String> person = () -> tasks.greet(team);
            return routed + switchOn("assign", team).when("a", person).when("b", person).get();
        }
    }

    /** A map returned with a null value, and a record with a null field. */
    public static class Nulls {
        private final Tasks tasks;

        public Nulls(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_null_map")
        public Map<String, Object> map(@InputParam("name") String name) {
            Map<String, Object> m = new java.util.HashMap<>();
            m.put("name", tasks.greet(name));
            m.put("note", null);
            return m;
        }

        @Workflow(name = "ct_null_record")
        public Shipment record(@InputParam("name") String name) {
            return new Shipment(tasks.greet(name), null, "today");
        }
    }

    /** Constants: some are the same on every JVM, some are not. */
    public static class Constants {
        private final Tasks tasks;

        public Constants(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_constants")
        public String run() {
            tasks.greet(String.join(",", List.of("a", "b", "c")));
            tasks.greet(String.valueOf("abc".hashCode()));
            // a Set.of iterates in an order each JVM picks; an enum's hash is its identity
            tasks.greet(String.join(",", Set.of("a", "b", "c")));
            tasks.greet(String.valueOf(java.util.Objects.hashCode(Region.EU)));
            return tasks.shout(String.valueOf(Set.of("a", "b").contains("a")));
        }
    }

    /** A value that may throw, computed once and returned: the path checks it once. */
    public static class Checks {
        private final Tasks tasks;

        public Checks(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_checks")
        public Verdict run(@InputParam("name") String name) {
            String reply = tasks.greet(name);
            return new Verdict(reply.equals("Hello, Ana"), "said " + reply);
        }
    }

    public record Verdict(boolean ok, String note) {}

    /** Everything this round does not compile, one of each. */
    public static class NotYet {
        private final Tasks tasks;
        private String received;

        public NotYet(Tasks tasks) {
            this.tasks = tasks;
        }

        @Signal
        public void receive(String text) {
            received = text;
        }

        @Workflow(name = "ct_not_yet")
        public String run(@InputParam("names") List<String> names) {
            for (String n : names) {
                tasks.greet(n);
            }
            var lane = Conductor.async(() -> tasks.shout("x"));
            return helper() + System.currentTimeMillis();
        }

        private String helper() {
            return tasks.greet("from a helper");
        }
    }

    public static class HumanUnless {
        @Workflow(name = "ct_human_unless")
        public String run(@InputParam("item") String item) {
            return Conductor.human("approve").awaitUnless(Map.class, Duration.ofHours(1), () -> false).toString();
        }
    }

    public record Box(String id, List<String> tags) {}

    public record Outer(String name, Box box) {}

    public static class HeldTasks {
        @WorkerTask("hd_box")
        public String box(@InputParam("box") Box box) {
            return "ok";
        }

        @WorkerTask("hd_outer")
        public String outer(@InputParam("outer") Outer outer) {
            return "ok";
        }

        @WorkerTask("hd_lists")
        public String lists(@InputParam("outer") List<List<String>> outer) {
            return "ok";
        }

        @WorkerTask("hd_map")
        public String map(@InputParam("m") Map<String, Object> m) {
            return "ok";
        }

        @WorkerTask("hd_tags")
        public String tags(@InputParam("tags") List<String> tags) {
            return "ok";
        }

        @WorkerTask("hd_one")
        public String one(@InputParam("x") String x) {
            return "ok";
        }

        @WorkerTask("hd_two")
        public String two(@InputParam("x") String x) {
            return "ok";
        }
    }

    public static class Held {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final HeldTasks tasks;

        public Held(HeldTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "hd_ternary")
        public String ternary(@InputParam("n") int n) {
            List<String> ternaryTags = new ArrayList<>();
            ternaryTags.add("a");
            Box box = new Box("x1", ternaryTags);
            String label = n > 3 ? "big" : "small";
            ternaryTags.add(label);
            return tasks.box(box);
        }

        @Workflow(name = "hd_no_decision")
        public String noDecision(@InputParam("n") int n) {
            List<String> plainTags = new ArrayList<>();
            plainTags.add("a");
            Box box = new Box("x1", plainTags);
            plainTags.add("big");
            return tasks.box(box);
        }

        @Workflow(name = "hd_list_in_list")
        public String listInList(@InputParam("n") int n) {
            List<String> innerTags = new ArrayList<>();
            innerTags.add("a");
            List<List<String>> outer = new ArrayList<>();
            outer.add(innerTags);
            String label = n > 3 ? "big" : "small";
            innerTags.add(label);
            return tasks.lists(outer);
        }

        @Workflow(name = "hd_map")
        public String map(@InputParam("n") int n) {
            List<String> mapTags = new ArrayList<>();
            mapTags.add("a");
            Map<String, Object> m = new java.util.HashMap<>();
            m.put("tags", mapTags);
            String label = n > 3 ? "big" : "small";
            mapTags.add(label);
            return tasks.map(m);
        }

        @Workflow(name = "hd_nested")
        public String nested(@InputParam("n") int n) {
            List<String> nestedTags = new ArrayList<>();
            nestedTags.add("a");
            Outer outer = new Outer("o1", new Box("x1", nestedTags));
            String label = n > 3 ? "big" : "small";
            nestedTags.add(label);
            return tasks.outer(outer);
        }

        @Workflow(name = "hd_if_with_calls")
        public String ifWithCalls(@InputParam("n") int n) {
            List<String> ifTags = new ArrayList<>();
            ifTags.add("a");
            Box box = new Box("x1", ifTags);
            if (n > 3) {
                tasks.one("x");
            } else {
                tasks.two("y");
            }
            ifTags.add("b");
            tasks.box(box);
            return tasks.box(box);
        }

        @Workflow(name = "hd_read_after_calls")
        public String readAfterCalls(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Box box = new Box("x1", tags);
            if (n > 3) {
                tasks.one("x");
            } else {
                tasks.two("y");
            }
            tasks.tags(tags);
            return tasks.box(box);
        }

        @Workflow(name = "hd_not_held")
        public String notHeld(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            String label = n > 3 ? "big" : "small";
            tags.add(label);
            return tasks.tags(tags);
        }

        @Workflow(name = "hd_not_held_if_with_calls")
        public String notHeldIfWithCalls(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            if (n > 3) {
                tasks.one("x");
            } else {
                tasks.two("y");
            }
            tags.add("b");
            return tasks.tags(tags);
        }

        @Workflow(name = "hd_arms_hold_different_lists")
        public String armsHoldDifferentLists(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            Box box;
            if (n > 3) {
                tags.add("a");
                box = new Box("x1", tags);
                tasks.one("x");
            } else {
                tags.add("b");
                box = new Box("x2", tags);
                tasks.two("y");
            }
            tags.add("c");
            tasks.box(box);
            return tasks.box(box);
        }

        @Workflow(name = "hd_arms_change_then_read")
        public String armsChangeThenRead(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            Box box;
            if (n > 3) {
                tags.add("a");
                box = new Box("x1", tags);
                tasks.one("x");
            } else {
                tags.add("b");
                box = new Box("x2", tags);
                tasks.two("y");
            }
            tasks.tags(tags);
            return tasks.box(box);
        }

        @Workflow(name = "hd_java_decision")
        public String javaDecision(@InputParam("text") String text) {
            List<String> javaTags = new ArrayList<>();
            javaTags.add("a");
            Box box = new Box("x1", javaTags);
            String reply = tasks.one(text);
            Matcher m = CODE.matcher(reply);
            String found = "none";
            if (m.find()) {
                found = m.group(1);
            }
            tasks.two(found);
            javaTags.add("b");
            return tasks.box(box);
        }

        @Workflow(name = "hd_java_arm_holds")
        public String javaArmHolds(@InputParam("text") String text) {
            String reply = tasks.one(text);
            Matcher m = CODE.matcher(reply);
            String found = "none";
            if (m.find()) {
                List<String> tags = new ArrayList<>();
                tags.add("a");
                found = new Box(m.group(1), tags).id();
            }
            return tasks.two(found);
        }

        @Workflow(name = "hd_java_arms_hold_different_lists")
        public String javaArmsHoldDifferentLists(@InputParam("text") String text) {
            String reply = tasks.one(text);
            Matcher m = CODE.matcher(reply);
            List<String> tags = new ArrayList<>();
            Box box;
            if (m.find()) {
                tags.add("a");
                box = new Box("x1", tags);
            } else {
                box = new Box("x2", tags);
            }
            tasks.two(reply);
            tags.add("c");
            return tasks.box(box);
        }

        @Workflow(name = "hd_one_arm_holds")
        public String oneArmHolds(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            if (n > 3) {
                tasks.box(new Box("x", tags));
            } else {
                tasks.one("y");
            }
            return tasks.tags(tags);
        }

        @Workflow(name = "hd_one_arm_holds_then_changed")
        public String oneArmHoldsThenChanged(@InputParam("n") int n) {
            List<String> oneArmTags = new ArrayList<>();
            oneArmTags.add("a");
            Box box = null;
            if (n > 3) {
                box = new Box("x", oneArmTags);
                tasks.one("x");
            } else {
                tasks.one("y");
            }
            oneArmTags.add("b");
            tasks.tags(oneArmTags);
            return tasks.box(box);
        }

        @Workflow(name = "hd_java_one_arm_holds")
        public String javaOneArmHolds(@InputParam("text") String text) {
            String reply = tasks.one(text);
            Matcher m = CODE.matcher(reply);
            List<String> tags = new ArrayList<>();
            tags.add("a");
            String found = "none";
            if (m.find()) {
                found = new Box(m.group(1), tags).id();
            }
            tasks.two(found);
            return tasks.tags(tags);
        }

        @Workflow(name = "hd_one_arm_holds_other_arm_shares")
        public String oneArmHoldsOtherArmShares(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            List<String> other = new ArrayList<>();
            other.add("a");
            if (n > 3) {
                tasks.box(new Box("x", tags));
            } else {
                other = tags;
                tasks.one("y");
            }
            other.add("z");
            return tasks.tags(tags);
        }
    }

    public static class FieldArms {
        private final Tasks tasks;
        private String label;

        public FieldArms(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_arms")
        public String run(@InputParam("n") int n) {
            if (n > 3) {
                this.label = "big";
            } else {
                this.label = "small";
            }
            return tasks.greet(this.label);
        }
    }

    public static class FieldSwitch {
        private final Tasks tasks;
        private String label;

        public FieldSwitch(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_switch")
        public String run(@InputParam("n") int n) {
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
            return tasks.greet(this.label);
        }
    }

    public static class FieldGlueMerge {
        private final Tasks tasks;
        private String label;

        public FieldGlueMerge(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_glue_merge")
        public String run(@InputParam("text") String text) {
            if (text.matches("a.*")) {
                this.label = "a";
            } else {
                this.label = "b";
            }
            tasks.greet(this.label);
            return tasks.greet(this.label);
        }
    }

    public static class FieldSame {
        private final Tasks tasks;
        private String label;

        public FieldSame(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_same")
        public String run(@InputParam("n") int n) {
            this.label = "x";
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            tasks.greet(s);
            return tasks.greet(this.label);
        }
    }

    public static class FieldHeld {
        private final HeldTasks tasks;
        private List<String> tags;

        public FieldHeld(HeldTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_held")
        public String run(@InputParam("n") int n) {
            this.tags = new ArrayList<>();
            this.tags.add("a");
            Box box = new Box("x1", this.tags);
            if (n > 3) {
                tasks.one("x");
            } else {
                tasks.two("y");
            }
            tasks.tags(this.tags);
            return tasks.box(box);
        }
    }

    public static class Filler {
        public Filler(List<String> out) {
            out.add("a");
        }
    }

    public static class Escapes {
        private final HeldTasks tasks;

        public Escapes(HeldTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "es_call")
        public String call(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            boolean changed = java.util.Collections.addAll(tags, "a", name);
            tasks.tags(tags);
            tasks.tags(tags);
            return "changed " + changed;
        }

        @Workflow(name = "es_lambda")
        public String lambda(@InputParam("name") String name) {
            List<String> out = new ArrayList<>();
            List.of("a", name).forEach(x -> out.add(x));
            tasks.tags(out);
            tasks.tags(out);
            return out.isEmpty() ? "none" : "some";
        }

        @Workflow(name = "es_constructor")
        public String constructor(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            new Filler(tags);
            tasks.tags(tags);
            return tasks.tags(tags);
        }

        @Workflow(name = "es_only_added")
        public String onlyAdded(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            tags.add(name);
            tasks.tags(tags);
            return tasks.tags(tags);
        }

        @Workflow(name = "es_held_call")
        public String heldCall(@InputParam("name") String name) {
            List<String> heldTags = new ArrayList<>();
            heldTags.add("a");
            Box box = new Box("x1", heldTags);
            java.util.Collections.addAll(heldTags, name);
            return tasks.box(box);
        }

        @Workflow(name = "es_held_lambda")
        public String heldLambda(@InputParam("name") String name) {
            List<String> lambdaTags = new ArrayList<>();
            Box box = new Box("x1", lambdaTags);
            List.of("a", name).forEach(x -> lambdaTags.add(x));
            return tasks.box(box);
        }

        @Workflow(name = "es_held_constructor")
        public String heldConstructor(@InputParam("name") String name) {
            List<String> filledTags = new ArrayList<>();
            Box box = new Box("x1", filledTags);
            new Filler(filledTags);
            return tasks.box(box);
        }

        @Workflow(name = "es_nested_held")
        public String nestedHeld(@InputParam("name") String name) {
            List<String> inner = new ArrayList<>();
            inner.add("a");
            Box box = new Box("x1", inner);
            List<List<String>> outer = new ArrayList<>();
            outer.add(inner);
            grow(outer, name);
            tasks.one(name);
            return tasks.box(box);
        }

        @Workflow(name = "es_two_lists_hold")
        public String twoListsHold(@InputParam("name") String name) {
            List<String> inner = new ArrayList<>();
            inner.add("a");
            List<List<String>> holder = new ArrayList<>();
            holder.add(inner);
            List<List<String>> other = new ArrayList<>();
            other.add(inner);
            grow(holder, name);
            tasks.one(name);
            return tasks.lists(other);
        }

        @Workflow(name = "es_twice_in_one")
        public String twiceInOne(@InputParam("name") String name) {
            List<String> inner = new ArrayList<>();
            inner.add("a");
            List<List<String>> twice = new ArrayList<>();
            twice.add(inner);
            twice.add(inner);
            grow(twice, name);
            tasks.tags(inner);
            return tasks.tags(inner);
        }

        @Workflow(name = "es_switch_reads")
        public String switchReads(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            switchOn("pick", name).when("a", () -> tasks.tags(tags)).otherwise(() -> tasks.one("y")).get();
            return tasks.tags(tags);
        }

        @Workflow(name = "es_one_list_holds")
        public String oneListHolds(@InputParam("name") String name) {
            List<String> inner = new ArrayList<>();
            inner.add("a");
            List<List<String>> single = new ArrayList<>();
            single.add(inner);
            grow(single, name);
            tasks.tags(inner);
            return tasks.tags(inner);
        }

        @Workflow(name = "es_switch_held")
        public String switchHeld(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Box box = new Box("x1", tags);
            switchOn("pick", name).when("a", () -> tasks.tags(tags)).otherwise(() -> tasks.one("y")).get();
            return tasks.box(box);
        }

        @Workflow(name = "es_called_lambda_held")
        public String calledLambdaHeld(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Box box = new Box("x1", tags);
            java.util.function.Supplier<Integer> size = () -> tags.size();
            tasks.one("n" + size.get());
            return tasks.box(box);
        }

        @Workflow(name = "es_async_held")
        public String asyncHeld(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Box box = new Box("x1", tags);
            Conductor.async(() -> tasks.tags(tags));
            return tasks.box(box);
        }

        @Workflow(name = "es_logged_held")
        public String loggedHeld(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Box box = new Box("x1", tags);
            System.out.println(tags);
            return tasks.box(box);
        }

        @Workflow(name = "es_read_only_held")
        public String readOnlyHeld(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            Box box = new Box("x1", tags);
            tasks.one(String.join(",", tags));
            tasks.tags(List.copyOf(tags));
            tasks.tags(new ArrayList<>(tags));
            return tasks.box(box);
        }

        @Workflow(name = "es_add_all_then_fill")
        public String addAllThenFill(@InputParam("name") String name) {
            List<String> extra = new ArrayList<>();
            extra.add("a");
            List<String> all = new ArrayList<>();
            all.addAll(extra);
            fill(extra, name);
            tasks.tags(extra);
            return tasks.tags(extra);
        }

        @Workflow(name = "es_count_after_decision")
        public String countAfterDecision(@InputParam("n") int n) {
            List<String> countedTags = new ArrayList<>();
            countedTags.add("a");
            Box box = new Box("x1", countedTags);
            if (n > 0) {
                tasks.one("c" + count(countedTags));
            }
            return tasks.box(box);
        }

        @Workflow(name = "es_called_lambda_changes")
        public String calledLambdaChanges(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            tags.add(name);
            Runnable drop = () -> tags.remove(0);
            drop.run();
            tasks.tags(tags);
            return tasks.tags(tags);
        }

        @Workflow(name = "es_switch_lambda_changes")
        public String switchLambdaChanges(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            tags.add(name);
            switchOn("pick", name).when("a", () -> tags.remove(0)).otherwise(() -> tasks.one("y")).get();
            tasks.tags(tags);
            return tasks.tags(tags);
        }

        @Workflow(name = "es_switch_lambda_adds")
        public String switchLambdaAdds(@InputParam("name") String name) {
            List<String> tags = new ArrayList<>();
            tags.add("a");
            switchOn("pick", name).when("a", () -> tags.add("z")).otherwise(() -> tasks.one("y")).get();
            tasks.tags(tags);
            return tasks.tags(tags);
        }

        @Workflow(name = "es_switch_held_adds")
        public String switchHeldAdds(@InputParam("name") String name) {
            List<String> caseTags = new ArrayList<>();
            caseTags.add("a");
            Box box = new Box("x1", caseTags);
            switchOn("pick", name).when("a", () -> caseTags.add("z")).otherwise(() -> tasks.one("y")).get();
            return tasks.box(box);
        }

        static void grow(List<List<String>> outer, String name) {
            outer.get(0).add(name);
        }

        static void fill(List<String> list, String name) {
            list.add(name);
        }

        static int count(List<String> list) {
            return list.size();
        }
    }

    public static class Skipped {
        private final HeldTasks tasks;

        public Skipped(HeldTasks tasks) {
            this.tasks = tasks;
        }

        static void check(int i) {
            if (i > 1) {
                throw new IllegalStateException("too many");
            }
        }

        @Workflow(name = "sk_catch")
        public String catchSets(@InputParam("s") String s) {
            boolean ok = true;
            try {
                Integer.parseInt(s);
            } catch (NumberFormatException e) {
                ok = false;
            }
            if (ok) {
                return tasks.one("number");
            }
            return tasks.two("text");
        }

        @Workflow(name = "sk_loop_list")
        public String loopList(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                tags.add("x");
            }
            return tasks.tags(tags);
        }

        @Workflow(name = "sk_loop_map")
        public String loopMap(@InputParam("n") int n) {
            Map<String, Object> m = new java.util.LinkedHashMap<>();
            m.put("k0", "v");
            int i = 0;
            while (i < n) {
                i++;
                m.put("k" + i, "v");
            }
            return tasks.map(m);
        }

        @Workflow(name = "sk_loop_empty")
        public String loopEmpty(@InputParam("n") int n) {
            List<String> tags = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                tags.add("x");
            }
            if (tags.isEmpty()) {
                return tasks.one("none");
            }
            return tasks.two("some");
        }

        @Workflow(name = "sk_loop_field")
        public String loopField(@InputParam("n") int n) {
            this.seen = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                this.seen.add("x");
            }
            return tasks.tags(this.seen);
        }

        private List<String> seen;

        @Workflow(name = "sk_helper_throws")
        public String helperThrows(@InputParam("n") int n) {
            for (int i = 0; i < n; i++) {
                check(i);
            }
            return tasks.one("after");
        }

        @Workflow(name = "sk_other_catch")
        public String otherCatch(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } catch (IllegalStateException e) {
                s = "caught";
            }
            return tasks.one("after");
        }

        @Workflow(name = "sk_catch_task")
        public String catchTask(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } catch (NumberFormatException e) {
                tasks.one("in the catch");
            }
            return tasks.two("after");
        }

        @Workflow(name = "sk_catch_returns")
        public String catchReturns(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } catch (NumberFormatException e) {
                return "not a number";
            }
            return tasks.two("after");
        }

        @Workflow(name = "sk_catch_throws")
        public String catchThrows(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } catch (NumberFormatException e) {
                throw new IllegalStateException("not a number: " + s);
            }
            return tasks.two("after");
        }

        @Workflow(name = "sk_loop_catch_returns")
        public String loopCatchReturns(@InputParam("n") int n, @InputParam("s") String s) {
            int sum = 0;
            for (int i = 0; i < n; i++) {
                try {
                    sum += Integer.parseInt(s);
                } catch (NumberFormatException e) {
                    return "stopped in the loop";
                }
            }
            return tasks.two("sum " + sum);
        }

        @Workflow(name = "sk_held_loop")
        public String heldLoop(@InputParam("n") int n) {
            List<String> loopTags = new ArrayList<>();
            Box box = new Box("x1", loopTags);
            for (int i = 0; i < n; i++) {
                loopTags.add("x");
            }
            return tasks.box(box);
        }

        @Workflow(name = "sk_held_try")
        public String heldTry(@InputParam("s") String s) {
            List<String> tryTags = new ArrayList<>();
            Box box = new Box("x1", tryTags);
            try {
                tryTags.add(String.valueOf(Integer.parseInt(s)));
            } catch (NumberFormatException e) {
                tryTags.add("bad");
            }
            return tasks.box(box);
        }

        static void touch(Box box) {
            box.tags().add("x");
        }

        @Workflow(name = "sk_held_untouched")
        public String heldUntouched(@InputParam("n") int n) {
            List<String> doneTags = new ArrayList<>();
            doneTags.add("a");
            Box box = new Box("x1", doneTags);
            int sum = 0;
            for (int i = 0; i < n; i++) {
                sum += i;
            }
            tasks.one("sum " + sum);
            return tasks.box(box);
        }

        @Workflow(name = "sk_held_untouched_try")
        public String heldUntouchedTry(@InputParam("s") String s) {
            List<String> doneTags = new ArrayList<>();
            doneTags.add("a");
            Box box = new Box("x1", doneTags);
            int v;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
            }
            tasks.one("v " + v);
            return tasks.box(box);
        }

        @Workflow(name = "sk_held_record_loop")
        public String heldRecordLoop(@InputParam("n") int n) {
            List<String> recordTags = new ArrayList<>();
            Box box = new Box("x1", recordTags);
            for (int i = 0; i < n; i++) {
                box.tags().add("x");
            }
            return tasks.box(box);
        }

        @Workflow(name = "sk_held_helper_loop")
        public String heldHelperLoop(@InputParam("n") int n) {
            List<String> helperTags = new ArrayList<>();
            Box box = new Box("x1", helperTags);
            for (int i = 0; i < n; i++) {
                touch(box);
            }
            return tasks.box(box);
        }

        @Workflow(name = "sk_held_field_loop")
        public String heldFieldLoop(@InputParam("n") int n) {
            this.seen = new ArrayList<>();
            Box box = new Box("x1", this.seen);
            for (int i = 0; i < n; i++) {
                fill();
            }
            return tasks.box(box);
        }

        void fill() {
            seen.add("x");
        }

        @Workflow(name = "sk_resource")
        public String resource(@InputParam("s") String s) {
            String t;
            try (java.io.StringReader r = new java.io.StringReader(s)) {
                t = "" + (char) r.read();
            } catch (java.io.IOException e) {
                t = "io";
            }
            return tasks.one(t);
        }

        @Workflow(name = "sk_rethrow")
        public String rethrow(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
                throw e;
            }
            return tasks.one("v" + v);
        }

        @Workflow(name = "sk_catch_breaks")
        public String catchBreaks(@InputParam("s") String s) {
            done: {
                try {
                    Integer.parseInt(s);
                } catch (NumberFormatException e) {
                    break done;
                }
                tasks.one("parsed");
            }
            return tasks.two("end");
        }

        @Workflow(name = "sk_catch_continues")
        public String catchContinues(@InputParam("s") String s) {
            int parsed = 0;
            for (String part : s.split(",")) {
                try {
                    Integer.parseInt(part);
                } catch (NumberFormatException e) {
                    continue;
                }
                parsed++;
            }
            return tasks.one("parsed " + parsed);
        }

        @Workflow(name = "sk_finally_returns")
        public String finallyReturns(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } finally {
                if (s.isEmpty()) {
                    return "empty";
                }
            }
            return tasks.one("v" + v);
        }

        @Workflow(name = "sk_try_returns")
        public String tryReturns(@InputParam("s") String s) {
            String t = s;
            try {
                return "n" + Integer.parseInt(s);
            } catch (NumberFormatException e) {
                t = "bad";
            }
            return tasks.one(t);
        }

        @Workflow(name = "sk_cast_rethrow")
        public String castRethrow(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (RuntimeException e) {
                throw (IllegalArgumentException) e;
            }
            return tasks.one("v" + v);
        }

        @Workflow(name = "sk_finally_task")
        public String finallyTask(@InputParam("s") String s) {
            try {
                Integer.parseInt(s);
            } finally {
                tasks.one("in the finally");
            }
            return tasks.two("after");
        }

        @Workflow(name = "sk_catch_finally_task")
        public String catchFinallyTask(@InputParam("s") String s) {
            int v;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
            } finally {
                tasks.one("finally of the catch");
            }
            return tasks.two("v" + v);
        }

        @Workflow(name = "sk_finally")
        public String withFinally(@InputParam("s") String s) {
            int v = 0;
            try {
                v = Integer.parseInt(s);
            } catch (NumberFormatException e) {
                v = -1;
            } finally {
                v++;
            }
            return tasks.one("v" + v);
        }
    }

    private static Compiler.Compiled skipped(String workflow) {
        return Compiler.compile(WorkflowSpec.of(Skipped.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow());
    }

    private static CompileRefusal.Refusal skippedRefusal(String workflow) {
        WorkflowSpec spec = WorkflowSpec.of(Skipped.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow();
        return assertThrows(CompileRefusal.class, () -> Compiler.compile(spec), workflow).refusals().get(0);
    }

    private static Object inputOf(Compiler.Compiled c, String taskName, String key) {
        List<Object> inputs = new ArrayList<>();
        Entries.forEachEntry(tasks(c), e -> {
            if (taskName.equals(e.get("name"))) {
                inputs.add(((Map<?, ?>) e.get("inputParameters")).get(key));
            }
        });
        assertEquals(1, inputs.size(), String.valueOf(tasks(c)));
        return inputs.get(0);
    }

    private static Evaluator.GluePoint decidingGlue(Compiler.Compiled c) {
        return c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElseThrow();
    }

    private static Compiler.Compiled escapes(String workflow) {
        return Compiler.compile(WorkflowSpec.of(Escapes.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow());
    }

    private static List<Object> tagInputs(Compiler.Compiled c) {
        List<Object> inputs = new ArrayList<>();
        Entries.forEachEntry(tasks(c), e -> {
            if ("hd_tags".equals(e.get("name"))) {
                inputs.add(((Map<?, ?>) e.get("inputParameters")).get("tags"));
            }
        });
        return inputs;
    }

    private static void assertBothTagInputsComeFromGlue(String workflow) {
        List<Object> inputs = tagInputs(escapes(workflow));
        assertEquals(2, inputs.size(), String.valueOf(inputs));
        for (Object input : inputs) {
            assertTrue(String.valueOf(input).matches("\\$\\{glue_\\d+\\.output\\.input\\.tags}"), String.valueOf(inputs));
        }
        assertEquals(2, new HashSet<>(inputs).size(), String.valueOf(inputs));
    }

    private static void assertRefusedAtTheEscape(String workflow, String method, String escape) {
        WorkflowSpec spec = WorkflowSpec.of(Escapes.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow();
        CompileRefusal.Refusal r = assertThrows(CompileRefusal.class, () -> Compiler.compile(spec), workflow).refusals().get(0);
        assertEquals("CompilerTest$Escapes." + method + ":" + lineOf(escape), r.site());
        assertEquals("passes a list or map to Java code after putting it in a record or another collection", r.reason());
        assertEquals("finish the list before you make the record", r.suggestion());
    }

    public static class FieldListSame {
        private static final Pattern CODE = Pattern.compile("\\[(\\w+)\\]");
        private final HeldTasks tasks;
        private List<String> tags;

        public FieldListSame(HeldTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_list_same")
        public String run(@InputParam("n") int n) {
            this.tags = new ArrayList<>();
            this.tags.add("a");
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            tasks.one(s);
            return tasks.tags(this.tags);
        }

        @Workflow(name = "ct_field_list_same_calls")
        public String calls(@InputParam("n") int n) {
            this.tags = new ArrayList<>();
            this.tags.add("a");
            if (n > 3) {
                tasks.one("x");
            } else {
                tasks.two("y");
            }
            return tasks.tags(this.tags);
        }

        @Workflow(name = "ct_field_list_same_java")
        public String java(@InputParam("text") String text) {
            this.tags = new ArrayList<>();
            this.tags.add("a");
            String reply = tasks.one(text);
            Matcher m = CODE.matcher(reply);
            String found = "none";
            if (m.find()) {
                found = m.group(1);
            }
            tasks.two(found);
            return tasks.tags(this.tags);
        }
    }

    private static CompileRefusal.Refusal heldRefusal(String workflow) {
        WorkflowSpec spec = WorkflowSpec.of(Held.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow();
        return assertThrows(CompileRefusal.class, () -> Compiler.compile(spec), workflow).refusals().get(0);
    }

    private static Compiler.Compiled held(String workflow) {
        return Compiler.compile(WorkflowSpec.of(Held.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow());
    }

    private static List<Object> inputs(String workflow, String task) {
        List<Object> out = new ArrayList<>();
        Entries.forEachEntry(tasks(held(workflow)), e -> {
            if (task.equals(e.get("name"))) {
                out.add(e.get("inputParameters"));
            }
        });
        return out;
    }

    private static int lineOf(String code) {
        try {
            List<String> source = java.nio.file.Files.readAllLines(java.nio.file.Path.of(
                    "src/test/java/org/conductoross/conductor/sdk/internal/compiled/CompilerTest.java"));
            for (int i = 0; i < source.size(); i++) {
                if (source.get(i).trim().equals(code)) {
                    return i + 1;
                }
            }
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        throw new AssertionError(code);
    }

    private static void assertRefusedAtTheChange(String workflow, String method, String change) {
        CompileRefusal.Refusal r = heldRefusal(workflow);
        assertEquals("CompilerTest$Held." + method + ":" + lineOf(change), r.site());
        assertEquals("changes a list or map after putting it in a record or another collection", r.reason());
        assertEquals("finish the list before you make the record", r.suggestion());
    }

    private static Compiler.Compiled compile(Class<?> type) {
        return Compiler.compile(WorkflowSpec.of(type).get(0));
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> tasks(Compiler.Compiled c) {
        return (List<Map<String, Object>>) c.definition.get("tasks");
    }

    private static Map<String, Object> task(List<Map<String, Object>> tasks, String ref) {
        return tasks.stream().filter(t -> ref.equals(t.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no task " + ref));
    }

    private static List<String> all(List<Map<String, Object>> tasks, String key) {
        List<String> out = new ArrayList<>();
        Entries.forEachEntry(tasks, e -> out.add(String.valueOf(e.get(key))));
        return out;
    }

    @Test
    void aBooleanOrCharArmsSetToConstantsIsOutputAsJavaWritesIt() {
        Compiler.Compiled c = compile(Merged.class);
        String def = String.valueOf(c.definition);
        // the arms meet in variables holding 1 or 0 and a char's code: read as a boolean and a
        // character where Java passes them (the text is computed in each arm, from constants)
        assertTrue(def.contains("J.z($.b0)") && def.contains("J.cstr($.b0)"), def);
        Object output = c.definition.get("outputParameters");
        assertEquals("x", ((Map<?, ?>) output).get("mark"), String.valueOf(output));
    }

    @Test
    void aCharArmsSetToConstantsReachesATaskAsTheCharacter() {
        Compiler.Compiled c = compile(CharToTask.class);
        List<Map<String, Object>> tasks = tasks(c);
        // the arms meet in the char's code: the task is passed the character, as Java passes it
        assertEquals(Map.of("mark", "${compute.output.result}"), task(tasks, "ct_mark").get("inputParameters"));
        String expression = String.valueOf(((Map<?, ?>) task(tasks, "compute").get("inputParameters")).get("expression"));
        assertTrue(expression.contains("J.cstr("), expression);
    }

    @Test
    void aCharJavaComputesReachesATaskThroughJava() {
        Compiler.Compiled c = compile(ComputedCharToTask.class);
        List<Map<String, Object>> tasks = tasks(c);
        // each cast is computed by a glue task, which passes the character as Java does
        for (String ref : List.of("ct_mark", "ct_mark_2", "ct_mark_3")) {
            Object mark = ((Map<?, ?>) task(tasks, ref).get("inputParameters")).get("mark");
            assertTrue(String.valueOf(mark).matches("\\$\\{glue_\\d+\\.output\\.input\\.mark}"), ref + ": " + mark);
        }
        // javac folds (char) ('A' + 2) to the literal
        assertEquals(Map.of("mark", "C"), task(tasks, "ct_mark_4").get("inputParameters"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void callsAndASleepAreTasksAndTheResultIsTheOutput() {
        Compiler.Compiled c = compile(Hello.class);
        List<Map<String, Object>> tasks = tasks(c);
        assertEquals(List.of("check_input", "ct_greet", "sleep", "ct_shout"),
                tasks.stream().map(t -> t.get("taskReferenceName")).toList());
        assertEquals(List.of("SIMPLE", "SIMPLE", "WAIT", "SIMPLE"), tasks.stream().map(t -> t.get("type")).toList());
        // the input reaches the code as decoded: through the check
        assertEquals(Map.of("name", "${check_input.output.value.name}"), tasks.get(1).get("inputParameters"));
        assertEquals(Map.of("duration", "1s"), tasks.get(2).get("inputParameters"));
        assertEquals(Map.of("text", "${ct_greet.output.result}"), tasks.get(3).get("inputParameters"));
        assertEquals(Map.of("result", "${ct_shout.output.result}"), c.definition.get("outputParameters"));
        // a regular definition: no native metadata, and a failed task fails the workflow
        Map<String, Object> meta = (Map<String, Object>) c.definition.get("metadata");
        assertTrue(meta.containsKey("compiled") && !meta.containsKey("native"), meta.toString());
        Entries.forEachEntry(tasks, e -> assertFalse(e.containsKey("optional"), e.toString()));
        assertEquals(c.glueType, tasks.get(0).get("name"));
        assertTrue(c.glueType.startsWith("ct_hello.v1.glue."), c.glueType);
    }

    @Test
    @SuppressWarnings("unchecked")
    void decisionsAreSwitchesWithAnArmPerCaseAndValuesMeetThroughVariables() {
        Compiler.Compiled c = compile(Ship.class);
        List<Map<String, Object>> tasks = tasks(c);
        Map<String, Map<String, Object>> byRef = new java.util.LinkedHashMap<>();
        Entries.forEachEntry(tasks, e -> byRef.put(String.valueOf(e.get("taskReferenceName")), e));
        Map<String, Object> region = byRef.get("switch_region");
        assertEquals(Set.of("EU", "US", "default", "fail"), ((Map<String, Object>) region.get("decisionCases")).keySet());
        Map<String, Object> weight = byRef.get("if_weightKg");
        // a primitive is never null: nothing to check before deciding on it
        assertEquals(Set.of("true", "false"), ((Map<String, Object>) weight.get("decisionCases")).keySet());
        Map<String, Object> speed = byRef.get("delivery_speed");
        assertEquals(Set.of("express"), ((Map<String, Object>) speed.get("decisionCases")).keySet());
        // the if's true arm is the source's: freight
        List<Map<String, Object>> heavy = ((Map<String, List<Map<String, Object>>>) weight.get("decisionCases")).get("true");
        assertEquals("freight", ((Map<String, Object>) heavy.get(0).get("inputParameters")).get("carrier"));
        // every arm says where its value is; the output reads it through the variable
        Map<String, Object> out = (Map<String, Object>) c.definition.get("outputParameters");
        assertEquals("${${workflow.variables.phi_1}}", out.get("carrier"));
        // no JavaScript holds a value: all are bound
        Entries.forEachEntry(tasks, e -> {
            if ("SWITCH".equals(e.get("type"))) {
                String js = String.valueOf(e.get("expression"));
                assertFalse(js.contains("dhl") || js.contains("express"), js);
            }
        });
        List<String> refs = all(tasks, "taskReferenceName");
        assertEquals(new HashSet<>(refs).size(), refs.size(), "references are unique: " + refs);
    }

    @Test
    void javaTheServerCannotComputeRunsInAGlueTaskThatDecidesTheNextCall() {
        Compiler.Compiled c = compile(Glue.class);
        assertTrue(c.hasGlue());
        Evaluator.GluePoint g = c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElseThrow();
        assertEquals(List.of("ct_shout", "ct_greet_2"), List.copyOf(g.frontiers.values()));
        // the first Java that may throw is the matcher: Java decides from there
        assertTrue(c.notes.stream().anyMatch(n -> n.contains("Pattern.matcher") && n.contains("a glue task decides it")),
                c.notes.toString());
    }

    @Test
    void whatIsNotCompiledYetIsRefusedLineByLine() {
        CompileRefusal r = assertThrows(CompileRefusal.class, () -> compile(NotYet.class));
        String all = r.getMessage();
        assertTrue(all.contains("signal, update and query handlers"), all);
        assertTrue(all.contains("a loop that calls a task"), all);
        assertTrue(all.contains("async is not compiled yet"), all);
        assertTrue(all.contains("a helper method that calls a task"), all);
        assertTrue(all.contains("System.currentTimeMillis"), all);
        assertTrue(r.refusals().stream().allMatch(x -> x.site() != null && x.site().startsWith("CompilerTest$NotYet.")),
                r.refusals().toString());
    }

    @Test
    void aHumanWaitAConditionCanEndIsRefused() {
        CompileRefusal r = assertThrows(CompileRefusal.class, () -> compile(HumanUnless.class));
        assertTrue(r.getMessage().contains("awaitUnless is not compiled yet"), r.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void eachCaseOfASwitchOnIsItsOwnArmAndCountsItsCallsFromBeforeTheSwitch() {
        Compiler.Compiled c = compile(Cases.class);
        Map<String, Object> route = tasks(c).stream().filter(t -> "route".equals(t.get("taskReferenceName"))).findFirst()
                .orElseThrow(() -> new AssertionError("no SWITCH for the method reference cases: " + tasks(c)));
        Map<String, List<Map<String, Object>>> arms = (Map<String, List<Map<String, Object>>>) route.get("decisionCases");
        assertEquals("ct_billing", arms.get("billing").get(0).get("name"));
        assertEquals("ct_shipping", arms.get("shipping").get(0).get("name"));
        // only one case runs: a glue task rerunning the code finds either case's call as the first
        assertTrue(c.siteRefs.values().stream().anyMatch(refs -> refs.size() == 2 && refs.stream().allMatch(r -> r.startsWith("ct_greet"))),
                c.siteRefs.toString());
        assertTrue(c.siteRefs.keySet().stream().noneMatch(k -> k.endsWith("#2")), c.siteRefs.toString());
    }

    @Test
    void aMapKeepsItsNullValuesAndARecordLeavesItsNullFieldsOutAsNativeEncodingDoes() {
        List<WorkflowSpec> specs = WorkflowSpec.of(Nulls.class);
        WorkflowSpec map = specs.stream().filter(s -> s.name.equals("ct_null_map")).findFirst().orElseThrow();
        WorkflowSpec record = specs.stream().filter(s -> s.name.equals("ct_null_record")).findFirst().orElseThrow();
        Map<?, ?> mapOut = (Map<?, ?>) Compiler.compile(map).definition.get("outputParameters");
        assertTrue(mapOut.containsKey("note") && mapOut.get("note") == null, mapOut.toString());
        Map<?, ?> recordOut = (Map<?, ?>) Compiler.compile(record).definition.get("outputParameters");
        assertFalse(recordOut.containsKey("label"), recordOut.toString());
        assertEquals("today", recordOut.get("delivery"));
    }

    @Test
    void onlyConstantsTheSameOnEveryJvmAreWrittenIntoTheDefinition() {
        List<Object> names = new ArrayList<>();
        Entries.forEachEntry(tasks(compile(Constants.class)), e -> {
            if ("ct_greet".equals(e.get("name")) || "ct_shout".equals(e.get("name"))) {
                Map<?, ?> in = (Map<?, ?>) e.get("inputParameters");
                names.add(in.containsKey("name") ? in.get("name") : in.get("text"));
            }
        });
        assertEquals(5, names.size(), names.toString());
        assertEquals("a,b,c", names.get(0));
        assertEquals(String.valueOf("abc".hashCode()), names.get(1));
        // Java computes these, on the host that runs the code: they are not written in
        assertTrue(String.valueOf(names.get(2)).contains("${"), names.toString());
        assertTrue(String.valueOf(names.get(3)).contains("${"), names.toString());
        // whether a set holds a value does not depend on its order
        assertEquals("true", names.get(4));
    }

    @Test
    @SuppressWarnings("unchecked")
    void aValueCheckedWhereItIsComputedIsNotCheckedAgainAtTheReturn() {
        // reply.equals(..) throws in Java when the reply is null: one SWITCH sends that to a glue task
        List<String> checks = new ArrayList<>();
        Entries.forEachEntry(tasks(compile(Checks.class)), e -> {
            if ("SWITCH".equals(e.get("type")) && ((Map<String, Object>) e.get("decisionCases")).containsKey("fail")) {
                checks.add(e.get("taskReferenceName") + ": " + e.get("expression"));
            }
        });
        assertEquals(1, checks.size(), String.join("\n", checks));
    }

    @Test
    void aMethodWithNoTaskTheServerCannotRunStillHasNoGlue() {
        assertNull(compile(Hello.class).gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElse(null));
    }

    @Test
    void aListChangedAfterARecordHoldsItIsRefusedAfterADecisionToo() {
        assertRefusedAtTheChange("hd_ternary", "ternary", "ternaryTags.add(label);");
        assertRefusedAtTheChange("hd_no_decision", "noDecision", "plainTags.add(\"big\");");
        assertRefusedAtTheChange("hd_nested", "nested", "nestedTags.add(label);");
    }

    @Test
    void aListChangedAfterAListOrMapHoldsItIsRefusedAfterADecision() {
        assertRefusedAtTheChange("hd_list_in_list", "listInList", "innerTags.add(label);");
        assertRefusedAtTheChange("hd_map", "map", "mapTags.add(label);");
    }

    @Test
    void aListChangedAfterAnIfWithCallsIsRefusedAtTheChange() {
        assertRefusedAtTheChange("hd_if_with_calls", "ifWithCalls", "ifTags.add(\"b\");");
    }

    @Test
    void aListChangedAfterADecisionOnlyJavaMakesIsRefusedAtTheChange() {
        assertRefusedAtTheChange("hd_java_decision", "javaDecision", "javaTags.add(\"b\");");
    }

    @Test
    void armsThatChangeAHeldListDifferentlyAreReadThroughJava() {
        for (String workflow : List.of("hd_arms_hold_different_lists", "hd_arms_change_then_read", "hd_java_arms_hold_different_lists")) {
            List<Object> boxes = inputs(workflow, "hd_box");
            assertFalse(boxes.isEmpty(), workflow);
            boxes.forEach(b -> assertTrue(String.valueOf(((Map<?, ?>) b).get("box")).startsWith("${glue_"), workflow + ": " + boxes));
        }
        List<Object> tags = inputs("hd_arms_change_then_read", "hd_tags");
        assertEquals(1, tags.size(), tags.toString());
        assertTrue(String.valueOf(((Map<?, ?>) tags.get(0)).get("tags")).startsWith("${glue_"), tags.toString());
    }

    @Test
    void aListAJavaArmMakesAndDropsStillCompiles() {
        assertFalse(tasks(held("hd_java_arm_holds")).isEmpty());
    }

    @Test
    void aHeldListReadAfterAnIfWithCallsIsAConstant() {
        List<Map<String, Object>> tasks = tasks(held("hd_read_after_calls"));
        List<Object> tags = new ArrayList<>();
        List<Object> boxes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        Entries.forEachEntry(tasks, e -> {
            names.add(String.valueOf(e.get("name")));
            if ("hd_tags".equals(e.get("name"))) {
                tags.add(e.get("inputParameters"));
            }
            if ("hd_box".equals(e.get("name"))) {
                boxes.add(e.get("inputParameters"));
            }
        });
        assertEquals(List.of(Map.of("tags", List.of("a"))), tags);
        assertEquals(List.of(Map.of("box", Map.of("id", "x1", "tags", List.of("a")))), boxes);
        assertFalse(String.valueOf(tasks).contains("set_paths"), String.valueOf(tasks));
        assertTrue(names.containsAll(List.of("hd_one", "hd_two")), names.toString());
    }

    @Test
    void aListNoRecordHoldsStillCompilesAfterADecision() {
        assertFalse(tasks(held("hd_not_held")).isEmpty());
        assertFalse(tasks(held("hd_not_held_if_with_calls")).isEmpty());
    }

    public static class FieldAlias {
        private final HeldTasks tasks;
        private List<String> tags;

        public FieldAlias(HeldTasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "ct_field_alias_after_silent")
        public String afterSilent(@InputParam("n") int n) {
            List<String> t = new ArrayList<>();
            t.add("a");
            this.tags = t;
            String s;
            if (n > 3) {
                s = "big";
            } else {
                s = "small";
            }
            t.add("z");
            tasks.one(s);
            return tasks.tags(this.tags);
        }

        @Workflow(name = "ct_field_alias_after_calls")
        public String afterCalls(@InputParam("n") int n) {
            this.tags = new ArrayList<>();
            this.tags.add("a");
            List<String> t = this.tags;
            if (n > 3) {
                tasks.one("x");
            } else {
                tasks.two("y");
            }
            t.add("z");
            return tasks.tags(this.tags);
        }
    }

    private static List<Object> greetNames(List<Map<String, Object>> tasks) {
        List<Object> names = new ArrayList<>();
        Entries.forEachEntry(tasks, e -> {
            if ("ct_greet".equals(e.get("name"))) {
                names.add(((Map<?, ?>) e.get("inputParameters")).get("name"));
            }
        });
        return names;
    }

    @Test
    void aFieldTheArmsSetDifferentlyIsReadThroughJava() {
        Map<Class<?>, List<String>> arms = Map.of(FieldArms.class, List.of("big", "small"), FieldSwitch.class, List.of("one", "two", "five"));
        arms.forEach((type, values) -> {
            List<Map<String, Object>> tasks = tasks(compile(type));
            assertTrue(all(tasks, "type").contains("SWITCH"), String.valueOf(tasks));
            List<Object> names = greetNames(tasks);
            assertEquals(1, names.size(), String.valueOf(tasks));
            assertTrue(String.valueOf(names.get(0)).matches("\\$\\{glue_\\d+\\.output\\.input\\.name}"), String.valueOf(names));
            values.forEach(v -> assertFalse(String.valueOf(tasks).contains(v), v + " in " + tasks));
        });
    }

    @Test
    void aFieldSetOnGluePathsIsReadThroughJavaAfterTheCall() {
        List<Object> names = greetNames(tasks(compile(FieldGlueMerge.class)));
        assertEquals(2, names.size(), String.valueOf(names));
        for (Object name : names) {
            assertTrue(String.valueOf(name).matches("\\$\\{glue_\\d+\\.output\\.input\\.name}"), String.valueOf(names));
        }
        assertEquals(2, new HashSet<>(names).size(), String.valueOf(names));
    }

    @Test
    void anIfThatLeavesAFieldAloneStillFolds() {
        Compiler.Compiled c = compile(FieldSame.class);
        List<Map<String, Object>> tasks = tasks(c);
        assertTrue(all(tasks, "taskReferenceName").contains("compute"), String.valueOf(tasks));
        assertFalse(all(tasks, "type").contains("SWITCH"), String.valueOf(tasks));
        assertNull(c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElse(null));
        assertEquals(List.of("${compute.output.result}", "x"), greetNames(tasks));
    }

    @Test
    void aHeldListInAFieldReadAfterAnIfWithCallsIsAConstant() {
        Compiler.Compiled c = compile(FieldHeld.class);
        List<Object> tags = new ArrayList<>();
        Entries.forEachEntry(tasks(c), e -> {
            if ("hd_tags".equals(e.get("name"))) {
                tags.add(e.get("inputParameters"));
            }
        });
        assertEquals(List.of(Map.of("tags", List.of("a"))), tags);
        assertNull(c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElse(null));
    }

    @Test
    void aListPassedToACallThatReturnsAValueIsJavasFromThere() {
        assertBothTagInputsComeFromGlue("es_call");
    }

    @Test
    void aListALambdaHoldsIsJavasFromThere() {
        assertBothTagInputsComeFromGlue("es_lambda");
        Compiler.Compiled c = escapes("es_lambda");
        assertFalse(String.valueOf(c.definition.get("outputParameters")).contains("none"), String.valueOf(c.definition));
        assertTrue(c.gluePoints.values().stream().anyMatch(p -> p.mayReturn), String.valueOf(c.definition));
    }

    @Test
    void aListPassedToAConstructorIsJavasFromThere() {
        assertBothTagInputsComeFromGlue("es_constructor");
    }

    @Test
    void aListOnlyAddedToStaysInTheDefinition() {
        Compiler.Compiled c = escapes("es_only_added");
        List<String> tags = List.of("a", "${check_input.output.value.name}");
        assertEquals(List.of(tags, tags), tagInputs(c));
        assertNull(c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElse(null));
    }

    @Test
    void aListPassedToJavaAfterARecordHoldsItIsRefused() {
        assertRefusedAtTheEscape("es_held_call", "heldCall", "java.util.Collections.addAll(heldTags, name);");
        assertRefusedAtTheEscape("es_held_lambda", "heldLambda", "List.of(\"a\", name).forEach(x -> lambdaTags.add(x));");
        assertRefusedAtTheEscape("es_held_constructor", "heldConstructor", "new Filler(filledTags);");
    }

    @Test
    void aCatchThatSetsALocalSendsTheDecisionToGlue() {
        Compiler.Compiled c = skipped("sk_catch");
        assertEquals(Set.of("hd_one", "hd_two"), Set.copyOf(decidingGlue(c).frontiers.values()));
        assertTrue(c.notes.stream().anyMatch(n -> n.contains("runs a try block") && n.contains("a glue task decides it")),
                c.notes.toString());
    }

    @Test
    void aListFilledInALoopReachesTheTaskThroughGlue() {
        Compiler.Compiled c = skipped("sk_loop_list");
        assertTrue(String.valueOf(inputOf(c, "hd_tags", "tags")).matches("\\$\\{glue_\\d+\\.output\\.input\\.tags}"),
                String.valueOf(tasks(c)));
    }

    @Test
    void aMapFilledInALoopReachesTheTaskThroughGlue() {
        Compiler.Compiled c = skipped("sk_loop_map");
        assertTrue(String.valueOf(inputOf(c, "hd_map", "m")).matches("\\$\\{glue_\\d+\\.output\\.input\\.m}"), String.valueOf(tasks(c)));
    }

    @Test
    void aListInAFieldFilledInALoopReachesTheTaskThroughGlue() {
        Compiler.Compiled c = skipped("sk_loop_field");
        assertTrue(String.valueOf(inputOf(c, "hd_tags", "tags")).matches("\\$\\{glue_\\d+\\.output\\.input\\.tags}"),
                String.valueOf(tasks(c)));
    }

    @Test
    void aListFilledInALoopSendsTheDecisionOnItToGlue() {
        Compiler.Compiled c = skipped("sk_loop_empty");
        assertEquals(Set.of("hd_one", "hd_two"), Set.copyOf(decidingGlue(c).frontiers.values()));
        assertTrue(c.notes.stream().anyMatch(n -> n.contains("runs a loop")), c.notes.toString());
    }

    @Test
    void aHelperThatThrowsInALoopOwesTheNextCall() {
        Compiler.Compiled c = skipped("sk_helper_throws");
        List<String> refs = all(tasks(c), "taskReferenceName");
        assertTrue(refs.subList(0, refs.indexOf("hd_one")).stream().anyMatch(r -> r.matches("glue_\\d+")), refs.toString());
        assertTrue(c.gluePoints.values().stream().anyMatch(p -> p.mayThrow), refs.toString());
    }

    @Test
    void aTryThatCatchesAnotherExceptionOwesTheNextCall() {
        Compiler.Compiled c = skipped("sk_other_catch");
        List<String> refs = all(tasks(c), "taskReferenceName");
        assertTrue(refs.subList(0, refs.indexOf("hd_one")).stream().anyMatch(r -> r.matches("glue_\\d+")), refs.toString());
        assertTrue(c.gluePoints.values().stream().anyMatch(p -> p.mayThrow), refs.toString());
    }

    @Test
    void aTaskCallInsideACatchIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_catch_task");
        assertEquals("CompilerTest$Skipped.catchTask:" + lineOf("tasks.one(\"in the catch\");"), r.site());
        assertEquals("a catch block that calls a task or the server is not compiled yet", r.reason());
        assertEquals("keep this workflow native", r.suggestion());
    }

    @Test
    void aTaskCallInsideAFinallyIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_finally_task");
        assertEquals("CompilerTest$Skipped.finallyTask:" + lineOf("tasks.one(\"in the finally\");"), r.site());
        assertEquals("a finally block that calls a task or the server is not compiled yet", r.reason());
        assertEquals("keep this workflow native", r.suggestion());
        CompileRefusal.Refusal withCatch = skippedRefusal("sk_catch_finally_task");
        assertEquals("CompilerTest$Skipped.catchFinallyTask:" + lineOf("tasks.one(\"finally of the catch\");"), withCatch.site());
        assertEquals("a finally block that calls a task or the server is not compiled yet", withCatch.reason());
    }

    @Test
    void aCatchThatReturnsIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_catch_returns");
        assertEquals("CompilerTest$Skipped.catchReturns:" + lineOf("return \"not a number\";"), r.site());
        assertEquals("a catch block that returns or throws is not compiled yet", r.reason());
        assertEquals("keep this workflow native", r.suggestion());
    }

    @Test
    void aCatchThatThrowsANewExceptionIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_catch_throws");
        assertEquals("CompilerTest$Skipped.catchThrows:" + lineOf("throw new IllegalStateException(\"not a number: \" + s);"), r.site());
        assertEquals("a catch block that returns or throws is not compiled yet", r.reason());
        assertEquals("keep this workflow native", r.suggestion());
    }

    @Test
    void aCatchThatReturnsInsideALoopIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_loop_catch_returns");
        assertEquals("CompilerTest$Skipped.loopCatchReturns:" + lineOf("return \"stopped in the loop\";"), r.site());
        assertEquals("a catch block that returns or throws is not compiled yet", r.reason());
    }

    @Test
    void aHeldListBeforeALoopIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_held_loop");
        assertEquals("CompilerTest$Skipped.heldLoop", r.site().substring(0, r.site().indexOf(':')));
        assertEquals("a loop or try block after a list or map was put in a record or another collection", r.reason());
        assertEquals("finish the list before you make the record", r.suggestion());
    }

    @Test
    void aHeldListBeforeATryIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_held_try");
        assertEquals("CompilerTest$Skipped.heldTry:" + lineOf("tryTags.add(String.valueOf(Integer.parseInt(s)));"), r.site());
        assertEquals("a loop or try block after a list or map was put in a record or another collection", r.reason());
        assertEquals("finish the list before you make the record", r.suggestion());
    }

    @Test
    void aTryWithFinallyCompiles() {
        Compiler.Compiled c = skipped("sk_finally");
        assertTrue(String.valueOf(inputOf(c, "hd_one", "x")).matches("\\$\\{glue_\\d+\\.output\\.input\\.x}"), String.valueOf(tasks(c)));
    }

    @Test
    void aHeldListALoopOrTryDoesNotReachStaysAConstant() {
        for (String workflow : List.of("sk_held_untouched", "sk_held_untouched_try")) {
            Compiler.Compiled c = skipped(workflow);
            assertEquals(Map.of("id", "x1", "tags", List.of("a")), inputOf(c, "hd_box", "box"), String.valueOf(tasks(c)));
        }
    }

    @Test
    void aLoopThatReachesAHeldListThroughItsHolderIsRefused() {
        for (String[] w : List.of(new String[] {"sk_held_record_loop", "heldRecordLoop"}, new String[] {"sk_held_helper_loop", "heldHelperLoop"},
                new String[] {"sk_held_field_loop", "heldFieldLoop"})) {
            CompileRefusal.Refusal r = skippedRefusal(w[0]);
            assertEquals("CompilerTest$Skipped." + w[1], r.site().substring(0, r.site().indexOf(':')));
            assertEquals("a loop or try block after a list or map was put in a record or another collection", r.reason());
            assertEquals("finish the list before you make the record", r.suggestion());
        }
    }

    @Test
    void aTryWithResourcesCompiles() {
        Compiler.Compiled c = skipped("sk_resource");
        assertTrue(String.valueOf(inputOf(c, "hd_one", "x")).matches("\\$\\{glue_\\d+\\.output\\.input\\.x}"), String.valueOf(tasks(c)));
    }

    @Test
    void aCatchThatThrowsWhatItCaughtCompiles() {
        Compiler.Compiled c = skipped("sk_rethrow");
        assertTrue(String.valueOf(inputOf(c, "hd_one", "x")).matches("\\$\\{glue_\\d+\\.output\\.input\\.x}"), String.valueOf(tasks(c)));
        assertTrue(c.gluePoints.values().stream().anyMatch(g -> g.mayThrow), String.valueOf(tasks(c)));
    }

    @Test
    void aListOnlyOneArmPutsInARecordStillCompiles() {
        List<Object> tags = new ArrayList<>();
        Entries.forEachEntry(tasks(held("hd_one_arm_holds")), e -> {
            if ("hd_tags".equals(e.get("name"))) {
                tags.add(e.get("inputParameters"));
            }
        });
        assertEquals(List.of(Map.of("tags", List.of("a"))), tags);
        assertFalse(tasks(held("hd_java_one_arm_holds")).isEmpty());
    }

    @Test
    void aListOnlyOneArmPutsInARecordAndTheOtherArmSharesIsReadThroughJava() {
        List<Object> tags = inputs("hd_one_arm_holds_other_arm_shares", "hd_tags");
        assertEquals(1, tags.size(), tags.toString());
        assertTrue(String.valueOf(((Map<?, ?>) tags.get(0)).get("tags")).startsWith("${glue_"), tags.toString());
    }

    @Test
    void aListOnlyOneArmPutsInARecordIsRefusedWhenChangedLater() {
        assertRefusedAtTheChange("hd_one_arm_holds_then_changed", "oneArmHoldsThenChanged", "oneArmTags.add(\"b\");");
    }

    private static Compiler.Compiled fieldListSame(String workflow) {
        return Compiler.compile(
                WorkflowSpec.of(FieldListSame.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow());
    }

    private static List<Object> tagsInputs(List<Map<String, Object>> tasks) {
        List<Object> tags = new ArrayList<>();
        Entries.forEachEntry(tasks, e -> {
            if ("hd_tags".equals(e.get("name"))) {
                tags.add(e.get("inputParameters"));
            }
        });
        return tags;
    }

    @Test
    void anIfThatLeavesAListFieldAloneStillFolds() {
        Compiler.Compiled c = fieldListSame("ct_field_list_same");
        List<Map<String, Object>> tasks = tasks(c);
        assertTrue(all(tasks, "taskReferenceName").contains("compute"), String.valueOf(tasks));
        assertFalse(all(tasks, "type").contains("SWITCH"), String.valueOf(tasks));
        assertNull(c.gluePoints.values().stream().filter(p -> !p.frontiers.isEmpty()).findFirst().orElse(null));
        assertEquals(List.of(Map.of("tags", List.of("a"))), tagsInputs(tasks));
    }

    @Test
    void aFieldListALocalAlsoHoldsIsReadThroughJavaAfterAChangeThroughTheLocal() {
        for (String workflow : List.of("ct_field_alias_after_silent", "ct_field_alias_after_calls")) {
            List<Object> tags = tagsInputs(tasks(Compiler.compile(
                    WorkflowSpec.of(FieldAlias.class).stream().filter(s -> s.name.equals(workflow)).findFirst().orElseThrow())));
            assertEquals(1, tags.size(), workflow + " " + tags);
            assertTrue(String.valueOf(((Map<?, ?>) tags.get(0)).get("tags")).startsWith("${glue_"), workflow + " " + tags);
        }
    }

    @Test
    void aFieldListTheArmsLeaveAloneIsAConstantAfterCallsAndJava() {
        for (String workflow : List.of("ct_field_list_same_calls", "ct_field_list_same_java")) {
            List<Map<String, Object>> tasks = tasks(fieldListSame(workflow));
            assertEquals(List.of(Map.of("tags", List.of("a"))), tagsInputs(tasks), workflow + " " + tasks);
        }
    }

    private static List<Object> inputsOf(Compiler.Compiled c, String task, String key) {
        List<Object> inputs = new ArrayList<>();
        Entries.forEachEntry(tasks(c), e -> {
            if (task.equals(e.get("name"))) {
                inputs.add(((Map<?, ?>) e.get("inputParameters")).get(key));
            }
        });
        return inputs;
    }

    @Test
    void aListInAnotherListPassedToJavaAfterARecordHoldsItIsRefused() {
        assertRefusedAtTheEscape("es_nested_held", "nestedHeld", "grow(outer, name);");
    }

    @Test
    void aListStoredTwiceInListsPassedToJavaInOneIsRefused() {
        assertRefusedAtTheEscape("es_two_lists_hold", "twoListsHold", "grow(holder, name);");
        assertRefusedAtTheEscape("es_twice_in_one", "twiceInOne", "grow(twice, name);");
        assertBothTagInputsComeFromGlue("es_one_list_holds");
    }

    @Test
    void aHeldListALambdaTheSdkOrTheMethodRunsHoldsStillCompiles() {
        Compiler.Compiled switched = escapes("es_switch_held");
        assertEquals(List.of(List.of("a")), inputsOf(switched, "hd_tags", "tags"));
        assertEquals(List.of(Map.of("id", "x1", "tags", List.of("a"))), inputsOf(switched, "hd_box", "box"));
        Compiler.Compiled called = escapes("es_called_lambda_held");
        assertEquals(List.of("n1"), inputsOf(called, "hd_one", "x"));
        assertEquals(List.of(Map.of("id", "x1", "tags", List.of("a"))), inputsOf(called, "hd_box", "box"));
    }

    @Test
    void aListALambdaTheCompilerRunsChangesIsReadThroughJava() {
        assertBothTagInputsComeFromGlue("es_called_lambda_changes");
        assertBothTagInputsComeFromGlue("es_switch_lambda_changes");
        assertBothTagInputsComeFromGlue("es_switch_lambda_adds");
    }

    @Test
    void aListASwitchOnArmOnlyReadsIsReadThroughJava() {
        assertBothTagInputsComeFromGlue("es_switch_reads");
    }

    @Test
    void aHeldListALambdaTheCompilerRunsChangesIsRefusedAtTheChange() {
        WorkflowSpec spec = WorkflowSpec.of(Escapes.class).stream().filter(s -> s.name.equals("es_switch_held_adds")).findFirst().orElseThrow();
        CompileRefusal.Refusal r = assertThrows(CompileRefusal.class, () -> Compiler.compile(spec)).refusals().get(0);
        assertEquals("changes a list or map after putting it in a record or another collection", r.reason());
    }

    @Test
    void aHeldListALambdaHoldsForAsyncIsRefusedAsAsync() {
        WorkflowSpec spec = WorkflowSpec.of(Escapes.class).stream().filter(s -> s.name.equals("es_async_held")).findFirst().orElseThrow();
        CompileRefusal.Refusal r = assertThrows(CompileRefusal.class, () -> Compiler.compile(spec)).refusals().get(0);
        assertEquals("async is not compiled yet", r.reason());
    }

    @Test
    void aHeldListLoggedOrReadByTheJdkStillCompiles() {
        assertEquals(List.of(Map.of("id", "x1", "tags", List.of("a"))), inputsOf(escapes("es_logged_held"), "hd_box", "box"));
        Compiler.Compiled c = escapes("es_read_only_held");
        assertEquals(List.of(Map.of("id", "x1", "tags", List.of("a"))), inputsOf(c, "hd_box", "box"));
        assertEquals(2, inputsOf(c, "hd_tags", "tags").size());
    }

    @Test
    void aListAnotherListOnlyCopiedFromIsNotHeld() {
        assertBothTagInputsComeFromGlue("es_add_all_then_fill");
    }

    @Test
    void aHeldListPassedToAHelperThatOnlyReadsItIsRefused() {
        assertRefusedAtTheEscape("es_count_after_decision", "countAfterDecision", "tasks.one(\"c\" + count(countedTags));");
    }

    @Test
    void aCatchThatJumpsOutOfItsTryIsRefused() {
        CompileRefusal.Refusal r = skippedRefusal("sk_catch_breaks");
        assertEquals("CompilerTest$Skipped.catchBreaks:" + lineOf("break done;"), r.site());
        assertEquals("a catch block that jumps out of its try is not compiled yet", r.reason());
        assertEquals("keep this workflow native", r.suggestion());
    }

    @Test
    void aCatchThatContinuesItsLoopCompiles() {
        Compiler.Compiled c = skipped("sk_catch_continues");
        assertTrue(String.valueOf(inputOf(c, "hd_one", "x")).matches("\\$\\{glue_\\d+\\.output\\.input\\.x}"), String.valueOf(tasks(c)));
    }

    @Test
    void aFinallyThatReturnsCompiles() {
        Compiler.Compiled c = skipped("sk_finally_returns");
        assertTrue(String.valueOf(inputOf(c, "hd_one", "x")).matches("\\$\\{glue_\\d+\\.output\\.input\\.x}"), String.valueOf(tasks(c)));
    }

    @Test
    void aTryThatReturnsIsRefusedWithItsOwnText() {
        CompileRefusal.Refusal r = skippedRefusal("sk_try_returns");
        assertEquals("a try block that ends the method", r.reason());
        assertEquals("compute its value in a helper method", r.suggestion());
    }

    @Test
    void aCatchThatRethrowsWithACastCompiles() {
        Compiler.Compiled c = skipped("sk_cast_rethrow");
        assertTrue(String.valueOf(inputOf(c, "hd_one", "x")).matches("\\$\\{glue_\\d+\\.output\\.input\\.x}"), String.valueOf(tasks(c)));
    }
}
