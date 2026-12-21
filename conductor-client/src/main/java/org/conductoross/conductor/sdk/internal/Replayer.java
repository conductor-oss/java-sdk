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

import java.io.Serializable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.HumanOutcome;
import org.conductoross.conductor.sdk.NonDeterminismException;
import org.conductoross.conductor.sdk.TaskFailure;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.objectweb.asm.Type;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Runs workflow code against an execution's recorded tasks and produces the next fragment.
 *
 * <p>A continuation is processed by re-running the workflow method from the top. Each lane (the
 * workflow method, and each {@code async} block) runs on its own virtual thread, but only one runs
 * at a time and control is handed between them explicitly, so the code observes a single-threaded
 * world.
 *
 * <p>The lanes may be kept between continuations, parked where they paused ({@link #begin},
 * {@link #proceed}, {@link #close}): the next continuation then wakes its lane with the result of
 * the task it waits for, and nothing is run again. That is an optimisation only. The recording is
 * what the execution is; a replayer that was not kept, or whose copy is no longer current, replays.
 *
 * <p>Segments are replayed in the order the live run processed them (by the {@code endTime} the
 * server recorded on each continuation marker), which reproduces reference-name allocation exactly. A
 * call whose reference name is already in the definition returns the recorded result, or pauses
 * the lane if that task has not finished. Before a lane resumes at a continuation, the
 * {@code @Variable} fields are restored to the values recorded when that continuation was first
 * processed, so code between two pauses sees exactly what it saw the first time. The active
 * continuation (the one being processed now) runs against the current variables, and every new
 * call it makes goes into the fragment; the last entry of the fragment carries the marker of the
 * continuation that follows it.
 */
public final class Replayer {

    /**
     * Where {@code Conductor.now()} reads the time when the code records it: the clock of this
     * process, or, for the in-memory test server, the server's clock, which skips idle time.
     */
    private static volatile java.util.function.Supplier<Instant> CLOCK = Instant::now;

    /** Sets the clock {@code now()} records; null for this process's. For the test environment. */
    public static void clock(java.util.function.Supplier<Instant> clock) {
        CLOCK = clock == null ? Instant::now : clock;
    }

    private static final Logger LOGGER = LoggerFactory.getLogger(Replayer.class);
    /**
     * Calls a torn-down lane may make before it is parked for good. Cleanup that runs while a lane
     * unwinds (a finally block, a catch that throws again, a loop over what to undo) gets the
     * teardown from every call it makes, and still ends. Nothing tells a long cleanup from code
     * that catches the teardown and never ends, so the limit is above any cleanup: twice the tasks
     * an execution may hold by default (the server's {@code maxDefinitionTasks}), so one that
     * makes a call for every task still ends. A call that only throws costs a fraction of a
     * microsecond, so code that catches and calls again reaches the limit in about a millisecond.
     */
    static final int ABORTS_BEFORE_PARKING = 10_000;

    /**
     * How a held execution's message ends: what to do for either cause of a divergence, a changed
     * build or code that is not deterministic.
     */
    private static final String HELD_ENDING = heldEnding("look before this line");

    /** {@link #HELD_ENDING} for a message that names no line. */
    private static final String HELD_ENDING_NO_LINE = heldEnding("look");

    private static String heldEnding(String look) {
        return " Deploy a build that agrees with the recording; if the build did not change, the code is not"
                + " deterministic: " + look + " for a value that is not recorded.";
    }

    /**
     * A held execution's message: where (a line of workflow code, or null when there is none to
     * name), what differs there, and what to do for either cause.
     */
    static String heldMessage(String at, String what) {
        return heldMessage(at, false, what);
    }

    /**
     * {@link #heldMessage(String, String)}, where {@code inBranch} says {@code at} is not the code
     * running now but the line that started its branch.
     */
    private static String heldMessage(String at, boolean inBranch, String what) {
        String where = at == null ? "" : "at " + at + (inBranch ? ", in a branch started there, " : " ");
        return "The running code differs from what this execution recorded: " + where + what
                + (at == null ? HELD_ENDING_NO_LINE : HELD_ENDING);
    }

    /**
     * How a warning that a switch or loop kept to its recorded path ends. It names both causes,
     * because here a code change and a read of something not recorded look the same.
     */
    private static final String KEPT_TO_RECORDING = "The code, or something it reads that is not recorded, changed.";

    private enum Mode {
        REPLAY,
        ACTIVE
    }

    private enum State {
        NEW,
        RUNNING,
        PAUSED,
        DONE
    }

    /** Result of processing a continuation. */
    public static final class Outcome {
        public final Map<String, Object> output = new LinkedHashMap<>();
        /** The condition waits still waiting, by reference name; only from a replay with no active lane. */
        public final Map<String, BooleanSupplier> pendingConditions = new LinkedHashMap<>();
        /**
         * The human tasks waited for with a condition ({@code awaitUnless}) still pending, by
         * reference name; only from a replay with no active lane.
         */
        public final Map<String, BooleanSupplier> pendingHumanConditions = new LinkedHashMap<>();
    }

    private final WorkflowSpec spec;
    private final Object instance;
    /** The execution as last read; a parked replayer is given what arrived since. */
    private Execution exec;
    private final Set<String> used = new HashSet<>();
    private final Map<String, Lane> lanes = new LinkedHashMap<>();
    private final Participant driver = new Participant();
    /** The condition waits the replay left waiting, for {@link Outcome#pendingConditions}. */
    private final Map<String, BooleanSupplier> pendingConditions = new LinkedHashMap<>();
    /** The human tasks with a condition the replay left waiting, for {@link Outcome#pendingHumanConditions}. */
    private final Map<String, BooleanSupplier> pendingHumanConditions = new LinkedHashMap<>();
    private int groupCounter;
    private Mode mode = Mode.REPLAY;
    private volatile boolean aborting;
    private volatile RuntimeException fatal;
    /** Values recorded by the active continuation, for its marker; those of earlier ones are in exec. */
    private Map<String, Object> newlyRecorded = new LinkedHashMap<>();
    public Replayer(WorkflowSpec spec, Object instance, Execution exec) {
        this.spec = spec;
        this.instance = instance;
        this.exec = exec;
    }

    /**
     * Replays every applied continuation, then runs the active one (lane and number of the
     * continuation being processed) and returns its completion. With a null active lane only the
     * replay runs, which checks that the code still matches the recording.
     */
    public Outcome process(String activeLane, int activeContinuation) {
        try {
            return begin(activeLane, activeContinuation);
        } finally {
            close();
        }
    }

    /**
     * As {@link #process}, but the lanes stay as they are when it returns: parked where they
     * paused, on their threads. The caller either continues them with {@link #proceed} when the
     * execution's next continuation comes, or ends them with {@link #close}; it must do one.
     */
    public Outcome begin(String activeLane, int activeContinuation) {
        Lane main = new Lane("main", true, this::invokeWorkflowMethod, null);
        main.counter = 1;
        lanes.put(main.id, main);
        for (Execution.Marker seg : exec.segments()) {
            runSegment(seg.lane, seg.n, Mode.REPLAY, seg.resumedWith);
        }
        assertNothingRecordedWasDropped();
        if (activeLane == null) {
            Outcome outcome = new Outcome();
            outcome.pendingConditions.putAll(pendingConditions); // the condition waits still waiting
            outcome.pendingHumanConditions.putAll(pendingHumanConditions);
            return outcome;
        }
        return active(activeLane, activeContinuation, exec.variables);
    }

    /**
     * Continues parked lanes with the next continuation, without replaying: the lane wakes where
     * it paused and reads the result of the task it waited for. {@code awaited} is that task as
     * the poll handed it out, {@code variables} the workflow's variables now. Only for a replayer
     * that {@link #awaits} this continuation and whose execution is still as it left it.
     */
    public Outcome proceed(String activeLane, int activeContinuation, Map<String, Object> variables,
                           Execution.TaskView awaited) {
        exec.arrived(awaited);
        return active(activeLane, activeContinuation, variables);
    }

    /**
     * As {@link #proceed(String, int, Map, Execution.TaskView)}, with the whole execution read
     * again: for a lane that paused on a loop the server ran, whose result is in the loop's tasks.
     */
    public Outcome proceed(String activeLane, int activeContinuation, Execution fresh) {
        this.exec = fresh;
        return active(activeLane, activeContinuation, fresh.variables);
    }

    /** Runs the continuation being processed now, and builds its completion. */
    private Outcome active(String activeLane, int activeContinuation, Map<String, Object> current) {
        newlyRecorded = new LinkedHashMap<>(); // this continuation's own
        Lane lane = runSegment(activeLane, activeContinuation, Mode.ACTIVE, current);
        Outcome outcome = new Outcome();
        Map<String, Object> out = outcome.output;
        out.put("resumedWith", spec.captureVariablesOf(current));
        // Copies, made while the lanes are paused or ended: the completion shares no list or map
        // with them. Torn down (close), their code may run on, in a finally block or after
        // catching the teardown, and no call lets it draw or record. What is sent does not rest
        // on that: nothing a lane does can reach it.
        out.put("recorded", detached(newlyRecorded));
        List<Map<String, Object>> fragment = detached(lane.root);
        if (lane.state == State.DONE) {
            out.put("done", true);
            if (lane.error != null) {
                Map<String, Object> error = errorOf(lane.error);
                if (lane.thrownRef != null) {
                    error.put("ref", lane.thrownRef);
                }
                out.put("error", error);
            } else if (lane.main) {
                // the workflow's output; what another lane returns its joiner reads, not the server
                out.put("result", Json.encodeOutput(lane.result));
            }
        } else {
            out.put("done", false);
        }
        out.put("fragment", fragment);
        out.put("variables", spec.captureVariables(instance));
        return outcome;
    }

    /** A copy of a fragment or of recorded values: its maps and lists are new, at every depth. */
    @SuppressWarnings("unchecked")
    private static <T> T detached(T value) {
        if (value instanceof Map<?, ?> map) {
            Map<Object, Object> copy = new LinkedHashMap<>();
            map.forEach((k, v) -> copy.put(k, detached(v)));
            return (T) copy;
        }
        if (value instanceof List<?> list) {
            List<Object> copy = new ArrayList<>(list.size());
            list.forEach(v -> copy.add(detached(v)));
            return (T) copy;
        }
        return value;
    }

    /** Whether the lanes are parked with this lane waiting for exactly this continuation. */
    public boolean awaits(String laneId, int continuation) {
        Lane lane = lanes.get(laneId);
        return fatal == null && !aborting && lane != null && lane.state == State.PAUSED
                && lane.counter == continuation;
    }

    /**
     * Whether the lane paused on a loop the server runs ({@code repeatUntil}, {@code forEach}): its
     * result is read from the loop's tasks, so continuing it takes the whole execution.
     */
    public boolean readsTasks(String laneId) {
        Lane lane = lanes.get(laneId);
        return lane != null && lane.readsTasks;
    }

    /** Whether any lane is paused, so that keeping the lanes parked can save a replay. */
    public boolean hasPausedLanes() {
        if (fatal != null || aborting) {
            return false;
        }
        for (Lane lane : lanes.values()) {
            if (lane.state == State.PAUSED) {
                return true;
            }
        }
        return false;
    }

    /**
     * Before the lanes are kept: drops what a parked execution never reads again (its tasks and
     * the values already replayed), so that it holds its code's state and not its history.
     */
    public void forgetHistory() {
        exec.forgetHistory();
    }

    /**
     * Ends the lanes: each one's thread unwinds from where it paused. Nothing can be continued
     * after. Waits for the lanes to end, two seconds at most for all of them: they unwind at the
     * same time, so code that holds on in many lanes costs no more than code that does in one.
     */
    public void close() {
        aborting = true;
        for (Lane lane : lanes.values()) {
            if (lane.thread != null && lane.thread.isAlive()) {
                lane.sem.release();
            }
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        List<String> late = new ArrayList<>();
        try {
            for (Lane lane : lanes.values()) {
                if (lane.thread != null && !lane.gone.await(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)) {
                    late.add(lane.id);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (!late.isEmpty()) {
            LOGGER.warn("{} {} of workflow {} did not end within 2 seconds of being torn down",
                    late.size() == 1 ? "Lane" : "Lanes", String.join(", ", late), exec.workflowId);
        }
    }

    /**
     * The graph the code describes, read from the compiled workflow method by {@link CodeReader}:
     * every call becomes an entry (switches with all their cases, async blocks as forks, loops as
     * DO_WHILE). No workflow code runs.
     */
    public static List<Map<String, Object>> discover(WorkflowSpec spec) {
        return new Replayer(spec, null, null).new Drawing("main", false, null).draw(CodeReader.read(spec.method));
    }

    /** Turns steps read from the code into definition entries. Nothing here runs workflow code. */
    private final class Drawing {
        private final String lane;
        private final boolean preview;
        /** The case key this drawing is for, composed for nested cases, in preview names. */
        private final String key;
        /** The loops of the code around what this drawing draws, outermost first (not for previews). */
        private final List<String> loops;

        Drawing(String lane, boolean preview, String key) {
            this(lane, preview, key, List.of());
        }

        private Drawing(String lane, boolean preview, String key, List<String> loops) {
            this.lane = lane;
            this.preview = preview;
            this.key = key;
            this.loops = loops;
        }

        List<Map<String, Object>> draw(List<CodeReader.Step> steps) {
            List<Map<String, Object>> entries = new ArrayList<>();
            drawInto(steps, entries, new ArrayDeque<>());
            return entries;
        }

        @SuppressWarnings("unchecked")
        private void drawInto(
                List<CodeReader.Step> steps, List<Map<String, Object>> entries, Deque<String> running) {
            for (CodeReader.Step step : steps) {
                if (step instanceof CodeReader.InLoops in) {
                    // a preview stays in the loops its switch is in; the definition shows each loop
                    List<String> around = new ArrayList<>(loops);
                    in.loops().stream().filter(l -> !around.contains(l)).forEach(around::add);
                    (preview ? this : new Drawing(lane, false, key, List.copyOf(around)))
                            .drawInto(in.steps(), entries, running);
                    continue;
                }
                int before = entries.size();
                if (step instanceof CodeReader.Call c) {
                    Command cmd = c.command();
                    entries.add(finish(Entries.of(cmd, ref(cmd.ref()), lane, c.site())));
                } else if (step instanceof CodeReader.Decision d) {
                    entries.add(decision(d));
                } else if (step instanceof CodeReader.Fork f) {
                    String ref = ref("fork");
                    List<List<Map<String, Object>>> branches = new ArrayList<>();
                    f.branches().forEach(b -> branches.add(draw(b)));
                    Map<String, Object> fork = structural("fork", ref, "FORK_JOIN", f.site());
                    fork.put("forkTasks", branches);
                    entries.add(fork);
                    Map<String, Object> join = join("fork", ref, f.site());
                    if (!f.joined()) {
                        // the engine needs a JOIN after a FORK_JOIN; this one does not wait
                        ((Map<String, Object>) join.get("metadata")).put("detached", true);
                        running.push(ref);
                    }
                    entries.add(join);
                } else if (step instanceof CodeReader.Wait w) {
                    // the code's join (or get) of lanes it left running: a JOIN named as the code calls it
                    Map<String, Object> wait = structural("join", ref("join"), "JOIN", w.site());
                    wait.put("joinOn", List.of());
                    if (!running.isEmpty()) {
                        ((Map<String, Object>) wait.get("metadata")).put("waitForFork", running.pop());
                    }
                    entries.add(wait);
                } else if (step instanceof CodeReader.FanOut f) {
                    String ref = ref(f.name());
                    Map<String, Object> fork = structural(f.name(), ref, "FORK_JOIN_DYNAMIC", f.site());
                    fork.put("dynamicForkTasksParam", "dynamicTasks");
                    fork.put("dynamicForkTasksInputParamName", "dynamicTasksInput");
                    entries.add(fork);
                    entries.add(join(f.name(), ref, f.site()));
                } else if (step instanceof CodeReader.Loop l) {
                    entries.add(loop(l));
                }
                if (!preview && !loops.isEmpty()) {
                    for (Map<String, Object> entry : entries.subList(before, entries.size())) {
                        ((Map<String, Object>) entry.get("metadata")).putIfAbsent("loops", loops);
                    }
                }
            }
        }

        private Map<String, Object> decision(CodeReader.Decision d) {
            String ref = ref(d.name());
            Map<String, List<Map<String, Object>>> cases = new LinkedHashMap<>();
            d.cases().forEach((k, body) -> cases.put(k, nested(k).draw(body)));
            List<Map<String, Object>> otherwise = nested("default").draw(d.otherwise());
            return finish(switchTask(ref, "", cases, otherwise, Entries.metadata(lane, d.site())));
        }

        private Map<String, Object> loop(CodeReader.Loop l) {
            String ref = ref(l.name());
            Map<String, Object> entry = structural(ref, ref, "DO_WHILE", l.site());
            entry.put("loopCondition", "false");
            List<Map<String, Object>> body = new ArrayList<>();
            for (CodeReader.Step step : l.body()) {
                if (step instanceof CodeReader.Call c && l.perItem()) {
                    body.add(finish(Entries.of(c.command(), ref + "_task", lane, c.site())));
                } else if (step instanceof CodeReader.Call c) {
                    // repeatUntil, as the server runs it: wait out the backoff, then make the call
                    body.add(structural(ref + "_backoff", ref + "_backoff", "INLINE", l.site()));
                    body.add(structural(ref + "_wait", ref + "_wait", "WAIT", l.site()));
                    // at the repeatUntil, where the running code calls it from
                    body.add(finish(Entries.of(c.command(), ref + "_check", lane, l.site())));
                } else {
                    body.addAll(draw(List.of(step)));
                }
            }
            entry.put("loopOver", body);
            return entry;
        }

        private Drawing nested(String caseKey) {
            return new Drawing(lane, preview, key == null ? caseKey : key + "_" + caseKey, loops);
        }

        private Map<String, Object> structural(String name, String ref, String type, String site) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", name);
            entry.put("taskReferenceName", ref);
            entry.put("type", type);
            entry.put("metadata", Entries.metadata(lane, site));
            return finish(entry);
        }

        private Map<String, Object> join(String forkName, String forkRef, String site) {
            Map<String, Object> entry = structural(forkName + "_join", forkRef + "_join", "JOIN", site);
            entry.put("joinOn", List.of());
            return entry;
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> finish(Map<String, Object> entry) {
            if (preview) {
                ((Map<String, Object>) entry.get("metadata")).put("preview", true);
                entry.remove("optional");
            }
            return entry;
        }

        /** The name of an entry: as an execution would allocate it, or marked with its case. */
        private String ref(String base) {
            if (!preview) {
                return alloc(base);
            }
            String stem = base + "_if_" + key.replaceAll("[^A-Za-z0-9]", "_"); // a preview always has its case
            String ref = stem;
            // previews are drawn only when a switch is first emitted, so a name an earlier
            // fragment took is not in used; the recording has it
            for (int n = 2; used.contains(ref) || (exec != null && exec.entries.containsKey(ref)); n++) {
                ref = stem + "_" + n;
            }
            used.add(ref);
            return ref;
        }
    }

    private Lane runSegment(String laneId, int continuation, Mode m, Map<String, Object> vars) {
        Lane lane = lanes.get(laneId);
        if (lane == null) {
            throw new NonDeterminismException(heldMessage(null, "the recording continues lane " + laneId
                    + ", which the code never started."));
        }
        if (lane.state == State.DONE) {
            throw new NonDeterminismException(heldMessage(null, "the recording continues lane " + laneId
                    + ", which already returned."));
        }
        if (lane.counter != continuation) {
            throw new NonDeterminismException(heldMessage(null, "lane " + laneId + " paused at continuation " + lane.counter
                    + " but the recording resumes continuation " + continuation + "."));
        }
        mode = m;
        spec.restoreVariables(instance, vars);
        if (m == Mode.ACTIVE) {
            lane.root = new ArrayList<>();
            lane.out = lane.root;
        }
        resume(lane);
        return lane;
    }

    private Object invokeWorkflowMethod() {
        Object[] args = WorkflowSpec.decodeInput(spec.method, exec.input);
        try {
            return spec.method.invoke(instance, args);
        } catch (InvocationTargetException e) {
            Throwable cause = e.getCause();
            if (cause instanceof RuntimeException re) {
                throw re;
            }
            if (cause instanceof Error err) {
                throw err;
            }
            throw new WorkflowFailedException(cause.toString());
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ control transfer

    private static class Participant {
        final Semaphore sem = new Semaphore(0);
    }

    private static final class LaneAbort extends Error {
        LaneAbort() {
            super(null, null, false, false);
        }
    }

    private void transfer(Participant from, Participant to, boolean fromWaits) {
        if (fromWaits && from instanceof Lane lane) {
            // A torn-down lane hands control to no one and waits for nothing: nothing would wake
            // it. It is stopped before it gets here, where it enters a call and where its code
            // returns into one; this holds whatever way it comes.
            lane.assertRunning();
        }
        to.sem.release();
        if (fromWaits) {
            from.sem.acquireUninterruptibly();
            if (from instanceof Lane lane) {
                lane.assertRunning(); // woken to be torn down
            }
        }
    }

    private void resume(Lane lane) {
        lane.returnTo = driver;
        if (lane.state == State.NEW) {
            lane.start();
        }
        transfer(driver, lane, true);
        if (fatal != null) {
            throw fatal;
        }
    }

    private void pause(Lane lane) {
        lane.counter++; // the continuation it waits for
        lane.state = State.PAUSED;
        transfer(lane, lane.returnTo, true);
        lane.state = State.RUNNING;
    }

    /** The name of the first call recorded for a lane that this replay has not reached. */
    private Optional<String> nextRecordedCall(String laneId) {
        for (Map.Entry<String, Map<String, Object>> entry : exec.entries.entrySet()) {
            if (used.contains(entry.getKey())
                    || !(entry.getValue().get("metadata") instanceof Map<?, ?> metadata)
                    || !laneId.equals(metadata.get("lane"))
                    || Boolean.TRUE.equals(metadata.get("preview"))) {
                continue;
            }
            return Optional.of(String.valueOf(entry.getValue().get("name")));
        }
        return Optional.empty();
    }

    /**
     * After replay every recorded step must have been reached: the code may not have dropped one.
     * The tasks inside a loop the server runs are reached with it: {@code repeatUntil} and
     * {@code forEach} claim their names.
     */
    private void assertNothingRecordedWasDropped() {
        for (Map.Entry<String, Map<String, Object>> entry : exec.entries.entrySet()) {
            if (!used.contains(entry.getKey())
                    && entry.getValue().get("metadata") instanceof Map<?, ?> metadata
                    && metadata.get("lane") != null
                    && !Boolean.TRUE.equals(metadata.get("preview"))) {
                // the line that made the call when it was recorded, when it has one
                Object site = metadata.get("site");
                throw diverged(heldMessage(site == null ? null : String.valueOf(site),
                        "the recording has " + entry.getKey() + ", which the code no longer reaches."));
            }
        }
    }

    /**
     * Holds the execution. The first divergence is the one reported: a lane that unwinds after it
     * (flushing a fork it never joined, say) can diverge again, further from the cause.
     */
    private RuntimeException diverged(String message) {
        NonDeterminismException e = new NonDeterminismException(message);
        // check-then-set without a lock: lanes hand control to each other through transfer(), so
        // only one runs at a time
        if (fatal == null) {
            fatal = e;
        }
        return e;
    }

    // ------------------------------------------------------------------ allocation

    private String alloc(String base) {
        String ref = base;
        for (int n = 2; used.contains(ref); n++) {
            ref = base + "_" + n;
        }
        used.add(ref);
        return ref;
    }


    /** A SWITCH the code decides: the case it took ({@code key}; empty when only drawn) and each case's entries. */
    private static Map<String, Object> switchTask(String ref, String key, Map<String, List<Map<String, Object>>> cases,
            List<Map<String, Object>> otherwise, Map<String, Object> metadata) {
        Map<String, Object> sw = new LinkedHashMap<>();
        sw.put("name", ref);
        sw.put("taskReferenceName", ref);
        sw.put("type", "SWITCH");
        sw.put("evaluatorType", "native-code"); // the code decided: the server reads the case it took
        sw.put("expression", "switchCaseValue");
        sw.put("inputParameters", Map.of("switchCaseValue", Entries.escape(key)));
        sw.put("decisionCases", cases);
        sw.put("defaultCase", otherwise);
        sw.put("metadata", metadata);
        return sw;
    }

    /** The error a lane ended with; for the main lane its message is the workflow's failure reason. */
    private static Map<String, Object> errorOf(Throwable t) {
        Map<String, Object> e = new LinkedHashMap<>();
        e.put(
                "message",
                t instanceof WorkflowFailedException || t instanceof TaskFailure
                        ? t.getMessage()
                        : t.getClass().getSimpleName() + ": " + t.getMessage());
        if (t instanceof TaskFailure tf) {
            e.put("ref", tf.getTaskReferenceName());
        }
        return e;
    }

    // ------------------------------------------------------------------ lanes

    private final class Group {
        final int index;
        final String forkName;
        final List<Lane> members = new ArrayList<>();
        /** The fork's reference, once it has been emitted. */
        String forkRef;
        /** The loops of the code the group was started in: it may be emitted after they end. */
        List<String> loops = List.of();
        /** The pass of each of those loops the group was started in. */
        List<Integer> passes = List.of();
        /**
         * Where the code started the group's first lane: the site of its fork, and of the JOIN that
         * does not wait, wherever the code is when the group ends.
         */
        String site;

        Group(int index, String forkName) {
            this.index = index;
            this.forkName = forkName;
        }
    }

    private boolean allDone(Group g) {
        return g.members.stream().allMatch(l -> l.state == State.DONE);
    }

    /** The lanes a wait on this one needs: itself, or what it left running if it has returned. */
    private void unfinished(Lane lane, List<Lane> out) {
        if (lane.state != State.DONE) {
            if (!out.contains(lane)) {
                out.add(lane);
            }
            return;
        }
        for (Group g : lane.groups) {
            for (Lane member : g.members) {
                unfinished(member, out);
            }
        }
    }

    /** A frame of workflow code: its method, which says the {@code doWhile} or {@code forEach} it runs in. */
    private record Site(Class<?> type, String method, String descriptor) {}

    /** The workflow-code line an exception was thrown from, as {@code Class.method:line}. */
    private static String siteOf(Throwable t) {
        for (StackTraceElement f : t.getStackTrace()) {
            String c = f.getClassName();
            if (Entries.isWorkflowCode(c) && f.getLineNumber() > 0) {
                return c.substring(c.lastIndexOf('.') + 1) + "." + f.getMethodName() + ":" + f.getLineNumber();
            }
        }
        return null;
    }

    private final class Lane extends Participant implements Engine {
        /** A finally block running while the lane is torn down at a pause must not make calls. */
        @Override
        public void assertRunning() {
            if (aborting) {
                abort();
            }
        }

        /**
         * What the workflow's own code returned to the call that ran it: a condition, a supplier,
         * the body of a case. The lane may have been torn down while that code ran, at a call it
         * made, and the code may have caught the teardown and returned. The call that ran it then
         * throws the teardown too and does nothing more: torn-down lanes all run at once, and what
         * the replayer keeps is written by one lane at a time.
         */
        private <T> T returned(T value) {
            assertRunning();
            return value;
        }

        /**
         * Unwinds the lane, or parks it for good once its code keeps catching the teardown. The
         * lane says so itself, once, where it parks: whenever that is, and with the line it is at.
         */
        void abort() {
            if (++aborts > ABORTS_BEFORE_PARKING) {
                String at = Entries.site();
                LOGGER.warn("Lane {} of workflow {} caught the error that tears it down and kept calling Conductor"
                        + " ({} calls{}): code must not catch Throwable or Error around a Conductor call. The"
                        + " lane is parked and holds its memory until the worker stops.",
                        id, exec.workflowId, ABORTS_BEFORE_PARKING, at == null ? "" : ", the last at " + at);
                Engine.CURRENT.remove();
                gone.countDown();
                while (true) {
                    LockSupport.park(this);
                    Thread.interrupted(); // an interrupt must not make park return at once, again and again
                }
            }
            throw new LaneAbort();
        }

        final String id;
        final boolean main;
        final Supplier<?> body;
        Thread thread;
        /** Counted down when the thread ends, or parks because its code catches the teardown. */
        final CountDownLatch gone = new CountDownLatch(1);
        /** Times the teardown was thrown into the lane's code. */
        int aborts;
        State state = State.NEW;
        /** The continuation the lane is at: the one it waits for while paused. */
        int counter;
        Object result;
        Throwable error;
        Participant returnTo;
        /** The fragment this continuation produces (what is sent to the server). */
        List<Map<String, Object>> root = new ArrayList<>();
        /** Where new entries go: the fragment, or the case list of a switch the lane is inside. */
        List<Map<String, Object>> out = root;
        /** Set when the lane left a switch case: the next entry goes after the switch itself. */
        String anchorAfter;
        /** The entry that marks where the main lane's code threw, when it did. */
        String thrownRef;

        /** Steps the lane has made (calls, waits, loops): each goes through {@link #follow()}. */
        int steps;
        /** The task failure last handed to the code, and the lane's steps when it was. */
        TaskFailure handed;
        int stepsWhenHanded = -1;
        Group pendingGroup;
        /** Paused on a loop the server runs: its result is read from the loop's tasks. */
        boolean readsTasks;
        /** Every group this lane started, for joins that wait on what it left running. */
        final List<Group> groups = new ArrayList<>();
        /** The group this lane belongs to. */
        Group group;
        boolean capture;
        final LaneFuture<Object> future = new LaneFuture<>(this);

        Lane(String id, boolean main, Supplier<?> body, String startedAt) {
            this.id = id;
            this.startedAt = startedAt;
            this.main = main;
            this.body = body;
        }

        void start() {
            // A throwaway replay runs code that may never yield, on a thread that can be abandoned
            // without pinning a carrier of the virtual-thread pool.
            thread = Thread.ofVirtual().name("conductor-lane-" + id).start(() -> {
                try {
                    run();
                } finally {
                    gone.countDown();
                }
            });
        }

        private String site() {
            String here = Entries.site();
            return here != null ? here : startedAt;
        }

        /** The loops of the code around the code that started this lane, which its stack cannot show. */
        List<String> startedInLoops = List.of();
        /** The pass of each of those loops the lane was started in. */
        List<Integer> startedInPasses = List.of();
        /**
         * The line of workflow code that started this lane, or null: what a divergence names when
         * no frame of the lane's own stack is workflow code (a fanOut of a method reference).
         */
        final String startedAt;

        private List<String> loopsHere() {
            List<String> all = new ArrayList<>(startedInLoops);
            all.addAll(CodeLoops.here());
            return all;
        }

        /** An entry emitted later, from elsewhere, stays in the loops (and passes) it was started in. */
        @SuppressWarnings("unchecked")
        private void keepLoops(Map<String, Object> entry, List<String> loops, List<Integer> passes) {
            if (!((Map<String, Object>) entry.computeIfAbsent("metadata", k -> new LinkedHashMap<>()))
                    .containsKey("loops")) {
                tagLoops(entry, loops, passes);
            }
        }

        /** Marks an entry as inside these loops of the code, in the passes the lane is in now. */
        private void tagLoops(Map<String, Object> entry, List<String> loops) {
            tagLoops(entry, loops, passesFor(loops));
        }

        /**
         * Marks an entry as inside these loops of the code, for the execution diagram: {@code loops} names
         * them, outermost first, and {@code passes} says which pass of each it ran in (from 1).
         */
        @SuppressWarnings("unchecked")
        private void tagLoops(Map<String, Object> entry, List<String> loops, List<Integer> passes) {
            Map<String, Object> metadata =
                    (Map<String, Object>) entry.computeIfAbsent("metadata", k -> new LinkedHashMap<>());
            metadata.put("loops", loops);
            if (passes.size() == loops.size()) {
                metadata.put("passes", passes);
            }
            Map<String, Integer> items = new LinkedHashMap<>();
            for (String loop : loops) {
                Integer count = CodeLoops.items(loop);
                if (count != null) {
                    items.put(loop, count); // a forEach's passes, also those that call nothing
                }
            }
            if (!items.isEmpty()) {
                metadata.put("loopItems", items);
            }
        }

        /**
         * The pass of each of these loops the lane is in: the pass a {@code doWhile} or {@code forEach}
         * running on this lane is in, else the one the lane was started in, else 1.
         */
        private List<Integer> passesFor(List<String> loops) {
            List<Integer> passes = new ArrayList<>();
            for (int i = 0; i < loops.size(); i++) {
                Integer running = CodeLoops.namedPass(loops.get(i));
                int started = startedInLoops.indexOf(loops.get(i));
                passes.add(running != null ? running
                        : started >= 0 && started < startedInPasses.size() ? startedInPasses.get(started) : 1);
            }
            return List.copyOf(passes);
        }

        /** Adds an entry to the fragment, anchored after a switch the lane has just left. */
        @SuppressWarnings("unchecked")
        private Map<String, Object> emit(Map<String, Object> entry) {
            if (!((Map<String, Object>) entry.computeIfAbsent("metadata", k -> new LinkedHashMap<>()))
                    .containsKey("loops")) {
                List<String> around = loopsHere();
                if (!around.isEmpty()) {
                    tagLoops(entry, around);
                }
            }
            if (anchorAfter != null) {
                ((Map<String, Object>) entry.computeIfAbsent("metadata", k -> new LinkedHashMap<>()))
                        .put("after", anchorAfter);
                anchorAfter = null;
            }
            out.add(entry);
            return entry;
        }

        private void run() {
            sem.acquireUninterruptibly();
            if (aborting) {
                return;
            }
            Engine.CURRENT.set(this);
            state = State.RUNNING;
            try {
                result = body.get();
                if (aborting) {
                    return; // the code caught the teardown and returned: nothing waits for it
                }
            } catch (LaneAbort abort) {
                return;
            } catch (Throwable t) {
                if (aborting) {
                    return;
                }
                error = t;
            }
            try {
                flushPendingGroup(); // lanes it never joined still run
            } catch (LaneAbort abort) {
                return;
            } catch (Throwable t) {
                if (error == null) {
                    error = t;
                }
            }
            // a task failure the code let go as it was handed shows on its own task; one the code
            // caught, went on from (compensating, say) and threw again is marked where it ended
            boolean asHanded = error instanceof TaskFailure && error == handed && steps == stepsWhenHanded;
            if (error != null && main && fatal == null && !asHanded && !(error instanceof NonDeterminismException)) {
                // the mark's reference is claimed on every run, so a replay of the failed execution
                // finds it. A task failure's stack is where its task was called, not where it was
                // thrown again: it is marked after the lane's last step, in no loop of its own
                List<Site> at = error instanceof TaskFailure ? List.of() : sitesOf(error);
                try {
                    thrownRef = alloc("throw");
                    if (mode == Mode.ACTIVE && !exec.entries.containsKey(thrownRef)) {
                        emitThrown(error, thrownRef, at);
                    }
                } catch (RuntimeException e) {
                    error.addSuppressed(e); // drawing never hides the exception itself
                }
            }
            state = State.DONE;
            transfer(this, returnTo, false);
        }

        /**
         * Marks where the code threw: a TERMINATE entry named after the exception, at the line it
         * was thrown from, where the next call would have gone (inside the switchOn case the code
         * was in, for one). The server makes it the workflow's failed task, so the execution shows
         * where it failed; it is never scheduled.
         */
        private void emitThrown(Throwable t, String ref, List<Site> at) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("name", t.getClass().getSimpleName());
            entry.put("taskReferenceName", ref);
            entry.put("type", "TERMINATE");
            entry.put("inputParameters", Map.of(
                    "terminationStatus", "FAILED",
                    "terminationReason", Entries.escape(String.valueOf(errorOf(t).get("message")))));
            Map<String, Object> metadata = Entries.metadata(id, siteOf(t));
            // the stack has unwound by now: the loops are those around the lines it was thrown from
            List<String> loops = new ArrayList<>(startedInLoops);
            for (Site frame : at) {
                loops.addAll(CodeLoops.named(frame.type(), frame.method(), frame.descriptor()));
            }
            entry.put("metadata", metadata);
            if (!loops.isEmpty()) {
                tagLoops(entry, loops);
            }
            emit(entry);
        }

        /**
         * The workflow frames an exception was thrown from, outermost first, as the frames of a
         * call: empty when it did not come from this lane's workflow method (a lane's failure
         * raised at a join keeps that lane's stack) or a frame's method is overloaded.
         */
        private List<Site> sitesOf(Throwable t) {
            List<Site> at = new ArrayList<>();
            for (StackTraceElement f : t.getStackTrace()) {
                if (!Entries.isWorkflowCode(f.getClassName()) || f.getLineNumber() <= 0) {
                    continue;
                }
                Method m = uniqueMethod(f.getClassName(), f.getMethodName());
                if (m == null) {
                    return List.of();
                }
                at.add(0, new Site(m.getDeclaringClass(), m.getName(), Type.getMethodDescriptor(m)));
                if (m.equals(spec.method)) {
                    return at;
                }
            }
            return List.of();
        }

        private Method uniqueMethod(String className, String name) {
            try {
                Class<?> type = Class.forName(className, false, spec.type.getClassLoader());
                Method found = null;
                for (Method m : type.getDeclaredMethods()) {
                    if (m.getName().equals(name)) {
                        if (found != null) {
                            return null;
                        }
                        found = m;
                    }
                }
                return found;
            } catch (ClassNotFoundException | LinkageError e) {
                return null;
            }
        }

        // ---------------------------------------------------------------- Engine

        @Override
        public String workflowId() {
            return exec.workflowId;
        }

        @Override
        public Object call(Command cmd) {
            if (capture) {
                throw new Command.Capture(cmd);
            }
            flushPendingGroup();
            follow();
            if (cmd.until != null && returned(cmd.until.getAsBoolean())) {
                return HumanOutcome.condition(); // as awaitCondition: already true, nothing to wait for
            }
            // a name given in the code is a base like a task's: a call made again, in a loop or
            // written out again, is numbered by how many came before (x, x_2, x_3), never by the
            // shape of the bytecode
            String ref = alloc(cmd.ref());
            if (!exec.entries.containsKey(ref)) {
                if (mode != Mode.ACTIVE) {
                    throw held("calls " + cmd.name, recordedNext());
                }
                Map<String, Object> entry = emit(Entries.of(cmd, ref, id, site()));
                if (cmd.blocking()) {
                    Entries.continuation(entry, counter + 1);
                }
                if (cmd.until != null) {
                    // a handler run evaluates the condition of a pending task marked so
                    ((Map<String, Object>) entry.get("metadata")).put(Entries.UNTIL, true);
                }
            }
            if (!cmd.blocking()) {
                return null;
            }
            if (cmd.until != null && mode != Mode.ACTIVE) {
                Execution.TaskView t = exec.latest(ref);
                if (t == null || !t.terminal()) {
                    pendingHumanConditions.put(ref, cmd.until);
                }
            }
            // Every blocking call was a pause in the live run, so it is a pause in the replay too,
            // even when the result is already recorded: the lane continues only when the
            // continuation that followed this call is replayed. A lane that was kept parked
            // continues here, in the continuation that follows the task, with the result the task
            // has by then.
            pause(this);
            pendingHumanConditions.remove(ref);
            try {
                return resultOf(cmd, ref);
            } catch (TaskFailure f) {
                throw hand(f);
            }
        }

        /** The result of the task a lane paused on, read when the lane continues. */
        private Object resultOf(Command cmd, String ref) {
            Execution.TaskView t = exec.latest(ref);
            if (t == null || !t.terminal()) {
                throw heldHere("lane " + id + " resumed before task " + ref + " finished.");
            }
            return decode(cmd, ref, t);
        }

        /**
         * A value computed once: the live run computes it and the continuation's marker records
         * it ({@code recorded}); every replay reads it back. The live run returns what it
         * recorded, read back, and not the supplier's own object, so the code gets the same value
         * the first time as on every replay, and a value that cannot be read back fails here, where
         * it is computed, rather than at the next continuation.
         */
        private Object recordValue(String ref, Supplier<?> supplier) {
            Object known = exec.recorded.get(ref); // (a ref just allocated: this continuation has not recorded it)
            if (known instanceof Map<?, ?> record) {
                return Json.recorded(record, spec.type.getClassLoader());
            }
            if (mode != Mode.ACTIVE) {
                throw held("records " + ref, "no such value");
            }
            Map<String, Object> record = Json.record(returned(supplier.get()));
            Object readBack;
            try {
                readBack = Json.recorded(record, spec.type.getClassLoader());
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("the value recorded as " + ref + " (" + record.get("type")
                        + ") cannot be read back from its JSON, as a re-run must: " + e.getMessage(), e);
            }
            newlyRecorded.put(ref, record);
            return readBack;
        }

        @Override
        public Object once(String name, Supplier<?> supplier) {
            return recordValue(alloc(name), supplier);
        }

        @Override
        public Instant now() {
            return (Instant) recordValue(alloc("now"), CLOCK);
        }

        @Override
        public double random() {
            return ((Number) recordValue(alloc("random"), () -> ThreadLocalRandom.current().nextDouble())).doubleValue();
        }

        /**
         * Whether a {@code doWhile} runs another pass: what the execution recorded for this pass
         * when it has, so a condition over something that is not recorded cannot change how many
         * passes a retry or rerun makes. The live run records each pass's outcome with its
         * continuation. The condition is evaluated either way, never skipped: it may call tasks,
         * and a replay must reach every call the recording has. A recording with no value for a
         * pass, which a live run of this code always records (one written by hand, say), is
         * answered by the condition, not held as a divergence as a missing {@code once} value is.
         */
        @Override
        public boolean loopAgain(String name, BooleanSupplier condition) {
            // doWhile keeps the engine it found for all its passes, where every other call asks
            // for the engine again, which is where a torn-down lane is stopped: after a body that
            // caught the teardown, this is
            assertRunning();
            String ref = alloc(name + "_again");
            boolean computed = returned(condition.getAsBoolean());
            Object known = exec.recorded.get(ref);
            if (known instanceof Map<?, ?> record) {
                boolean again = Boolean.TRUE.equals(Json.recorded(record, spec.type.getClassLoader()));
                if (again != computed) {
                    LOGGER.warn("Loop {} of workflow {} {} in the recorded execution and its condition now says {} ({}, {}):"
                            + " continuing as recorded. " + KEPT_TO_RECORDING,
                            name, exec.workflowId, again ? "ran another pass" : "ended", computed ? "another pass" : "end", ref,
                            Entries.site());
                }
                return again;
            }
            if (mode == Mode.ACTIVE) {
                newlyRecorded.put(ref, Json.record(computed));
            }
            return computed;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <T> Future<T> async(Supplier<T> asyncBody) {
            follow();
            if (pendingGroup == null) {
                pendingGroup = newGroup(null);
            }
            return (Future<T>) spawn(pendingGroup, asyncBody).future;
        }

        /** A group of lanes started here: in the loops and passes the code is in now. */
        private Group newGroup(String forkName) {
            Group g = new Group(++groupCounter, forkName);
            g.loops = loopsHere();
            g.passes = passesFor(g.loops);
            g.site = Entries.site();
            return g;
        }

        private Lane spawn(Group g, Supplier<?> laneBody) {
            Lane child = new Lane("fork_" + g.index + "." + g.members.size(), false, laneBody, site());
            child.startedInLoops = loopsHere();
            child.startedInPasses = passesFor(child.startedInLoops);
            g.members.add(child);
            child.group = g;
            if (!groups.contains(g)) {
                groups.add(g);
            }
            lanes.put(child.id, child);
            child.returnTo = this;
            child.start();
            transfer(this, child, true);
            if (fatal != null) {
                throw fatal;
            }
            return child;
        }

        /**
         * Waits for the lanes, then raises the first failure among the joined branches, in the
         * order given, so a lane's uncaught failure fails the caller even without a get().
         */
        @Override
        public void join(List<? extends Future<?>> branches) {
            follow();
            joinGroup(branches);
            for (Future<?> p : branches) {
                if (p instanceof LaneFuture<?> lane) {
                    lane.raise();
                }
            }
        }

        /**
         * Waits for the given lanes, or for the whole pending group when none are named. Lanes
         * not forked yet are forked here with a JOIN on the ones wanted; lanes already running get
         * a JOIN of their own, which names them. A lane that finished waits for nothing.
         */
        @SuppressWarnings("unchecked")
        private void joinGroup(List<? extends Future<?>> branches) {
            Group g = pendingGroup;
            if (g != null && allDone(g)) {
                flushPendingGroup();
                g = null;
            }
            List<Lane> wanted = new ArrayList<>();
            if (branches.isEmpty() && g != null) {
                g.members.forEach(l -> unfinished(l, wanted));
            }
            for (Future<?> p : branches) {
                if (p instanceof LaneFuture<?> lp) {
                    unfinished(lp.lane, wanted);
                }
            }
            if (wanted.isEmpty()) {
                return;
            }
            if (g != null && wanted.stream().noneMatch(g.members::contains)) {
                flushPendingGroup();
                g = null;
            }
            String joinRef;
            boolean whole = false;
            if (g != null) {
                // the JOIN waits for the fork's branches by itself: the members still running. A
                // lane a finished member left running is no branch of this fork, so the JOIN names
                // the lanes it waits for unless they are exactly the branches
                List<Lane> forkBranches = g.members.stream().filter(l -> l.state != State.DONE).toList();
                whole = forkBranches.containsAll(wanted) && wanted.containsAll(forkBranches);
                joinRef = forkGroup(g);
                pendingGroup = null;
            } else {
                joinRef = alloc("join"); // the code's join of lanes forked earlier, as the code calls it
            }
            if (mode == Mode.ACTIVE) {
                Map<String, Object> join = joinEntry(joinRef);
                if (!whole) {
                    ((Map<String, Object>) join.get("metadata")).put("waitFor", wanted.stream().map(l -> l.id).toList());
                }
                emit(Entries.continuation(join, counter + 1));
            } else if (!exec.entries.containsKey(joinRef)) {
                throw held("joins as " + joinRef, recordedNext());
            }
            pause(this);
            for (Lane l : wanted) {
                if (l.state != State.DONE) {
                    throw heldHere("lane " + id + " resumed after " + joinRef + " but a joined lane has not finished.");
                }
            }
        }

        /**
         * Ends the group of {@code async} lanes started since the last durable step: runs before
         * anything durable the code does next, when a {@code switchOn} case returns, and when a
         * lane returns. Lanes that finished without pausing go inline. Lanes still running are
         * forked with a JOIN that does not wait, so they run on their own; a later join or get
         * waits for them with a JOIN of its own.
         */
        @SuppressWarnings("unchecked")
        private void flushPendingGroup() {
            Group g = pendingGroup;
            if (g == null) {
                return;
            }
            pendingGroup = null;
            if (allDone(g)) {
                if (mode == Mode.ACTIVE) {
                    g.members.forEach(l -> inline(l, g));
                }
                return;
            }
            String joinRef = forkGroup(g);
            if (mode == Mode.ACTIVE) {
                Map<String, Object> join = joinEntry(joinRef, g.site);
                ((Map<String, Object>) join.get("metadata")).put("detached", true);
                tagLoops(join, g.loops, g.passes);
                emit(join);
            }
        }

        /** Names the group's fork and its join, and forks it: in the fragment, or as the recording has it. */
        private String forkGroup(Group g) {
            String forkRef = alloc(g.forkName != null ? g.forkName : "fork");
            g.forkRef = forkRef;
            String joinRef = alloc(forkRef + "_join");
            if (mode == Mode.ACTIVE) {
                emitFork(g, forkRef);
            } else if (!exec.entries.containsKey(forkRef)) {
                throw held("forks as " + forkRef, recordedNext());
            }
            return joinRef;
        }

        /** A lane that finished without pausing: its entries go inline, where the code forked it. */
        private void inline(Lane l, Group g) {
            for (Map<String, Object> e : l.root) {
                keepLoops(e, g.loops, g.passes);
                emit(e);
            }
        }

        @SuppressWarnings("unchecked")
        private void emitFork(Group g, String forkRef) {
            List<List<Map<String, Object>>> branches = new ArrayList<>();
            for (Lane l : g.members) {
                if (l.state == State.DONE) {
                    inline(l, g);
                } else {
                    branches.add(l.root);
                }
            }
            Map<String, Object> fork = new LinkedHashMap<>();
            fork.put("name", forkRef);
            fork.put("taskReferenceName", forkRef);
            fork.put("type", "FORK_JOIN");
            fork.put("forkTasks", branches);
            fork.put("metadata", Entries.metadata(id, g.site));
            tagLoops(fork, g.loops, g.passes);
            emit(fork);
        }

        /**
         * A divergence at the line of workflow code running now: what the code does there, what the
         * recording has there, and what to do for either cause. A branch whose own stack has no
         * workflow code names the line that started it; with no line at all, the message names none.
         */
        /** What the recording has next on this lane, as a message names it. */
        private String recordedNext() {
            return nextRecordedCall(id).orElse("no further call");
        }

        private RuntimeException held(String codeDoes, String recordingHas) {
            return heldHere("it " + codeDoes + ", but the recording has " + recordingHas + " there.");
        }

        /** A divergence, named at the line of workflow code running now ({@link #held}). */
        private RuntimeException heldHere(String what) {
            String here = Entries.site(); // null when no frame on the stack is workflow code
            return diverged(here != null ? heldMessage(here, what) : heldMessage(startedAt, startedAt != null, what));
        }

        /** A JOIN where the code waits now. */
        private Map<String, Object> joinEntry(String joinRef) {
            return joinEntry(joinRef, Entries.site());
        }

        private Map<String, Object> joinEntry(String joinRef, String site) {
            Map<String, Object> join = new LinkedHashMap<>();
            join.put("name", joinRef);
            join.put("taskReferenceName", joinRef);
            join.put("type", "JOIN");
            join.put("joinOn", List.of());
            join.put("metadata", Entries.metadata(id, site));
            return join;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <I, R> List<R> fanOut(String name, List<I> items, Function<I, R> fn) {
            flushPendingGroup();
            follow();
            Group g = newGroup(name);
            pendingGroup = g;
            for (I item : items) {
                spawn(g, () -> fn.apply(item));
            }
            joinGroup(List.of());
            List<R> results = new ArrayList<>();
            for (Lane l : g.members) {
                l.future.raise(); // a failed item fails the fan-out, as the item threw it
                results.add((R) l.result);
            }
            return results;
        }

        @Override
        public boolean awaitCondition(BooleanSupplier condition, Duration timeout) {
            flushPendingGroup();
            follow();
            if (returned(condition.getAsBoolean())) {
                return true;
            }
            String ref = alloc("condition");
            if (exec.entries.containsKey(ref)) {
                Execution.TaskView t = exec.latest(ref);
                if (t == null || !t.terminal()) {
                    pendingConditions.put(ref, condition);
                }
                pause(this);
                pendingConditions.remove(ref);
                return returned(condition.getAsBoolean());
            }
            if (mode != Mode.ACTIVE) {
                throw held("waits for a condition (" + ref + ")", recordedNext());
            }
            // named "condition" whatever its reference, as sleep is "sleep": the UI folds a Java
            // loop's passes by call site and name, so a name numbered like the ref never repeats
            Command wait = new Command(Command.Kind.WAIT, "condition");
            wait.input.put("duration", Entries.duration(timeout));
            emit(Entries.continuation(Entries.of(wait, ref, id, site()), counter + 1));
            // (pendingConditions is for a replay that runs no continuation: not this one)
            pause(this);
            // a lane kept parked continues here once the wait ended, as a replay of it would
            return returned(condition.getAsBoolean());
        }

        /**
         * A SWITCH task with every declared case, and the taken case's body run inline: its
         * calls go inside that case (in this fragment, or after the task the code paused on
         * there); the first call after the body goes after the switch itself.
         */
        @Override
        @SuppressWarnings("unchecked")
        public Object switchOn(String name, Object value, Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
            flushPendingGroup();
            follow();
            String ref = alloc(name);
            Object plain = Json.plain(value);
            String key = plain == null ? "null" : String.valueOf(plain);
            Map<String, Object> entry = exec.entries.get(ref);
            // a switch the execution already decided takes the case it recorded, whatever the
            // code computes now: a retry or rerun continues on the path the execution is on
            Supplier<?> body = entry != null
                    ? recordedCase(ref, entry, key, cases, otherwise)
                    : cases.containsKey(key) ? cases.get(key) : otherwise;
            if (body == null) {
                if (mode == Mode.ACTIVE && entry == null) {
                    // the decision is still drawn, with what every case would call
                    Map<String, Object> sw = switchEntry(ref, key, cases.keySet(), site());
                    drawUntaken(sw, key, cases, null);
                    emit(sw);
                }
                throw new WorkflowFailedException("switch " + name + " has no case for " + key);
            }
            List<Map<String, Object>> outer = out;
            List<Map<String, Object>> caseList = null;
            int pausesBefore = counter;
            if (entry == null) {
                if (mode != Mode.ACTIVE) {
                    throw held("switches as " + ref, recordedNext());
                }
                Map<String, Object> sw = switchEntry(ref, key, cases.keySet(), site());
                Map<String, List<Map<String, Object>>> decisionCases = (Map<String, List<Map<String, Object>>>) sw.get("decisionCases");
                List<Map<String, Object>> defaultCase = (List<Map<String, Object>>) sw.get("defaultCase");
                emit(sw);
                drawUntaken(sw, key, cases, otherwise);
                caseList = cases.containsKey(key) ? decisionCases.get(key) : defaultCase;
                out = caseList;
            
            }
            try {
                Object result = returned(body.get());
                // lanes the case started and left running are forked inside it, where it started
                // them, not wherever the code's next call is
                flushPendingGroup();
                return result;
            } finally {
                if (caseList != null && out == caseList) {
                    out = outer; // the body made no pause: back to the list that holds the switch
                } else if (mode == Mode.ACTIVE && counter != pausesBefore) {
                    // this continuation resumed inside the case (the task the code paused on is in
                    // there) and the body has now returned: the next entry goes after the switch
                    anchorAfter = ref;
                }
            }
        }

        /**
         * The body of the case a recorded switch took: the code's value is not what decides once
         * the execution has, so a value that differs on a replay (it came from something that is
         * not recorded) cannot move the execution to another case. Only a recorded case this code
         * no longer has, with no {@code otherwise} to take it, is a divergence: the code changed.
         */
        @SuppressWarnings("unchecked")
        private Supplier<?> recordedCase(String ref, Map<String, Object> entry, String key,
                                         Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
            Map<String, Object> in = (Map<String, Object>) entry.get("inputParameters");
            String recorded = String.valueOf(in == null ? null : in.get("switchCaseValue"));
            if (Entries.escape(key).equals(recorded)) {
                return cases.containsKey(key) ? cases.get(key) : otherwise;
            }
            Supplier<?> body = otherwise;
            for (Map.Entry<String, Supplier<?>> c : cases.entrySet()) {
                if (Entries.escape(c.getKey()).equals(recorded)) {
                    body = c.getValue();
                }
            }
            if (body == null) {
                throw heldHere("it takes case " + key + " of switch " + ref + ", which no longer has the recorded case "
                        + recorded + ".");
            }
            LOGGER.warn("Switch {} of workflow {} took case {} in the recorded execution and the code now computes {} ({}):"
                    + " continuing on the recorded case. " + KEPT_TO_RECORDING,
                    ref, exec.workflowId, recorded, key, Entries.site());
            return body;
        }

        /**
         * Fills the untaken cases with what each would have called, read from the compiled code:
         * entries the engine never schedules. Nothing runs.
         */
        @SuppressWarnings("unchecked")
        private void drawUntaken(Map<String, Object> sw, String key, Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
            Map<String, List<Map<String, Object>>> decisionCases = (Map<String, List<Map<String, Object>>>) sw.get("decisionCases");
            for (Map.Entry<String, Supplier<?>> c : cases.entrySet()) {
                if (!c.getKey().equals(key)) {
                    decisionCases.get(c.getKey()).addAll(previewOf(c.getValue(), c.getKey()));
                }
            }
            if (otherwise != null && cases.containsKey(key)) {
                ((List<Map<String, Object>>) sw.get("defaultCase")).addAll(previewOf(otherwise, "default"));
            }
        }

        /** What an untaken case would call, read from its compiled body. */
        private List<Map<String, Object>> previewOf(Supplier<?> body, String caseKey) {
            try {
                Serializable source = body instanceof ActionCase<?> action ? action.action() : (Serializable) body;
                return new Drawing(id, true, caseKey).draw(CodeReader.read(source));
            } catch (RuntimeException e) {
                return new ArrayList<>(); // a case that cannot be read is drawn empty; the run goes on
            }
        }

        /** A step the lane makes: counted, so a task failure handed to the code says whether the code went on after it. */
        private void follow() {
            if (!capture) {
                steps++;
            }
        }

        /** A task failure handed to the code here: its end tells whether the code went on after it. */
        TaskFailure hand(TaskFailure f) {
            handed = f;
            stepsWhenHanded = steps;
            return f;
        }

        /** A SWITCH that took {@code key}, with an empty list per case, drawn at {@code site}. */
        private Map<String, Object> switchEntry(String ref, String key, Set<String> caseKeys, String site) {
            Map<String, List<Map<String, Object>>> decisionCases = new LinkedHashMap<>();
            for (String k : caseKeys) {
                decisionCases.put(k, new ArrayList<>());
            }
            return switchTask(ref, key, decisionCases, new ArrayList<>(), Entries.metadata(id, site));
        }

        @Override
        public Object repeatUntil(Supplier<?> loopBody, Functions.Pred<?> condition, Backoff backoff) {
            flushPendingGroup();
            Command check;
            capture = true;
            try {
                loopBody.get();
                throw new IllegalArgumentException("the repeatUntil body must make exactly one task call");
            } catch (Command.Capture c) {
                check = c.command;
                check.assertRepeatable();
            } finally {
                capture = false;
            }
            String property = MethodRefs.propertyName(MethodRefs.resolve(condition));
            follow();
            String loopRef = alloc("poll");
            String checkRef = loopRef + "_check";
            used.add(loopRef + "_backoff");
            used.add(loopRef + "_wait");
            used.add(checkRef);
            if (!exec.entries.containsKey(loopRef)) {
                if (mode != Mode.ACTIVE) {
                    throw held("repeats " + check.name + " as " + loopRef, recordedNext());
                }
                emit(Entries.continuation(loopEntry(loopRef, check, checkRef, property, backoff), counter + 1));
            }
            pauseOnLoop();
            Execution.TaskView loop = exec.latest(loopRef);
            if (loop == null || !loop.terminal()) {
                throw heldHere("lane " + id + " resumed before loop " + loopRef + " finished.");
            }
            Execution.TaskView last = exec.latestByBase(checkRef);
            if (last == null) {
                throw hand(new TaskFailure(loopRef, loop.status, loop.reason));
            }
            try {
                return decode(check, checkRef, last);
            } catch (TaskFailure f) {
                throw hand(f);
            }
        }

        /**
         * Pauses on a loop the server runs. What the loop did is in its tasks, which a lane kept
         * parked does not have: continuing it reads the execution again ({@link #readsTasks}).
         */
        private void pauseOnLoop() {
            readsTasks = true;
            pause(this);
            readsTasks = false;
        }

        /**
         * One task per item, run sequentially by the server as a DO_WHILE over the items; the
         * code is woken once, when every item is done. Each iteration's task reads its item from
         * the loop's {@code loopItem} output.
         */
        @Override
        public List<Object> forEach(String name, List<?> items, Command task, String itemParameter) {
            flushPendingGroup();
            follow();
            if (items.isEmpty()) {
                return new ArrayList<>();
            }
            String loopRef = alloc(name);
            String taskRef = loopRef + "_task";
            used.add(taskRef);
            if (!exec.entries.containsKey(loopRef)) {
                if (mode != Mode.ACTIVE) {
                    throw held("iterates " + task.name + " as " + loopRef, recordedNext());
                }
                Map<String, Object> each = Entries.of(task, taskRef, id, site());
                // each iteration's task reads its item from the loop: an expression for the server
                // to evaluate, so placed as it is, not escaped as data is
                @SuppressWarnings("unchecked")
                Map<String, Object> eachInput = (Map<String, Object>) each.get("inputParameters");
                eachInput.put(itemParameter, "${" + loopRef + ".output.loopItem}");
                Map<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", loopRef);
                entry.put("taskReferenceName", loopRef);
                entry.put("type", "DO_WHILE");
                entry.put("inputParameters", Map.of("_items", Entries.escape(Json.plain(items))));
                entry.put("loopCondition", "true");
                entry.put("loopOver", List.of(each));
                entry.put("metadata", Entries.metadata(id));
                emit(Entries.continuation(entry, counter + 1));
            }
            pauseOnLoop();
            Execution.TaskView loop = exec.latest(loopRef);
            if (loop == null || !loop.terminal()) {
                throw heldHere("lane " + id + " resumed before loop " + loopRef + " finished.");
            }
            List<Object> results = new ArrayList<>();
            for (int i = 1; i <= items.size(); i++) {
                Execution.TaskView t = exec.latest(taskRef + "__" + i);
                if (t == null) {
                    throw hand(new TaskFailure(loopRef, loop.status, "item " + i + " did not run: " + loop.reason));
                }
                try {
                    results.add(decode(task, taskRef, t));
                } catch (TaskFailure f) {
                    throw hand(f);
                }
            }
            return results;
        }

        private Map<String, Object> loopEntry(String loopRef, Command check, String checkRef, String property, Backoff b) {
            boolean booleanResult = (check.resultType == Boolean.class || check.resultType == boolean.class)
                    && property.equals("booleanValue");
            if (Json.isWrapped(check.resultType) && !booleanResult) {
                throw new IllegalArgumentException(
                        "repeatUntil needs a result with properties, not " + check.resultType.getTypeName());
            }
            Map<String, Object> backoffInput = new LinkedHashMap<>();
            backoffInput.put("evaluatorType", "graaljs");
            backoffInput.put(
                    "expression",
                    "(function(){ var i = $.iteration || 1; var s = Math.round("
                            + b.interval().toSeconds() + " * Math.pow(" + b.factor() + ", i - 1)); return Math.max(1, Math.min(s, "
                            + b.max().toSeconds() + ")) + 's'; })()");
            backoffInput.put("iteration", "${" + loopRef + ".output.iteration}");
            Map<String, Object> backoffTask = new LinkedHashMap<>();
            backoffTask.put("name", loopRef + "_backoff");
            backoffTask.put("taskReferenceName", loopRef + "_backoff");
            backoffTask.put("type", "INLINE");
            backoffTask.put("inputParameters", backoffInput);
            backoffTask.put("metadata", Entries.metadata(id));
            Map<String, Object> waitTask = new LinkedHashMap<>();
            waitTask.put("name", loopRef + "_wait");
            waitTask.put("taskReferenceName", loopRef + "_wait");
            waitTask.put("type", "WAIT");
            waitTask.put("inputParameters", Map.of("duration", "${" + loopRef + "_backoff.output.result}"));
            waitTask.put("metadata", Entries.metadata(id));
            Map<String, Object> checkTask = Entries.of(check, checkRef, id, site());
            Map<String, Object> loop = new LinkedHashMap<>();
            loop.put("name", loopRef);
            loop.put("taskReferenceName", loopRef);
            loop.put("type", "DO_WHILE");
            loop.put("inputParameters", new LinkedHashMap<>());
            loop.put(
                    "loopCondition",
                    conditionValue(check, checkRef, property, booleanResult) + " != true && $." + loopRef + "['iteration'] < "
                            + b.attempts());
            loop.put("loopOver", List.of(backoffTask, waitTask, checkTask));
            loop.put("metadata", Entries.metadata(id));
            return loop;
        }

        private String conditionValue(Command check, String checkRef, String property, boolean booleanResult) {
            String result = "$." + checkRef;
            if (check.httpBody) {
                String body = "(" + result + "['response'] || {})['body']";
                return booleanResult ? body : "(" + body + " || {})['" + property + "']";
            }
            if (check.outputKey != null) {
                String named = result + "['" + check.outputKey + "']";
                return booleanResult ? named : "(" + named + " || {})['" + property + "']";
            }
            return result + "['" + (booleanResult ? "result" : property) + "']";
        }
    }

    private Object decode(Command cmd, String ref, Execution.TaskView t) {
        if (cmd.until != null) {
            if (t.successful() && Entries.ENDED_BY_CONDITION.equals(t.output.get(Entries.ENDED_BY))) {
                return HumanOutcome.condition();
            }
            if (cmd.timeoutIsEmpty && "TIMED_OUT".equals(t.status)) {
                return HumanOutcome.timeout();
            }
            return HumanOutcome.answered(((Optional<?>) decodeResult(cmd, ref, t)).orElse(null));
        }
        return decodeResult(cmd, ref, t);
    }

    private Object decodeResult(Command cmd, String ref, Execution.TaskView t) {
        if (t.successful()) {
            Map<String, Object> output = t.output;
            if (cmd.emptyIsEmpty && (output == null || output.isEmpty())) {
                return Optional.empty();
            }
            Object v;
            if (cmd.httpBody) {
                Object response = output.get("response");
                Object body = response instanceof Map<?, ?> r ? r.get("body") : null;
                v = Json.convertAnswer(body, cmd.resultType);
            } else if (cmd.outputKey != null) {
                v = Json.convertAnswer(output.get(cmd.outputKey), cmd.resultType);
            } else {
                v = Json.decodeOutput(output, cmd.resultType);
            }
            return cmd.optional ? Optional.ofNullable(v) : v;
        }
        if (cmd.timeoutIsEmpty && "TIMED_OUT".equals(t.status)) {
            return Optional.empty();
        }
        throw new TaskFailure(ref, t.status, t.reason);
    }

    /** The result of an async lane, as a {@link Future}. */
    private final class LaneFuture<T> implements Future<T> {
        private final Lane lane;

        LaneFuture(Lane lane) {
            this.lane = lane;
        }

        /**
         * Waits for the lane (a JOIN, drawn where the code waits, as {@code join} draws it); what
         * the lane threw comes wrapped, as Future requires.
         */
        @Override
        @SuppressWarnings("unchecked")
        public T get() throws ExecutionException {
            Lane waiting = (Lane) Engine.current();
            waiting.follow();
            waiting.joinGroup(List.of(this));
            if (lane.error != null) {
                if (lane.error instanceof TaskFailure f) {
                    waiting.hand(f);
                }
                throw new ExecutionException(lane.error);
            }
            return (T) lane.result;
        }

        @Override
        public T get(long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException(
                    "workflow code waits for a branch with join(...) or get(); a deadline on the wait is not supported");
        }

        /** Throws what the lane threw, as {@code Conductor.join} does. */
        void raise() {
            if (lane.error instanceof TaskFailure f && Engine.current() instanceof Lane waiting) {
                waiting.hand(f);
            }
            if (lane.error instanceof RuntimeException re) {
                throw re;
            }
            if (lane.error instanceof Error err) {
                throw err;
            }
            if (lane.error != null) {
                throw new WorkflowFailedException(lane.error.toString());
            }
        }

        /** A branch cannot be cancelled: it runs to its end. */
        @Override
        public boolean cancel(boolean mayInterruptIfRunning) {
            return false;
        }

        @Override
        public boolean isCancelled() {
            return false;
        }

        @Override
        public boolean isDone() {
            return lane.state == Replayer.State.DONE;
        }
    }

    /** Invokes a handler method on the instance with arguments decoded from a message. */
    public static Object invokeHandler(Object instance, Method handler, Object args) {
        Object[] values;
        if (handler.getParameterCount() == 0) {
            values = new Object[0];
        } else if (handler.getParameterCount() == 1) {
            values = new Object[] {Json.convert(args, handler.getGenericParameterTypes()[0])};
        } else {
            List<?> list = args instanceof List<?> l ? l : List.of();
            values = new Object[handler.getParameterCount()];
            for (int i = 0; i < values.length; i++) {
                values[i] = i < list.size() ? Json.convert(list.get(i), handler.getGenericParameterTypes()[i]) : null;
            }
        }
        try {
            handler.setAccessible(true);
            return handler.invoke(instance, values);
        } catch (InvocationTargetException e) {
            Throwable c = e.getCause();
            throw c instanceof RuntimeException re ? re : new IllegalStateException(c);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
