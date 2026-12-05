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
package org.conductoross.conductor.sdk.testing;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Random faults on the hosts of an in-memory server while executions run, from a seed: a host is
 * killed and comes back as a new process, or is cut off from the server and reconnects, one fault
 * at a time, so that one host is always up. What a durable workflow promises is that none of this
 * shows in its result: each execution ends as it does without faults.
 *
 * <pre>{@code
 * DurableTestEnvironment env = DurableTestEnvironment.inMemoryServer().hosts(3)
 *         .workflows(Booking.class).tasks(new BookingTasks());
 * try (Chaos chaos = env.chaos(42).every(Duration.ofMillis(100)).start()) {
 *     assertEquals(expected, env.start(Booking::book, trip).result());
 * }
 * }</pre>
 *
 * A task a killed host was running runs again on another host: tasks are run at least once, so
 * make them idempotent. The faults are random but their sequence is the seed's; when they land
 * relative to the executions depends on timing.
 */
public final class Chaos implements AutoCloseable {

    private final DurableTestEnvironment env;
    private final Random random;
    private Duration every = Duration.ofMillis(200);
    private Duration lasting = Duration.ofMillis(300);
    private volatile boolean running;
    private volatile Thread thread;
    private final List<String> log = new CopyOnWriteArrayList<>();

    Chaos(DurableTestEnvironment env, long seed) {
        this.env = env;
        this.random = new Random(seed);
    }

    /** The mean wait from the end of one fault to the start of the next; 200 ms by default. */
    public Chaos every(Duration mean) {
        this.every = mean;
        return this;
    }

    /** How long a host stays down or cut off: from 1 ms up to this; 300 ms by default. */
    public Chaos lasting(Duration max) {
        this.lasting = max;
        return this;
    }

    /** Starts injecting faults, on a thread of its own, until {@link #close()}. */
    public Chaos start() {
        if (thread != null) {
            throw new IllegalStateException("this chaos has started already");
        }
        running = true;
        thread = Thread.ofVirtual().name("chaos").start(this::run);
        return this;
    }

    private void run() {
        while (running) {
            sleep(Math.max(1, (long) (-Math.log(1 - random.nextDouble()) * every.toMillis())));
            if (!running) {
                return;
            }
            List<DurableTestEnvironment.Host> up = new ArrayList<>();
            for (DurableTestEnvironment.Host h : env.currentHosts()) {
                if (h.up() && !h.partitioned()) {
                    up.add(h);
                }
            }
            if (up.size() < 2) {
                continue; // one host stays up
            }
            DurableTestEnvironment.Host target = up.get(random.nextInt(up.size()));
            long down = Math.max(1, (long) (random.nextDouble() * lasting.toMillis()));
            if (random.nextBoolean()) {
                log.add("kill " + target.name() + ", back after " + down + " ms");
                target.kill();
                sleep(down);
                target.start();
            } else {
                log.add("cut off " + target.name() + " for " + down + " ms");
                target.partition();
                sleep(down);
                target.heal();
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** The faults injected so far, in order. */
    public List<String> log() {
        return List.copyOf(log);
    }

    /** Stops the faults and brings every host back up and connected. */
    @Override
    public void close() {
        stop();
        for (DurableTestEnvironment.Host h : env.allHosts()) {
            h.heal();
            h.start();
        }
    }

    /** Stops the faults, leaving the hosts as they are: when the environment stops. */
    void stop() {
        running = false;
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
