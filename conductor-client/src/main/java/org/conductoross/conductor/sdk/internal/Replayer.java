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
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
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
    /** The graph the execution started with, to mark each entry emitted with the one it runs. */
    private GraphShape.Index graph;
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
        /** The Java loops around what this drawing draws, outermost first (not for previews). */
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
                    Map<String, Object> fork;
                    if (exec == null && !f.body().isEmpty()) {
                        // the graph: a fork of a branch per item, drawn with the branch every item runs
                        fork = structural(f.name(), ref, "FORK_JOIN", f.site());
                        fork.put("forkTasks", List.of(draw(f.body())));
                    } else {
                        fork = structural(f.name(), ref, "FORK_JOIN_DYNAMIC", f.site());
                        fork.put("dynamicForkTasksParam", "dynamicTasks");
                        fork.put("dynamicForkTasksInputParamName", "dynamicTasksInput");
                    }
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
            Map<String, Object> metadata = Entries.metadata(lane, d.site());
            if (d.plain()) {
                metadata.put("plain", true); // as an execution has it: see plainBranch
            }
            return finish(switchTask(ref, "", cases, otherwise, metadata));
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
                    || Boolean.TRUE.equals(metadata.get("preview"))
                    || plainBranch(entry.getValue())) {
                continue;
            }
            return Optional.of(String.valueOf(entry.getValue().get("name")));
        }
        return Optional.empty();
    }

    /**
     * Whether a recorded entry is a plain Java if or switch, drawn from the compiled code
     * ({@code metadata.plain}). It is a picture of a decision, not a step: it has no effect outside
     * the code, and its name is read from the bytecode, so a refactor changes it. Replay never
     * requires one. A changed decision shows at the next call, which differs from the recording.
     */
    private static boolean plainBranch(Map<String, Object> entry) {
        return entry.get("metadata") instanceof Map<?, ?> metadata && Boolean.TRUE.equals(metadata.get("plain"));
    }

    /**
     * After replay every recorded step must have been reached: the code may not have dropped one.
     * The tasks inside a loop the server runs are reached with it: {@code repeatUntil} and
     * {@code forEach} claim their names. A plain if or switch is not a step ({@link #plainBranch}).
     */
    private void assertNothingRecordedWasDropped() {
        for (Map.Entry<String, Map<String, Object>> entry : exec.entries.entrySet()) {
            if (!used.contains(entry.getKey())
                    && entry.getValue().get("metadata") instanceof Map<?, ?> metadata
                    && metadata.get("lane") != null
                    && !Boolean.TRUE.equals(metadata.get("preview"))
                    && !plainBranch(entry.getValue())) {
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
        /** The Java loops the group was started in: it may be emitted after they end. */
        List<String> loops = List.of();
        /** The pass of each of those loops the group was started in. */
        List<Integer> passes = List.of();
        /**
         * Where the code started the group's first lane: the site of its fork, and of the JOIN that
         * does not wait, wherever the code is when the group ends.
         */
        String site;
        /** The graph entry the group's fork runs, once it has been emitted. */
        String graphRef;
        /** The lanes the fork has as branches: those still running when it was emitted. */
        final List<Lane> forked = new ArrayList<>();
        /** Whether the fork's JOIN does not wait: a later join or get waits for its lanes. */
        boolean detached;
        /**
         * Lanes started on several passes of a loop: the fork of each pass and its JOIN, as
         * branches of the group's fork around the loop; empty when the lanes are of one pass.
         */
        final List<PassFork> passForks = new ArrayList<>();

        Group(int index, String forkName) {
            this.index = index;
            this.forkName = forkName;
        }
    }

    /** The fork of the lanes one pass of a loop started, with its JOIN: a branch of the fork around the loop. */
    private record PassFork(String forkRef, String joinRef, List<String> loops, List<Integer> passes) {}

    private GraphShape.Index graph() {
        if (graph == null) {
            graph = GraphShape.Index.of(exec == null ? null : exec.definition);
        }
        return graph;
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

    /** An arm of a plain Java if or switch a lane is in, and how it was drawn. */
    private static final class Inside {
        final int depth;
        final CodeReader.Branch branch;
        final CodeReader.Arm arm;
        String ref;
        boolean drawn;
        List<Map<String, Object>> outer;
        List<Map<String, Object>> caseList;
        int pausesBefore;
        int lastLine;

        Inside(int depth, CodeReader.Branch branch, CodeReader.Arm arm) {
            this.depth = depth;
            this.branch = branch;
            this.arm = arm;
        }
    }

    /**
     * A frame of workflow code: its method, the line it calls from and the instruction ({@code bci},
     * -1 when unknown), which tells two calls on one line apart.
     */
    private record Site(Class<?> type, String method, String descriptor, int line, int bci) {
        Site(Class<?> type, String method, String descriptor, int line) {
            this(type, method, descriptor, line, -1);
        }

        boolean sameMethod(Site other) {
            return type == other.type && method.equals(other.method) && descriptor.equals(other.descriptor);
        }

        CodeReader.Shape shape() {
            return CodeReader.shape(type, method, descriptor);
        }
    }

    private static final StackWalker FRAMES = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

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

    /** The frames of workflow code making the current call, outermost first. */
    private static List<Site> sites() {
        List<Site> sites = new ArrayList<>();
        FRAMES.forEach(f -> {
            if (!Entries.isWorkflowCode(f.getClassName()) || f.getLineNumber() < 0) {
                return;
            }
            sites.add(0, new Site(f.getDeclaringClass(), f.getMethodName(), f.getDescriptor(), f.getLineNumber(),
                    f.getByteCodeIndex()));
        });
        return sites;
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
        /** Branches the lane is in an arm of, but cannot tell whether the code decided them again since. */
        final Set<CodeReader.Branch> unsure = new HashSet<>();

        /** The plain Java ifs and switches the lane's code is inside, outermost first. */
        final List<Inside> inside = new ArrayList<>();
        /** The workflow frames of the lane's last call, outermost first. */
        List<Site> lastSites = List.of();
        /** Steps the lane has made (calls, waits, loops): each goes through {@link #follow(List)}. */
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

        /** The Java loops around the code that started this lane, which its stack cannot show. */
        List<String> startedInLoops = List.of();
        /** The pass of each of those loops the lane was started in. */
        List<Integer> startedInPasses = List.of();
        /**
         * The line of workflow code that started this lane, or null: what a divergence names when
         * no frame of the lane's own stack is workflow code (a fanOut of a method reference).
         */
        final String startedAt;
        /** The loops the lane's last step was in, outermost first, and the pass of each it was in. */
        List<String> passLoops = List.of();
        List<Integer> passNums = List.of();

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

        /** Marks an entry as inside these Java loops, in the passes the lane is in now. */
        private void tagLoops(Map<String, Object> entry, List<String> loops) {
            tagLoops(entry, loops, passesFor(loops));
        }

        /**
         * Marks an entry as inside these Java loops, for the execution diagram: {@code loops} names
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
        }

        /** The pass of each of these loops the lane is in: as its last step, and 1 for a loop it was not in. */
        private List<Integer> passesFor(List<String> loops) {
            List<Integer> passes = new ArrayList<>();
            boolean same = true;
            for (int i = 0; i < loops.size(); i++) {
                same = same && i < passLoops.size() && passLoops.get(i).equals(loops.get(i));
                passes.add(same ? passNums.get(i) : 1);
            }
            return List.copyOf(passes);
        }

        /**
         * The loops a step from these frames is in and the pass of each, given the frames it shares
         * with the last step ({@code same}, as {@link #follow(List)} finds them). A frame both share
         * whose call is the same keeps its passes. In the deepest frame both share, the code went
         * round the innermost loop around both calls when it is back at the call it made last, or
         * before it: that loop's pass is one more, and loops inside it start again. Frames the code
         * called anew start every loop at 1; a {@code doWhile} counts its own passes.
         */
        private void countPasses(List<Site> sites, int same) {
            List<String> loops = new ArrayList<>(startedInLoops);
            List<Integer> passes = new ArrayList<>(startedInPasses);
            while (passes.size() < loops.size()) {
                passes.add(1);
            }
            int shared = lastSites.isEmpty() ? -1 : same - 1;
            for (int d = 0; d < sites.size(); d++) {
                Site s = sites.get(d);
                List<String> here = CodeLoops.around(s.type(), s.method(), s.descriptor(), s.line());
                int common = 0;
                boolean round = false;
                if (d < shared) {
                    common = here.size();
                } else if (d == shared) {
                    Site old = lastSites.get(d);
                    List<String> before = CodeLoops.around(old.type(), old.method(), old.descriptor(), old.line());
                    while (common < before.size() && common < here.size() && before.get(common).equals(here.get(common))) {
                        common++;
                    }
                    round = s.bci() >= 0 && old.bci() >= 0 ? s.bci() <= old.bci() : s.line() <= old.line();
                }
                for (int i = 0; i < here.size(); i++) {
                    int at = loops.size();
                    String loop = here.get(i);
                    int pass = 1;
                    if (i < common && at < passLoops.size() && passLoops.get(at).equals(loop)) {
                        pass = passNums.get(at) + (round && i == common - 1 ? 1 : 0);
                    }
                    loops.add(loop);
                    passes.add(pass);
                }
            }
            for (String name : CodeLoops.frameless()) {
                if (!loops.contains(name)) {
                    loops.add(name);
                    passes.add(1);
                }
            }
            for (int i = 0; i < loops.size(); i++) {
                Integer named = CodeLoops.namedPass(loops.get(i));
                if (named != null) {
                    passes.set(i, named);
                }
            }
            passLoops = List.copyOf(loops);
            passNums = List.copyOf(passes);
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
            graph().mark(entry);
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
                ended();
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
                // the ifs and switches the code threw inside, as at a call; the mark's reference
                // is claimed on every run, so a replay of the failed execution finds its entries.
                // A task failure's stack is where its task was called, not where it was thrown
                // again: it is marked after the lane's last step, in no if of its own
                List<Site> at = error instanceof TaskFailure ? List.of() : sitesOf(error);
                try {
                    if (!at.isEmpty()) {
                        follow(at);
                    }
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
         * was thrown from, where the next call would have gone (inside the switch case the code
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
                loops.addAll(CodeLoops.around(frame.type(), frame.method(), frame.descriptor(), frame.line()));
            }
            entry.put("metadata", metadata);
            if (!loops.isEmpty()) {
                tagLoops(entry, loops);
            }
            emit(entry);
            // what the code would have called next, had it not thrown: previews, never scheduled.
            // The rest of each arm it threw inside goes in that arm's case, what follows after it.
            for (int d = at.size() - 1; d >= 0; d--) {
                Site frame = at.get(d);
                List<List<CodeReader.Step>> segments =
                        CodeReader.stepsAfter(frame.type(), frame.method(), frame.descriptor(), frame.line());
                for (int k = 0; k < segments.size(); k++) {
                    for (Map<String, Object> preview : new Drawing(id, true, "no_error").draw(segments.get(k))) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> md = (Map<String, Object>) preview.get("metadata");
                        md.put("previewAfter", ref);
                        emit(preview);
                    }
                    if (k < segments.size() - 1) {
                        leaveInnermost(d);
                    }
                }
            }
        }

        /** Leaves the innermost if or switch the lane is inside in the frame at depth {@code d}. */
        private void leaveInnermost(int d) {
            for (int i = inside.size() - 1; i >= 0; i--) {
                if (inside.get(i).depth == d) {
                    while (inside.size() > i) {
                        leave(inside.remove(inside.size() - 1));
                    }
                    return;
                }
            }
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
                at.add(0, new Site(m.getDeclaringClass(), m.getName(),
                        Type.getMethodDescriptor(m), f.getLineNumber()));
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

        /**
         * Whether the code is in the loop passes the group was started in: the lanes of a pass
         * are a fork in that pass, as the code reads.
         */
        private boolean startedHere(Group g) {
            List<String> loops = loopsHere();
            return loops.equals(g.loops) && passesFor(loops).equals(g.passes);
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
            if (g == null && joinPassForks(branches)) {
                return;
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
                if (g != null && !g.passForks.isEmpty()) {
                    // the code's join after the loop, where the graph draws it: found by its place
                } else if (g != null && g.graphRef != null && graph().has(g.graphRef + "_join")) {
                    // the JOIN of the fork the code waits for, where the graph draws it
                    ((Map<String, Object>) join.get("metadata")).put(GraphShape.GRAPH_REF, g.graphRef + "_join");
                }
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
         * Joins lanes forked in the passes of a loop, which the graph draws joined in the loop: a
         * JOIN for each pass's fork, in the order of the passes, that waits for that fork's lanes
         * and runs the JOIN the graph draws for it. False, joining nothing, when any lane is not
         * one of those.
         */
        @SuppressWarnings("unchecked")
        private boolean joinPassForks(List<? extends Future<?>> branches) {
            List<Group> forks = new ArrayList<>();
            for (Future<?> p : branches) {
                if (!(p instanceof LaneFuture<?> lp)) {
                    return false;
                }
                Group of = lp.lane.group;
                if (of == null || !of.detached || of.loops.isEmpty() || of.graphRef == null
                        || !graph().waits(of.graphRef + "_join")) {
                    return false;
                }
                if (!of.forked.contains(lp.lane) && lp.lane.state != State.DONE) {
                    return false;
                }
                if (!forks.contains(of)) {
                    forks.add(of);
                }
            }
            if (forks.isEmpty()) {
                return false;
            }
            for (int k = 0; k < forks.size(); k++) {
                Group of = forks.get(k);
                of.detached = false; // joined now: a later get waits for nothing more
                String joinRef = alloc("join");
                if (mode == Mode.ACTIVE) {
                    Map<String, Object> join = joinEntry(joinRef);
                    Map<String, Object> metadata = (Map<String, Object>) join.get("metadata");
                    // the pass's fork's lanes, finished or not: the JOIN in the pass the graph draws
                    metadata.put("waitFor", of.forked.stream().map(l -> l.id).toList());
                    metadata.put(GraphShape.GRAPH_REF, of.graphRef + "_join");
                    tagLoops(join, of.loops, of.passes);
                    emit(k == forks.size() - 1 ? Entries.continuation(join, counter + 1) : join);
                } else if (!exec.entries.containsKey(joinRef)) {
                    throw held("joins as " + joinRef, recordedNext());
                }
            }
            pause(this);
            for (Group of : forks) {
                for (Lane l : of.members) {
                    if (l.state != State.DONE && of.forked.contains(l)) {
                        throw heldHere("lane " + id + " resumed after its join but a joined lane has not finished.");
                    }
                }
            }
            return true;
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
            g.detached = true;
            if (mode == Mode.ACTIVE) {
                Map<String, Object> join = joinEntry(joinRef, g.site);
                ((Map<String, Object>) join.get("metadata")).put("detached", true);
                tagLoops(join, g.loops, g.passes);
                if (!g.passForks.isEmpty()) {
                    ((Map<String, Object>) join.get("metadata")).put(GraphShape.GRAPH_REF, null); // around the loop
                }
                emit(join);
            }
        }

        /** Names the group's fork and its join, and forks it: in the fragment, or as the recording has it. */
        private String forkGroup(Group g) {
            g.passForks.clear();
            List<Lane> running = g.members.stream().filter(l -> l.state != State.DONE).toList();
            Set<List<Integer>> passes = new java.util.LinkedHashSet<>();
            running.forEach(l -> passes.add(l.startedInPasses));
            if (g.forkName == null && passes.size() > 1) {
                // lanes of several passes: a fork and JOIN for each, in a fork around the loop
                for (List<Integer> pass : passes) {
                    Lane first = running.stream().filter(l -> l.startedInPasses.equals(pass)).findFirst().orElseThrow();
                    String passFork = alloc("fork");
                    g.passForks.add(new PassFork(passFork, alloc(passFork + "_join"), first.startedInLoops, pass));
                }
                g.loops = commonLoops(running);
                g.passes = commonPasses(running, g.loops.size());
            }
            // the passes' forks are named as the code reads; the fork around them is not shown
            String forkRef = alloc(g.forkName != null ? g.forkName : g.passForks.isEmpty() ? "fork" : "fork_passes");
            g.forkRef = forkRef;
            // around a loop's passes, the JOIN is the code's join of their lanes
            String joinRef = alloc(g.passForks.isEmpty() ? forkRef + "_join" : "join");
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

        /** The loops all these lanes were started in, outermost first, in the same pass. */
        private List<String> commonLoops(List<Lane> lanes) {
            List<String> loops = lanes.get(0).startedInLoops;
            int same = loops.size();
            for (Lane l : lanes) {
                int k = 0;
                while (k < same && k < l.startedInLoops.size() && loops.get(k).equals(l.startedInLoops.get(k))
                        && k < l.startedInPasses.size() && k < lanes.get(0).startedInPasses.size()
                        && lanes.get(0).startedInPasses.get(k).equals(l.startedInPasses.get(k))) {
                    k++;
                }
                same = k;
            }
            return List.copyOf(loops.subList(0, same));
        }

        private List<Integer> commonPasses(List<Lane> lanes, int n) {
            List<Integer> passes = lanes.get(0).startedInPasses;
            return List.copyOf(passes.subList(0, Math.min(n, passes.size())));
        }

        @SuppressWarnings("unchecked")
        private void emitFork(Group g, String forkRef) {
            List<List<Map<String, Object>>> branches = new ArrayList<>();
            Map<List<Integer>, List<Map<String, Object>>> byPass = new LinkedHashMap<>();
            for (Lane l : g.members) {
                if (l.state == State.DONE) {
                    inline(l, g);
                } else if (!g.passForks.isEmpty()) {
                    byPass.computeIfAbsent(l.startedInPasses, k -> new ArrayList<>()).add(Map.of("lane", l.root));
                    g.forked.add(l);
                } else {
                    branches.add(l.root);
                    g.forked.add(l);
                }
            }
            for (PassFork p : g.passForks) {
                // the pass's fork and a JOIN that waits for its lanes, as the code joins them
                List<List<Map<String, Object>>> lanes = new ArrayList<>();
                byPass.getOrDefault(p.passes(), List.of()).forEach(b -> lanes.add((List<Map<String, Object>>) b.get("lane")));
                Map<String, Object> passFork = new LinkedHashMap<>();
                passFork.put("name", p.forkRef());
                passFork.put("taskReferenceName", p.forkRef());
                passFork.put("type", "FORK_JOIN");
                passFork.put("forkTasks", lanes);
                passFork.put("metadata", Entries.metadata(id, g.site));
                tagLoops(passFork, p.loops(), p.passes());
                Map<String, Object> passJoin = joinEntry(p.joinRef(), g.site);
                tagLoops(passJoin, p.loops(), p.passes());
                // the server's JOIN after a fork; the code joins the lanes once, after the loop
                ((Map<String, Object>) passJoin.get("metadata")).put(GraphShape.GRAPH_REF, null);
                branches.add(new ArrayList<>(List.of(passFork, passJoin)));
            }
            Map<String, Object> fork = new LinkedHashMap<>();
            fork.put("name", forkRef);
            fork.put("taskReferenceName", forkRef);
            fork.put("type", "FORK_JOIN");
            fork.put("forkTasks", branches);
            fork.put("metadata", Entries.metadata(id, g.site));
            tagLoops(fork, g.loops, g.passes);
            if (!g.passForks.isEmpty()) {
                // around the loop: the graph draws the loop, and the fork and JOIN of each pass in it
                ((Map<String, Object>) fork.get("metadata")).put(GraphShape.GRAPH_REF, null);
            }
            emit(fork);
            g.graphRef = (String) ((Map<String, Object>) fork.get("metadata")).get(GraphShape.GRAPH_REF);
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
            int insideBefore = inside.size();
            try {
                Object result = returned(body.get());
                // lanes the case started and left running are forked inside it, where it started
                // them, not wherever the code's next call is
                flushPendingGroup();
                return result;
            } finally {
                while (inside.size() > insideBefore) {
                    leave(inside.remove(inside.size() - 1)); // ifs and switches in the body end with it
                }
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

        /** What an arm not taken would call. */
        private List<Map<String, Object>> previewOf(List<CodeReader.Step> steps, String caseKey) {
            try {
                return new Drawing(id, true, caseKey).draw(steps);
            } catch (RuntimeException e) {
                return new ArrayList<>();
            }
        }

        // ------------------------------------------------------------ plain ifs and switches

        /**
         * Keeps the plain Java ifs and switches the code is inside in step with where it calls from.
         * The compiled code says which lines each arm calls from, so the frames of a call say
         * which arms it is in: leaving an arm ends its case; entering one draws its if or switch
         * as a SWITCH with every arm, the others shown as previews, and the calls that follow go
         * in that case, as in a {@code switchOn}. An if or switch the code went past without a
         * call is drawn too, with the arm taken, when only one arm can be passed without a call.
         */
        private void follow() {
            if (capture) {
                return;
            }
            follow(sites());
        }

        /** A task failure handed to the code here: its end tells whether the code went on after it. */
        TaskFailure hand(TaskFailure f) {
            handed = f;
            stepsWhenHanded = steps;
            return f;
        }

        private void follow(List<Site> sites) {
            steps++;
            int same = 0;
            while (same < sites.size() && same < lastSites.size() && sites.get(same).sameMethod(lastSites.get(same))) {
                same++;
                if (sites.get(same - 1).line() != lastSites.get(same - 1).line()) {
                    break; // a different call from this frame: the frames below it are new
                }
                if (same < sites.size() && same < lastSites.size() && sites.get(same).sameMethod(lastSites.get(same))
                        && !sites.get(same).shape().paths().reachable(lastSites.get(same).line(), sites.get(same).line())) {
                    // the same call, but the method it called cannot get from its last call to this
                    // one: it returned and was called again (a loop around the call)
                    break;
                }
            }
            List<Inside> path = new ArrayList<>();
            for (int d = 0; d < sites.size(); d++) {
                for (CodeReader.Branch b : sites.get(d).shape().branches()) {
                    CodeReader.Arm arm = b.armAt(sites.get(d).line());
                    if (arm != null) {
                        path.add(new Inside(d, b, arm));
                    }
                }
            }
            // a branch the lane is unsure about is not followed until it is decided again for sure
            final int sameFrames = same;
            path.removeIf(in -> {
                if (!unsure.contains(in.branch)) {
                    return false;
                }
                boolean again = sameFrames > in.depth && lastSites.size() > in.depth
                        && sites.get(in.depth).shape().paths().decidesAgain(lastSites.get(in.depth).line(), sites.get(in.depth).line(), in.branch);
                if (again) {
                    unsure.remove(in.branch);
                }
                return !again;
            });
            int keep = 0;
            while (keep < inside.size() && keep < path.size() && stillIn(inside.get(keep), path.get(keep), sites, same)) {
                Inside open = inside.get(keep);
                if (open.depth == same - 1 && lastSites.size() > open.depth
                        && sites.get(open.depth).shape().paths().mayDecideAgain(open.lastLine, sites.get(open.depth).line(), open.branch)) {
                    // the code may have gone round and decided it again, or not: no way to tell, so the
                    // call is not drawn in it, nor in a new one, until it is decided again for sure
                    unsure.add(open.branch);
                    break;
                }
                keep++;
            }
            // Between the two calls the code returned out of the frames it called from (from their
            // calls to their returns, deepest first), went along the frame both share (from one call
            // line to the other), and into the frames it calls from now (from their start)
            List<Went> olds = new ArrayList<>();
            for (int k = lastSites.size() - 1; k >= same; k--) {
                olds.add(new Went(lastSites, k, lastSites.get(k).line(), -1));
            }
            Went went = same > 0 ? new Went(sites, same - 1, lastSites.get(same - 1).line(), sites.get(same - 1).line()) : null;
            List<Went> news = new ArrayList<>();
            for (int k = same; k < sites.size(); k++) {
                news.add(new Went(sites, k, 0, sites.get(k).line())); // the lane's first call: from the top of its code
            }
            while (inside.size() > keep) {
                Inside in = inside.get(inside.size() - 1);
                for (Went w : olds) {
                    w.drawIn(in, List.of()); // before the arm ends: they go in its case
                }
                if (went != null) {
                    went.drawIn(in, List.of());
                }
                leave(inside.remove(inside.size() - 1));
            }
            try {
                countPasses(sites, same); // what is drawn from here on is in the passes of this step
            } catch (RuntimeException e) {
                // passes only draw the diagram: a step never fails over one
            }
            List<Inside> entering = new ArrayList<>();
            for (Inside in : path.subList(keep, path.size())) {
                if (!unsure.contains(in.branch)) {
                    entering.add(in);
                }
            }
            // a branch the call is no longer in is not unsure any more
            unsure.removeIf(b -> sites.stream().noneMatch(site -> b.armAt(site.line()) != null && site.shape().branches().contains(b)));
            for (Went w : olds) {
                w.drawRest(entering);
            }
            if (went != null) {
                went.drawRest(entering);
            }
            int next = 0;
            for (Went w : news) {
                // a frame's own ifs come after the branches of the frames around it are entered
                while (next < entering.size() && entering.get(next).depth < w.depth) {
                    enterNext(entering, next++, sites, went, news);
                }
                w.drawRest(entering.subList(next, entering.size()));
            }
            while (next < entering.size()) {
                enterNext(entering, next++, sites, went, news);
            }
            for (Inside in : inside) {
                in.lastLine = sites.get(in.depth).line();
            }
            lastSites = sites;
        }

        private void enterNext(List<Inside> entering, int k, List<Site> sites, Went went, List<Went> news) {
            Inside in = entering.get(k);
            enter(in, sites);
            List<Inside> later = entering.subList(k + 1, entering.size());
            if (went != null) {
                went.drawIn(in, later);
            }
            for (Went w : news) {
                w.drawIn(in, later);
            }
        }

        /** Whether a call is still in the same pass through an arm, not in a later one. */
        private boolean stillIn(Inside open, Inside wanted, List<Site> sites, int same) {
            if (open.depth != wanted.depth || open.branch != wanted.branch || open.arm != wanted.arm || open.depth >= same) {
                return false;
            }
            int d = open.depth;
            if (d < same - 1) {
                return true; // the frame still calls from the same line
            }
            int q = sites.get(d).line();
            int l = open.lastLine;
            boolean deepest = d == sites.size() - 1 && d == lastSites.size() - 1;
            if (q > l || (q == l && !deepest)) {
                // forward in the code, unless every way there decides the if or switch again: a
                // continue that jumps forward to a loop's condition comes round to it
                return !sites.get(d).shape().paths().decidesAgain(l, q, open.branch);
            }
            for (int[] loop : open.arm.loops()) {
                if (loop[0] <= q && l <= loop[1]) {
                    return true; // around a loop inside the arm
                }
            }
            return false; // around a loop outside it: the if or switch was decided again
        }

        /**
         * The ifs and switches a frame went through between two of its calls without making one: each
         * is drawn with the arm it took when every way between the calls goes through it exactly once
         * and in one arm only ({@link CodeReader.Paths#passed}). One inside an arm the lane is leaving
         * goes in that arm's case, one inside another drawn here in that one's case, and one inside an
         * if or switch that is not drawn is not drawn either.
         */
        private final class Went {
            private final List<Site> sites;
            private final int depth;
            private final List<CodeReader.Passed> todo = new ArrayList<>();
            private final CodeReader.Shape shape;
            /** Those drawn so far, innermost last, with their case lists. */
            private final List<Object[]> open = new ArrayList<>();

            Went(List<Site> sites, int depth, int fromLine, int toLine) {
                this.sites = sites;
                this.depth = depth;
                this.shape = sites.get(depth).shape();
                for (CodeReader.Passed p : shape.paths().passed(fromLine, toLine)) {
                    if (toLine <= 0 || p.branch().armAt(toLine) == null) {
                        todo.add(p); // one the next call is in is entered instead
                    }
                }
            }

            /**
             * Draws those whose innermost enclosing branch the lane is in is {@code in}, and that are
             * not inside one of {@code skip} (branches entered later, drawn as each is entered).
             */
            void drawIn(Inside in, List<Inside> skip) {
                for (Iterator<CodeReader.Passed> it = todo.iterator(); it.hasNext(); ) {
                    CodeReader.Passed p = it.next();
                    if (!within(p, skip) && container(p) == in) {
                        it.remove();
                        draw(p);
                    }
                }
                open.clear();
            }

            /** Draws those outside the branches the next call enters (those are drawn as each is entered). */
            void drawRest(List<Inside> entering) {
                drawIn(inside.isEmpty() ? null : inside.get(inside.size() - 1), entering);
            }

            private boolean within(CodeReader.Passed p, List<Inside> branches) {
                return branches.stream().anyMatch(i -> i.depth == depth && i.branch.contains(p.branch()));
            }

            private Inside container(CodeReader.Passed p) {
                for (int k = inside.size() - 1; k >= 0; k--) {
                    Inside in = inside.get(k);
                    if (in.depth < depth || (in.depth == depth && in.branch != p.branch() && in.branch.contains(p.branch()))) {
                        return in;
                    }
                }
                return null;
            }

            private void draw(CodeReader.Passed p) {
                CodeReader.Branch b = p.branch();
                while (!open.isEmpty() && !((CodeReader.Branch) open.get(open.size() - 1)[0]).contains(b)) {
                    open.remove(open.size() - 1);
                }
                for (CodeReader.Branch other : shape.branches()) {
                    boolean drawnAround = open.stream().anyMatch(o -> o[0] == other)
                            || inside.stream().anyMatch(i -> i.depth == depth && i.branch == other);
                    if (other != b && other.contains(b) && !drawnAround) {
                        return; // inside an if or switch that is not drawn
                    }
                }
                String ref = branchRef(b, p.arm());
                Map<String, Object> entry = exec.entries.get(ref);
                if (entry != null) {
                    checkTaken(ref, entry, b, p.arm());
                    open.add(new Object[] {b, null});
                    return;
                }
                if (mode != Mode.ACTIVE) {
                    return; // a recording without it, as in enter
                }
                Map<String, Object> sw = branchEntry(b, ref, p.arm());
                tagLoops(sw, loopsAt(sites, depth, b.line()));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> parent = open.isEmpty() ? null : (List<Map<String, Object>>) open.get(open.size() - 1)[1];
                if (parent != null) {
                    parent.add(sw);
                } else {
                    emit(sw);
                }
                open.add(new Object[] {b, caseList(sw, p.arm())});
            }
        }

        /** The Java loops around a line of the frame at depth {@code d}: those of its callers, and its own. */
        private List<String> loopsAt(List<Site> sites, int d, int line) {
            List<String> loops = new ArrayList<>(startedInLoops);
            for (int i = 0; i <= d; i++) {
                Site s = sites.get(i);
                loops.addAll(CodeLoops.around(s.type(), s.method(), s.descriptor(), i == d ? line : s.line()));
            }
            return loops;
        }

        /**
         * The lane's code returned: its ifs and switches end, and one it went past after its last
         * call is drawn when every return of the method comes after it.
         */
        private void ended() {
            // every frame the last call was made from returned: from that call to its return, deepest first
            List<Went> wents = new ArrayList<>();
            for (int k = lastSites.size() - 1; k >= 0; k--) {
                wents.add(new Went(lastSites, k, lastSites.get(k).line(), -1));
            }
            if (lastSites.isEmpty() && main) {
                // code that made no call at all still went through its ifs and switches
                Site root = new Site(spec.method.getDeclaringClass(), spec.method.getName(),
                        Type.getMethodDescriptor(spec.method), 0);
                wents.add(new Went(List.of(root), 0, 0, -1));
            }
            while (!inside.isEmpty()) {
                Inside in = inside.get(inside.size() - 1);
                for (Went w : wents) {
                    w.drawIn(in, List.of());
                }
                leave(inside.remove(inside.size() - 1));
            }
            for (Went w : wents) {
                w.drawRest(List.of());
            }
        }

        private void enter(Inside in, List<Site> sites) {
            in.ref = branchRef(in.branch, in.arm);
            in.pausesBefore = counter;
            in.outer = out;
            inside.add(in);
            Map<String, Object> entry = exec.entries.get(in.ref);
            if (entry != null) {
                checkTaken(in.ref, entry, in.branch, in.arm);
                in.drawn = true; // the calls go in this fragment, after the task paused on in there
                return;
            }
            if (mode != Mode.ACTIVE) {
                // a recording without the switch, which a live run of this code always draws (one
                // written by hand, say): the calls are where the recording has them
                return;
            }
            Map<String, Object> sw = branchEntry(in.branch, in.ref, in.arm);
            tagLoops(sw, loopsAt(sites, in.depth, in.branch.line()));
            emit(sw);
            in.caseList = caseList(sw, in.arm);
            out = in.caseList;
            in.drawn = true;
        }

        private void leave(Inside in) {
            if (!in.drawn) {
                return;
            }
            if (in.caseList != null && out == in.caseList) {
                out = in.outer;
            } else if (mode == Mode.ACTIVE && counter != in.pausesBefore) {
                anchorAfter = in.ref; // it ended in a later continuation: what follows goes after it
            }
        }

        /**
         * The reference of a plain if or switch the code is at: the name read from the code, numbered
         * like a task's. On a replay, when the recording has none under that name, it is the one the
         * recording has next for this lane, if that took the same arm: the same decision under the
         * name it had when it was recorded (a variable or method was renamed since). It keeps that
         * name, so what follows is drawn with it and no second one is added.
         */
        @SuppressWarnings("unchecked")
        private String branchRef(CodeReader.Branch b, CodeReader.Arm arm) {
            String ref = alloc(b.name());
            if (mode == Mode.ACTIVE || exec.entries.containsKey(ref)) {
                return ref;
            }
            for (Map.Entry<String, Map<String, Object>> recorded : exec.entries.entrySet()) {
                Map<String, Object> entry = recorded.getValue();
                if (used.contains(recorded.getKey())
                        || !(entry.get("metadata") instanceof Map<?, ?> metadata)
                        || !id.equals(metadata.get("lane"))
                        || Boolean.TRUE.equals(metadata.get("preview"))) {
                    continue;
                }
                if (!plainBranch(entry)) {
                    break; // a call the replay has not reached: what is recorded after it comes later
                }
                Map<String, Object> in = (Map<String, Object>) entry.get("inputParameters");
                if (in != null && Entries.escape(arm.key()).equals(String.valueOf(in.get("switchCaseValue")))) {
                    used.remove(ref);
                    used.add(recorded.getKey());
                    return recorded.getKey();
                }
            }
            return ref;
        }

        @SuppressWarnings("unchecked")
        private void checkTaken(String ref, Map<String, Object> entry, CodeReader.Branch branch, CodeReader.Arm arm) {
            Map<String, Object> in = (Map<String, Object>) entry.get("inputParameters");
            Object recorded = in == null ? null : in.get("switchCaseValue");
            if (!Entries.escape(arm.key()).equals(String.valueOf(recorded))) {
                // the line of the if or switch itself, read from the bytecode: the stack holds the next call
                throw diverged(heldMessage(branch.site(), "it takes the " + arm.key() + " arm of " + ref
                        + ", but the recording has the " + recorded + " arm there."));
            }
        }

        @SuppressWarnings("unchecked")
        private Map<String, Object> branchEntry(CodeReader.Branch b, String ref, CodeReader.Arm taken) {
            Set<String> keys = new LinkedHashSet<>();
            for (CodeReader.Arm arm : b.arms()) {
                if (!arm.otherwise()) {
                    keys.add(arm.key());
                }
            }
            Map<String, Object> sw = switchEntry(ref, taken.key(), keys, b.site());
            ((Map<String, Object>) sw.get("metadata")).put("plain", true); // not a step: see plainBranch
            for (CodeReader.Arm arm : b.arms()) {
                if (arm != taken) {
                    caseList(sw, arm).addAll(previewOf(arm.steps(), arm.key()));
                }
            }
            return sw;
        }

        @SuppressWarnings("unchecked")
        private List<Map<String, Object>> caseList(Map<String, Object> sw, CodeReader.Arm arm) {
            return arm.otherwise()
                    ? (List<Map<String, Object>>) sw.get("defaultCase")
                    : ((Map<String, List<Map<String, Object>>>) sw.get("decisionCases")).get(arm.key());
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
