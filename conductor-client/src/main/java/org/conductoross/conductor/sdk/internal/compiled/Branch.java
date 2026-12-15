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

import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;

/**
 * A branch {@code async} started, while its workflow is compiled: the steps of its code, and the
 * value its code ends with. {@code join} puts the branches started since the last one into a
 * FORK_JOIN; a branch is read only after that.
 */
final class Branch<T> implements Future<T> {

    /** The branch's steps: one lane of the fork. */
    final List<Map<String, Object>> steps;
    /** What its code ended with, as a lambda hands a value back: a constant, or a marker. */
    final Object result;
    /** The sequence the fork goes into, and how long it was when the branch started. */
    final List<Map<String, Object>> lane;
    final int at;
    final String site;
    /** The checks its own code owed when it ended, among those of the frame that started it: from, to. */
    int guardFrom;
    int guardTo;
    /** Where the compiler is reading, for a refusal raised from inside a library that was handed the branch. */
    private final Supplier<String> reading;
    boolean joined;

    Branch(List<Map<String, Object>> steps, Object result, List<Map<String, Object>> lane, int at, String site, Supplier<String> reading) {
        this.steps = steps;
        this.result = result;
        this.lane = lane;
        this.at = at;
        this.site = site;
        this.reading = reading;
    }

    /**
     * A branch is not a value: written as text or as JSON (which reads these as its properties),
     * it is the code passing the branch on where its result was meant.
     */
    private Refused passedOn() {
        String where = reading.get();
        return new Refused(where != null ? where : site, "passes on a branch started with async",
                "join it, then pass its result: branch.resultNow()");
    }

    @Override
    public String toString() {
        throw passedOn();
    }

    /** The branch's value, where the code reads it at {@code where}: only after join has waited for it. */
    Object read(String where) {
        if (!joined) {
            throw new Refused(where, "reads a branch before join has waited for it", "call join(...) with the branch first");
        }
        return result;
    }

    @Override
    public boolean cancel(boolean mayInterruptIfRunning) {
        return false;
    }

    @Override
    public boolean isCancelled() {
        throw passedOn();
    }

    @Override
    public boolean isDone() {
        throw passedOn();
    }

    @Override
    @SuppressWarnings("unchecked")
    public T get() {
        return (T) read(site);
    }

    @Override
    public T get(long timeout, TimeUnit unit) {
        throw new UnsupportedOperationException("a branch is read after join, with resultNow()");
    }

    @Override
    public T resultNow() {
        return get();
    }
}
