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

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowFailedException;

import com.netflix.conductor.sdk.workflow.task.InputParam;

import compiled.Fixtures.Region;
import compiled.Fixtures.Tasks;

import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.http;
import static org.conductoross.conductor.sdk.Conductor.llm;
import static org.conductoross.conductor.sdk.Conductor.sleep;
import static org.conductoross.conductor.sdk.Conductor.startWorkflow;
import static org.conductoross.conductor.sdk.Conductor.task;
import static org.conductoross.conductor.sdk.Conductor.workflowId;

/**
 * The conformance workflows of the compiled workflow language: with {@link Fixtures} and {@link
 * AdversarialFixtures} they use every entry of its specification ({@code language.json}), and each
 * runs as a native workflow and as a compiled one, which must end alike. {@code SpecCoverageTest}
 * fails when an entry of the specification is used by none of them.
 */
public final class Conformance {

    private Conformance() {}

    // ------------------------------------------------------------------ numbers

    /** int arithmetic and comparisons on run-time values: every operator, with overflow and negative operands. */
    public static class Ints {
        private final Tasks tasks;

        public Ints(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_ints_native")
        public String nativeRun(@InputParam("a") int a, @InputParam("b") int b) {
            int sum = a + b;
            int less = a - b;
            less++;
            int rest = a % 7;
            int bits = (a & b) | (a ^ 1000);
            int shifts = (a << 3) + (a >> 2) + (a >>> 1);
            String order = a != b ? (a < b ? "less" : "more") : "same";
            String atLeast = a >= b ? "at least" : "under";
            String atMost = a <= b ? "at most" : "over";
            String sign = a >= 0 ? "zero or more" : "negative";
            String small = a <= 0 ? "zero or less" : "positive";
            return tasks.echo(sum + " " + less + " " + rest + " " + -a + " " + bits + " " + shifts + " " + order + " " + atLeast + " "
                    + atMost + " " + sign + " " + small + " " + String.valueOf(b));
        }

        @Workflow(name = "cs_ints", compiled = true)
        public String compiledRun(@InputParam("a") int a, @InputParam("b") int b) {
            int sum = a + b;
            int less = a - b;
            less++;
            int rest = a % 7;
            int bits = (a & b) | (a ^ 1000);
            int shifts = (a << 3) + (a >> 2) + (a >>> 1);
            String order = a != b ? (a < b ? "less" : "more") : "same";
            String atLeast = a >= b ? "at least" : "under";
            String atMost = a <= b ? "at most" : "over";
            String sign = a >= 0 ? "zero or more" : "negative";
            String small = a <= 0 ? "zero or less" : "positive";
            return tasks.echo(sum + " " + less + " " + rest + " " + -a + " " + bits + " " + shifts + " " + order + " " + atLeast + " "
                    + atMost + " " + sign + " " + small + " " + String.valueOf(b));
        }
    }

    /** double arithmetic on run-time values, compared: with infinities and NaN. */
    public static class DoubleMath {
        private final Tasks tasks;

        public DoubleMath(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_double_math_native")
        public String nativeRun(@InputParam("x") double x, @InputParam("y") double y, @InputParam("n") int n) {
            double total = x + y;
            String size = total > 10.0 ? "big" : "small";
            String gap = x - y < 1.0 ? "close" : "far";
            String ratio = x / y >= 2 ? "twice" : "less";
            String rest = x % y == 0 ? "divides" : "rest";
            String scaled = n * 1.5 > x ? "n" : "x";
            return tasks.echo(size + " " + gap + " " + ratio + " " + rest + " " + scaled);
        }

        @Workflow(name = "cs_double_math", compiled = true)
        public String compiledRun(@InputParam("x") double x, @InputParam("y") double y, @InputParam("n") int n) {
            double total = x + y;
            String size = total > 10.0 ? "big" : "small";
            String gap = x - y < 1.0 ? "close" : "far";
            String ratio = x / y >= 2 ? "twice" : "less";
            String rest = x % y == 0 ? "divides" : "rest";
            String scaled = n * 1.5 > x ? "n" : "x";
            return tasks.echo(size + " " + gap + " " + ratio + " " + rest + " " + scaled);
        }
    }

    /** long arithmetic and the casts between number types, on constants: the compiler computes them as the JVM does. */
    public static class Longs {
        private final Tasks tasks;

        public Longs(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_longs_native")
        public String nativeRun(@InputParam("tag") String tag) {
            long zero = 0L;
            long big = 5_000_000_000L;
            long a;
            long b;
            a = b = big;
            int seconds = 90;
            long millis = seconds * 1000L;
            long sum = a + millis - zero;
            long q = sum / 7L;
            long r = sum % 7L;
            long neg = -q;
            int small = (int) r;
            char letter = (char) ('a' + small);
            double half = millis / 2.0;
            int whole = (int) half;
            long back = (long) half;
            String sign = neg < zero ? "negative" : "not negative";
            return tasks.echo(tag + " " + b + " " + sum + " " + q + " " + r + " " + neg + " " + small + " " + letter + " " + whole + " "
                    + back + " " + sign);
        }

        @Workflow(name = "cs_longs", compiled = true)
        public String compiledRun(@InputParam("tag") String tag) {
            long zero = 0L;
            long big = 5_000_000_000L;
            long a;
            long b;
            a = b = big;
            int seconds = 90;
            long millis = seconds * 1000L;
            long sum = a + millis - zero;
            long q = sum / 7L;
            long r = sum % 7L;
            long neg = -q;
            int small = (int) r;
            char letter = (char) ('a' + small);
            double half = millis / 2.0;
            int whole = (int) half;
            long back = (long) half;
            String sign = neg < zero ? "negative" : "not negative";
            return tasks.echo(tag + " " + b + " " + sum + " " + q + " " + r + " " + neg + " " + small + " " + letter + " " + whole + " "
                    + back + " " + sign);
        }
    }

    // ------------------------------------------------------------------ types and boxes

    public record Wide(long count, Long boxedCount, Double ratio, Integer n, Boolean flag, Character mark, Map<String, String> labels,
            Object extra) {}

    /** Every number, boolean and char type as it arrives from outside, boxed and unboxed. */
    public static class Types {
        private final Tasks tasks;

        public Types(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_types_native")
        public String nativeRun(Wide w) {
            tasks.total(w.count());
            long count = w.boxedCount();
            Long boxed = w.count();
            double ratio = w.ratio();
            boolean on = w.flag();
            Boolean again = on;
            char mark = w.mark();
            int n = w.n();
            String kind = Objects.requireNonNull(w.labels().get("kind"), "no kind");
            Objects.requireNonNull(w.extra());
            String band = ratio > 0.5 ? "high" : "low";
            String state = on ? "on" : "off";
            return tasks.show(List.of(count, boxed, band, state, again, mark, n + 1, kind, w.extra()));
        }

        @Workflow(name = "cs_types", compiled = true)
        public String compiledRun(Wide w) {
            tasks.total(w.count());
            long count = w.boxedCount();
            Long boxed = w.count();
            double ratio = w.ratio();
            boolean on = w.flag();
            Boolean again = on;
            char mark = w.mark();
            int n = w.n();
            String kind = Objects.requireNonNull(w.labels().get("kind"), "no kind");
            Objects.requireNonNull(w.extra());
            String band = ratio > 0.5 ? "high" : "low";
            String state = on ? "on" : "off";
            return tasks.show(List.of(count, boxed, band, state, again, mark, n + 1, kind, w.extra()));
        }

        @Workflow(name = "cs_long_result_native")
        public long nativeCount(Wide w) {
            return w.count();
        }

        @Workflow(name = "cs_long_result", compiled = true)
        public long compiledCount(Wide w) {
            return w.count();
        }

        @Workflow(name = "cs_double_result_native")
        public double nativeRatio(Wide w) {
            return w.ratio();
        }

        @Workflow(name = "cs_double_result", compiled = true)
        public double compiledRatio(Wide w) {
            return w.ratio();
        }
    }

    // ------------------------------------------------------------------ values written into text

    public record Mixed(String label, long count, Long boxed, int n, char mark, boolean flag, Region region, List<String> items,
            List<Integer> numbers, Map<String, String> labels) {}

    /** What may be written into text: a long, a value beside text and beside one the workflow computed, text built from text. */
    public static class TextForms {
        private final Tasks tasks;

        public TextForms(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_text_long_native")
        public String nativeLong(Mixed m) {
            return tasks.echo("count " + m.count() + " boxed " + m.boxed() + " region " + m.region());
        }

        @Workflow(name = "cs_text_long", compiled = true)
        public String compiledLong(Mixed m) {
            return tasks.echo("count " + m.count() + " boxed " + m.boxed() + " region " + m.region());
        }

        @Workflow(name = "cs_text_long_js_native")
        public String nativeLongBesideText(Mixed m) {
            return tasks.echo(m.label() + " count " + m.count() + " boxed " + m.boxed() + " flag " + m.flag());
        }

        @Workflow(name = "cs_text_long_js", compiled = true)
        public String compiledLongBesideText(Mixed m) {
            return tasks.echo(m.label() + " count " + m.count() + " boxed " + m.boxed() + " flag " + m.flag());
        }

        @Workflow(name = "cs_text_beside_native")
        public String nativeBeside(Mixed m) {
            return tasks.echo("count " + m.count() + " next " + (m.n() + 1) + " mark " + m.mark() + " flag " + m.flag());
        }

        @Workflow(name = "cs_text_beside", compiled = true)
        public String compiledBeside(Mixed m) {
            return tasks.echo("count " + m.count() + " next " + (m.n() + 1) + " mark " + m.mark() + " flag " + m.flag());
        }

        @Workflow(name = "cs_text_nested_native")
        public String nativeNested(Mixed m) {
            String next = "next " + (m.n() + 1) + " mark " + m.mark();
            return tasks.echo(next + " | " + m.n() + " | " + next);
        }

        @Workflow(name = "cs_text_nested", compiled = true)
        public String compiledNested(Mixed m) {
            String next = "next " + (m.n() + 1) + " mark " + m.mark();
            return tasks.echo(next + " | " + m.n() + " | " + next);
        }

        @Workflow(name = "cs_text_choice_native")
        public String nativeChoice(Mixed m) {
            return tasks.echo("n=" + m.n() + (m.n() == 7 ? " seven" : " other") + " " + (m.n() + 1));
        }

        @Workflow(name = "cs_text_choice", compiled = true)
        public String compiledChoice(Mixed m) {
            return tasks.echo("n=" + m.n() + (m.n() == 7 ? " seven" : " other") + " " + (m.n() + 1));
        }

        @Workflow(name = "cs_text_kept_native")
        public String nativeKept(Mixed m) {
            String rest = (m.n() % 7) + "12";
            String same = "eq:" + "first".equals(m.label());
            tasks.echo("between");
            return tasks.echo("r|" + rest + "|" + same);
        }

        @Workflow(name = "cs_text_kept", compiled = true)
        public String compiledKept(Mixed m) {
            String rest = (m.n() % 7) + "12";
            String same = "eq:" + "first".equals(m.label());
            tasks.echo("between");
            return tasks.echo("r|" + rest + "|" + same);
        }
    }

    // ------------------------------------------------------------------ text, lists and enums

    public record TextIn(String s, String t, boolean flag, char mark, Region region, List<String> items) {}

    /** The String methods, an enum's constants and a switch on an enum, on run-time values. */
    public static class Texts {
        private final Tasks tasks;

        public Texts(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_texts_native")
        public String nativeRun(TextIn in) {
            String where = in.s().startsWith(in.t()) ? "starts" : in.s().endsWith(in.t()) ? "ends" : in.s().contains(in.t()) ? "has" : "none";
            String flags = String.valueOf(in.flag()) + String.valueOf(in.mark());
            String first = in.items().isEmpty() ? "empty" : in.items().get(0);
            String zone = in.region() == Region.EU ? "eu" : in.region() != Region.US ? "other" : "us";
            String name;
            switch (in.region()) {
                case EU:
                    name = Region.EU.name();
                    break;
                case US:
                    name = "us" + Region.US.ordinal();
                    break;
                default:
                    name = "apac";
                    break;
            }
            return tasks.echo(where + " " + flags + " " + first + " " + zone + " " + name);
        }

        @Workflow(name = "cs_texts", compiled = true)
        public String compiledRun(TextIn in) {
            String where = in.s().startsWith(in.t()) ? "starts" : in.s().endsWith(in.t()) ? "ends" : in.s().contains(in.t()) ? "has" : "none";
            String flags = String.valueOf(in.flag()) + String.valueOf(in.mark());
            String first = in.items().isEmpty() ? "empty" : in.items().get(0);
            String zone = in.region() == Region.EU ? "eu" : in.region() != Region.US ? "other" : "us";
            String name;
            switch (in.region()) {
                case EU:
                    name = Region.EU.name();
                    break;
                case US:
                    name = "us" + Region.US.ordinal();
                    break;
                default:
                    name = "apac";
                    break;
            }
            return tasks.echo(where + " " + flags + " " + first + " " + zone + " " + name);
        }
    }

    public record Loose(String name, Region region, Object any) {}

    /** Null tests, a checked cast, equality, and a switch that covers every constant of an enum. */
    public static class Checks {
        private final Tasks tasks;

        public Checks(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_checks_native")
        public String nativeRun(Loose in) {
            String who = in.name() == null ? "nobody" : in.name();
            String size = in.name() != null && in.name().length() > 3 ? "long" : "short";
            String text = (String) in.any();
            String same = Objects.equals(in.name(), text) ? "same" : "other";
            String eu = in.region().equals(Region.EU) ? "eu" : "not eu";
            String lane = switch (in.region()) {
                case EU -> "a";
                case US -> "b";
                case APAC -> "c";
            };
            return tasks.echo(who + " " + size + " " + text + " " + same + " " + eu + " " + lane);
        }

        @Workflow(name = "cs_checks", compiled = true)
        public String compiledRun(Loose in) {
            String who = in.name() == null ? "nobody" : in.name();
            String size = in.name() != null && in.name().length() > 3 ? "long" : "short";
            String text = (String) in.any();
            String same = Objects.equals(in.name(), text) ? "same" : "other";
            String eu = in.region().equals(Region.EU) ? "eu" : "not eu";
            String lane = switch (in.region()) {
                case EU -> "a";
                case US -> "b";
                case APAC -> "c";
            };
            return tasks.echo(who + " " + size + " " + text + " " + same + " " + eu + " " + lane);
        }
    }

    /** The JDK calls the compiler makes itself, on constants. */
    public static class Constants {
        private final Tasks tasks;

        public Constants(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_constants_native")
        public String nativeRun(@InputParam("tag") String tag) {
            sleep(Duration.ofMillis(1_000));
            boolean known = Set.of("gold", "silver").contains("gold");
            String joined = String.join(",", List.of("a", "b"));
            int hash = "polygenelubricants".hashCode();
            return tasks.echo(tag + " " + known + " " + joined + " " + hash);
        }

        @Workflow(name = "cs_constants", compiled = true)
        public String compiledRun(@InputParam("tag") String tag) {
            sleep(Duration.ofMillis(1_000));
            boolean known = Set.of("gold", "silver").contains("gold");
            String joined = String.join(",", List.of("a", "b"));
            int hash = "polygenelubricants".hashCode();
            return tasks.echo(tag + " " + known + " " + joined + " " + hash);
        }
    }

    // ------------------------------------------------------------------ ends

    /** Each exception class a compiled workflow may throw. */
    public static class Throws {
        private final Tasks tasks;

        public Throws(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_throws_native")
        public String nativeRun(@InputParam("kind") String kind) {
            switch (kind) {
                case "runtime":
                    throw new RuntimeException("runtime " + kind);
                case "unsupported":
                    throw new UnsupportedOperationException("not supported: " + kind);
                case "failed":
                    throw new WorkflowFailedException("failed as asked");
                case "state":
                    throw new IllegalStateException("bad state");
                default:
                    return tasks.echo(kind);
            }
        }

        @Workflow(name = "cs_throws", compiled = true)
        public String compiledRun(@InputParam("kind") String kind) {
            switch (kind) {
                case "runtime":
                    throw new RuntimeException("runtime " + kind);
                case "unsupported":
                    throw new UnsupportedOperationException("not supported: " + kind);
                case "failed":
                    throw new WorkflowFailedException("failed as asked");
                case "state":
                    throw new IllegalStateException("bad state");
                default:
                    return tasks.echo(kind);
            }
        }
    }

    // ------------------------------------------------------------------ steps

    /** The workflow the Steps fixture runs as a child and starts. */
    public static class Leaf {
        private final Tasks tasks;

        public Leaf(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_leaf")
        public String run(@InputParam("text") String text) {
            return tasks.echo("leaf " + text);
        }
    }

    /** A child, a started workflow, a task by name with its own ref, a lambda the code calls, and the workflow's id. */
    public static class Steps {
        private final Tasks tasks;

        public Steps(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_steps_native")
        public String nativeRun(@InputParam("text") String text) {
            String fromChild = child(Leaf::run, text);
            startWorkflow(Leaf::run, text);
            startWorkflow("cs_leaf", 1, Map.of("text", "by name"));
            Map<String, Object> named = task("cf_echo").ref("named").input("text", text).asMap();
            Supplier<String> later = () -> tasks.echo("later " + text);
            String lambda = later.get();
            int idLength = tasks.count(workflowId());
            return tasks.show(List.of(fromChild, named, lambda, idLength));
        }

        @Workflow(name = "cs_steps", compiled = true)
        public String compiledRun(@InputParam("text") String text) {
            String fromChild = child(Leaf::run, text);
            startWorkflow(Leaf::run, text);
            startWorkflow("cs_leaf", 1, Map.of("text", "by name"));
            Map<String, Object> named = task("cf_echo").ref("named").input("text", text).asMap();
            Supplier<String> later = () -> tasks.echo("later " + text);
            String lambda = later.get();
            int idLength = tasks.count(workflowId());
            return tasks.show(List.of(fromChild, named, lambda, idLength));
        }
    }

    public record RemoteOrder(String id, String customer, String status) {}

    public record Booked(String orderId, String carrier, String requestId) {}

    /** HTTP: a GET and a POST with a header, a body and retries, read as a record and passed on as JSON. */
    public static class Http {
        private final Tasks tasks;

        public Http(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_http_native")
        public String nativeRun(@InputParam("base") String base, @InputParam("order") String order) {
            RemoteOrder found = http("find").get(base + "/orders/" + order).header("X-Request-Id", "r-" + order)
                    .retries(2, Duration.ofSeconds(1)).as(RemoteOrder.class);
            Booked booked = http("book").post(base + "/shipments").body(Map.of("orderId", found.id()))
                    .header("X-Request-Id", "r-" + order).retries(2, Duration.ofMinutes(1)).as(Booked.class);
            String raw = tasks.sorted(http("raw").get(base + "/orders/" + order).retries(2, Duration.ofHours(1)).asJson());
            return tasks.echo(found.customer() + " " + found.status() + " " + booked.carrier() + " " + booked.orderId() + " "
                    + booked.requestId() + " " + raw);
        }

        @Workflow(name = "cs_http", compiled = true)
        public String compiledRun(@InputParam("base") String base, @InputParam("order") String order) {
            RemoteOrder found = http("find").get(base + "/orders/" + order).header("X-Request-Id", "r-" + order)
                    .retries(2, Duration.ofSeconds(1)).as(RemoteOrder.class);
            Booked booked = http("book").post(base + "/shipments").body(Map.of("orderId", found.id()))
                    .header("X-Request-Id", "r-" + order).retries(2, Duration.ofMinutes(1)).as(Booked.class);
            String raw = tasks.sorted(http("raw").get(base + "/orders/" + order).retries(2, Duration.ofHours(1)).asJson());
            return tasks.echo(found.customer() + " " + found.status() + " " + booked.carrier() + " " + booked.orderId() + " "
                    + booked.requestId() + " " + raw);
        }
    }

    public record Route(String team, String reason, boolean urgent) {}

    static final String ROUTER = "litellm/ticket-router";
    static final String ROUTING = """
            Route the ticket to one team: billing, technical or shipping, else human. Answer with JSON:
            {"team": ..., "reason": ..., "urgent": true when the customer says it is urgent}.""";

    /** An LLM call whose answer is read as a record. */
    public static class Llm {
        private final Tasks tasks;

        public Llm(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cs_llm_native")
        public String nativeRun(@InputParam("message") String message) {
            Route route = llm("classify").model(ROUTER).system(ROUTING).prompt(message).retries(2, Duration.ofDays(1)).as(Route.class);
            return tasks.echo(route.team() + " " + route.urgent());
        }

        @Workflow(name = "cs_llm", compiled = true)
        public String compiledRun(@InputParam("message") String message) {
            Route route = llm("classify").model(ROUTER).system(ROUTING).prompt(message).retries(2, Duration.ofDays(1)).as(Route.class);
            return tasks.echo(route.team() + " " + route.urgent());
        }
    }
}
