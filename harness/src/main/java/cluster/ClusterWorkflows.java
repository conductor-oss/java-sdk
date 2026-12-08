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
package cluster;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Future;

import org.conductoross.conductor.sdk.Signal;
import org.conductoross.conductor.sdk.Variable;
import org.conductoross.conductor.sdk.Workers;
import org.conductoross.conductor.sdk.Workflow;

import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.async;
import static org.conductoross.conductor.sdk.Conductor.awaitCondition;
import static org.conductoross.conductor.sdk.Conductor.child;
import static org.conductoross.conductor.sdk.Conductor.fanOut;
import static org.conductoross.conductor.sdk.Conductor.join;
import static org.conductoross.conductor.sdk.Conductor.now;
import static org.conductoross.conductor.sdk.Conductor.once;
import static org.conductoross.conductor.sdk.Conductor.random;
import static org.conductoross.conductor.sdk.Conductor.sleep;

/**
 * Six small native workflows that the cluster chaos test ({@code cluster.ClusterChaosTest}) runs
 * while servers and workers are killed. Each is a few lines, and between them they hold what an
 * execution must carry from one worker to another:
 *
 * <table>
 *   <caption>What each workflow holds</caption>
 *   <tr><td>{@link Routing}</td><td>{@code if}, {@code switch}, an {@code if} inside a case, an
 *       early return, a timer inside a case</td></tr>
 *   <tr><td>{@link Batching}</td><td>a {@code for} loop with {@code continue} and {@code break}, an
 *       {@code if}/{@code else} in every pass, a timer in some passes, a {@code while} whose
 *       condition is a task, totals kept in local variables</td></tr>
 *   <tr><td>{@link Forking}</td><td>three lanes and a join (one lane a chain of two tasks, one a
 *       timer and a long task), a fan-out with an {@code if} in each branch, a second fork after
 *       the join</td></tr>
 *   <tr><td>{@link Approval}</td><td>a long task, a timer, a wait for a signal that comes or
 *       times out, and a decision on what the signal said</td></tr>
 *   <tr><td>{@link Effects}</td><td>{@code once}, {@code random()} and {@code now()}: values made
 *       once and used by later tasks and by an {@code if}</td></tr>
 *   <tr><td>{@link Shipping}</td><td>the others combined: a child in a lane, a child inside an
 *       {@code if} inside a loop</td></tr>
 * </table>
 *
 * Every task is a pure function of its input, so a task that runs twice (its worker died before
 * its result arrived) gives the same result, and every execution has one right answer whatever is
 * killed. {@link Effects} is the exception: its answer holds a random token, and what must hold
 * is that the token is the same wherever it is used.
 *
 * <p>The tasks' response timeout is five seconds: a task whose worker died is given to another
 * worker five seconds after it was taken, not after the default hour.
 */
public final class ClusterWorkflows {

    private ClusterWorkflows() {}

    /** Milliseconds a long task works for; a short one a twentieth of it. Zero: no work at all. */
    static final long WORK_MILLIS = Long.parseLong(System.getenv().getOrDefault("CC_WORK_MILLIS", "0"));

    /** Adds the workflows and their tasks to a host that is about to start. */
    public static Workers host(Workers workers) {
        return workers.workflows(Routing.class, Batching.class, Forking.class, Approval.class, Effects.class, Shipping.class)
                .tasks(new Tasks());
    }

    public record Order(String id, int amount, String tier) {}

    public record Batch(String id, List<String> items) {}

    public record Packed(List<String> done, int total, int polls) {}

    public record Plan(String id, List<String> parts) {}

    public record Request(String id, int waitSeconds) {}

    public record Receipt(String token, boolean lucky, String charged, String bonus, String emailed, boolean dated) {}

    public record Shipment(String id, List<Order> orders) {}

    public static class Tasks {

        @WorkerTask(value = "cc_risk", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public int risk(String id, int amount) {
            work(false);
            return amount % 100;
        }

        @WorkerTask(value = "cc_express", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String express(String id) {
            work(false);
            return "express(" + id + ")";
        }

        @WorkerTask(value = "cc_standard", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String standard(String id) {
            work(false);
            return "standard(" + id + ")";
        }

        @WorkerTask(value = "cc_economy", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String economy(String id) {
            work(false);
            return "economy(" + id + ")";
        }

        @WorkerTask(value = "cc_review", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String review(String lane) {
            work(false);
            return "reviewed " + lane;
        }

        @WorkerTask(value = "cc_ship", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String ship(String id, String lane) {
            work(true);
            return id + " by " + lane;
        }

        @WorkerTask(value = "cc_weigh", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public int weigh(String item) {
            work(false);
            return item.length();
        }

        @WorkerTask(value = "cc_pack", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String pack(String item) {
            work(false);
            return "box[" + item + "]";
        }

        @WorkerTask(value = "cc_bag", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String bag(String item) {
            work(false);
            return "bag[" + item + "]";
        }

        /** Answers with the number of polls before it: the caller polls until that is 3. */
        @WorkerTask(value = "cc_poll", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public int poll(String id, int before) {
            work(false);
            return before;
        }

        @WorkerTask(value = "cc_quote", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String quote(String id) {
            work(false);
            return "quote(" + id + ")";
        }

        @WorkerTask(value = "cc_draft", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String draft(String id) {
            work(false);
            return "draft(" + id + ")";
        }

        @WorkerTask(value = "cc_sign", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String sign(String draft) {
            work(false);
            return "signed " + draft;
        }

        @WorkerTask(value = "cc_survey", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String survey(String id) {
            work(true);
            return "survey(" + id + ")";
        }

        @WorkerTask(value = "cc_seal", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String seal(String id, int parts) {
            work(false);
            return id + " sealed with " + parts;
        }

        @WorkerTask(value = "cc_prepare", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String prepare(String id) {
            work(true);
            return "draft of " + id;
        }

        @WorkerTask(value = "cc_publish", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String publish(String draft) {
            work(false);
            return "published " + draft;
        }

        @WorkerTask(value = "cc_archive", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String archive(String draft) {
            work(false);
            return "archived " + draft;
        }

        /** A payment: the provider charges a key once, so a second run with the same key is no second charge. */
        @WorkerTask(value = "cc_charge", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String charge(String id, String token) {
            effect("charge", id, token);
            work(true);
            return "charged " + id + " with " + token;
        }

        @WorkerTask(value = "cc_bonus", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String bonus(String id, String token) {
            effect("bonus", id, token);
            work(false);
            return "bonus for " + id + " with " + token;
        }

        @WorkerTask(value = "cc_email", retryCount = 8, retryDelaySeconds = 1, responseTimeoutSeconds = 5)
        public String email(String id, String token) {
            effect("email", id, token);
            work(false);
            return "emailed " + id + " about " + token;
        }

        private static void work(boolean longTask) {
            long millis = longTask ? WORK_MILLIS : WORK_MILLIS / 20;
            if (millis > 0) {
                try {
                    Thread.sleep(millis);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    // ---------------------------------------------------------------- decisions

    public static class Routing {
        private final Tasks tasks;

        public Routing(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cc_route")
        public String route(Order order) {
            if (order.amount() <= 0) {
                return order.id() + " rejected";
            }
            int risk = tasks.risk(order.id(), order.amount());
            String lane;
            switch (order.tier()) {
                case "gold" -> {
                    lane = tasks.express(order.id());
                    if (risk > 50) {
                        lane = tasks.review(lane);
                    }
                }
                case "silver" -> lane = tasks.standard(order.id());
                default -> {
                    sleep(Duration.ofSeconds(2));
                    lane = tasks.economy(order.id());
                }
            }
            if (risk > 80 && order.amount() > 500) {
                lane = tasks.review(lane);
            }
            return tasks.ship(order.id(), lane);
        }
    }

    // ---------------------------------------------------------------- loops

    public static class Batching {
        private final Tasks tasks;

        public Batching(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cc_batch")
        public Packed batch(Batch batch) {
            List<String> done = new ArrayList<>();
            int total = 0;
            for (String item : batch.items()) {
                if (item.startsWith("skip")) {
                    continue;
                }
                if (item.equals("stop")) {
                    break;
                }
                int weight = tasks.weigh(item);
                if (weight > 4) {
                    done.add(tasks.pack(item));
                } else {
                    done.add(tasks.bag(item));
                }
                total += weight;
                if (total > 12) {
                    sleep(Duration.ofSeconds(1));
                }
            }
            int polls = 0;
            while (tasks.poll(batch.id(), polls) < 3) {
                polls++;
            }
            return new Packed(done, total, polls);
        }
    }

    // ---------------------------------------------------------------- fork and join

    public static class Forking {
        private final Tasks tasks;

        public Forking(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cc_fork")
        public String fork(Plan plan) {
            Future<String> quick = async(() -> tasks.quote(plan.id()));
            Future<String> chain = async(() -> tasks.sign(tasks.draft(plan.id())));
            Future<String> slow = async(() -> {
                sleep(Duration.ofSeconds(2));
                return tasks.survey(plan.id());
            });
            join(quick, chain, slow);
            List<String> built = fanOut(plan.parts(), part -> {
                if (tasks.weigh(part) > 4) {
                    return tasks.pack(part);
                }
                return tasks.bag(part);
            });
            Future<String> late = async(() -> tasks.quote("late " + plan.id()));
            String sealed = tasks.seal(plan.id(), built.size());
            join(late);
            return String.join(" | ", quick.resultNow(), chain.resultNow(), slow.resultNow(), String.join(",", built),
                    sealed, late.resultNow());
        }
    }

    // ---------------------------------------------------------------- waits

    public static class Approval {
        private final Tasks tasks;

        @Variable private String decision;

        public Approval(Tasks tasks) {
            this.tasks = tasks;
        }

        /** Sets what was decided: sent twice, it is decided once. */
        @Signal("decide")
        public void decide(String decision) {
            this.decision = decision;
        }

        @Workflow(name = "cc_approval")
        public String approve(Request request) {
            String draft = tasks.prepare(request.id());
            sleep(Duration.ofSeconds(2));
            boolean decided = awaitCondition(() -> decision != null, Duration.ofSeconds(request.waitSeconds()));
            if (!decided) {
                return request.id() + " not decided";
            }
            if (decision.equals("yes")) {
                return tasks.publish(draft);
            }
            return tasks.archive(draft);
        }
    }

    // ---------------------------------------------------------------- side effects

    public static class Effects {
        private final Tasks tasks;

        public Effects(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cc_effects")
        public Receipt pay(String id) {
            String token = once("token", () -> {
                String made = "TK-" + UUID.randomUUID();
                effect("minted", id, made);
                return made;
            });
            boolean lucky = random() < 0.5;
            Instant at = now();
            String charged = tasks.charge(id, token);
            String bonus = null;
            if (lucky) {
                bonus = tasks.bonus(id, token);
            }
            sleep(Duration.ofSeconds(2));
            String emailed = tasks.email(id, token);
            return new Receipt(token, lucky, charged, bonus, emailed, !now().isBefore(at));
        }
    }

    // ---------------------------------------------------------------- sub-workflows

    public static class Shipping {
        private final Tasks tasks;

        public Shipping(Tasks tasks) {
            this.tasks = tasks;
        }

        @Workflow(name = "cc_shipping")
        public List<String> ship(Shipment shipment) {
            List<String> ids = new ArrayList<>();
            for (Order order : shipment.orders()) {
                ids.add(order.id());
            }
            Future<Packed> packing = async(() -> child(Batching::batch, new Batch(shipment.id(), ids)));
            List<String> out = new ArrayList<>();
            for (Order order : shipment.orders()) {
                if (order.amount() > 100) {
                    out.add(child(Routing::route, order));
                } else {
                    out.add(tasks.bag(order.id()));
                }
            }
            join(packing);
            out.add("packed " + packing.resultNow().done().size() + " weighing " + packing.resultNow().total());
            return out;
        }
    }

    /**
     * Notes something done to the world in {@code $LEDGER_DIR/effects.log}, one line each:
     * {@code <what> <id> <key>}. The test reads it to see with which key each effect was made,
     * however often it was made. Without {@code LEDGER_DIR} nothing is noted.
     */
    static void effect(String what, String id, String key) {
        String dir = System.getenv("LEDGER_DIR");
        if (dir == null || dir.isBlank()) {
            return;
        }
        try {
            Files.writeString(Path.of(dir, "effects.log"), what + " " + id + " " + key + "\n", StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }
}
