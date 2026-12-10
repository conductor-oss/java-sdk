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
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.WorkflowFailedException;
import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.Entries;
import org.conductoross.conductor.sdk.internal.Json;

/**
 * The engine a glue task runs the workflow method with: every call the execution already made
 * returns what the server recorded for it, and the first call it has not made stops the run, which
 * hands that call's input to the graph. Nothing the code calls runs again.
 */
final class GlueEngine implements Engine {

    /** The run reached a call the execution has not made: the glue task's answer. */
    static final class Frontier extends RuntimeException {
        final String ref;
        final Command command;

        Frontier(String ref, Command command) {
            super(null, null, false, false);
            this.ref = ref;
            this.command = command;
        }
    }

    /** The code took a way the compiled workflow did not: the build differs, or the code is not deterministic. */
    static final class Divergence extends RuntimeException {
        Divergence(String message) {
            super(message, null, false, false);
        }
    }

    private final Compiler.Compiled compiled;
    private final Evaluator.GluePoint point;
    private final Map<String, Object> outputs;
    private final String workflowId;
    private final Map<String, Integer> counts = new HashMap<>();
    final Set<String> consumed = new HashSet<>();

    GlueEngine(Compiler.Compiled compiled, Evaluator.GluePoint point, Map<String, Object> outputs, String workflowId) {
        this.compiled = compiled;
        this.point = point;
        this.outputs = outputs;
        this.workflowId = workflowId;
    }

    @Override
    public Object call(Command cmd) {
        String site = Entries.callSite();
        int n = counts.merge(String.valueOf(site), 1, Integer::sum);
        String key = site + "#" + n;
        for (String ref : compiled.siteRefs.getOrDefault(key, List.of())) {
            Object recorded = outputs.get(ref);
            if (recorded instanceof Map<?, ?> output) {
                consumed.add(ref);
                @SuppressWarnings("unchecked")
                Map<String, Object> out = (Map<String, Object>) output;
                return cmd.blocking() ? decode(cmd, out) : null;
            }
        }
        String ref = point.frontiers.get(key);
        if (ref != null) {
            throw new Frontier(ref, cmd);
        }
        throw new Divergence("compiled decision disagreed with Java at " + site + ": the code calls " + cmd.name
                + " there, which the compiled workflow does not run at this point");
    }

    /** A recorded output as the code receives it, decoded as the native engine decodes it. */
    static Object decode(Command cmd, Map<String, Object> output) {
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

    /** Every call the execution made before this point was made again: none was skipped. */
    void checkNothingSkipped() {
        for (Map.Entry<String, Object> e : outputs.entrySet()) {
            if (e.getValue() != null && !consumed.contains(e.getKey())) {
                throw new Divergence("compiled decision disagreed with Java: the execution ran " + e.getKey()
                        + ", which the code did not call on its way here");
            }
        }
    }

    @Override
    public Object switchOn(String name, Object value, Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
        String key = String.valueOf(Json.plain(value));
        Supplier<?> body = cases.containsKey(key) ? cases.get(key) : otherwise;
        if (body == null) {
            throw new WorkflowFailedException("switch " + name + " has no case for " + key);
        }
        return body.get();
    }

    @Override
    public String workflowId() {
        return workflowId;
    }

    private IllegalStateException notCompiled(String what) {
        return new IllegalStateException(what + " is not compiled: the compiler should have refused this workflow");
    }

    @Override
    public Object once(String name, Supplier<?> supplier) {
        throw notCompiled("once");
    }

    @Override
    public Instant now() {
        throw notCompiled("now");
    }

    @Override
    public double random() {
        throw notCompiled("random");
    }

    @Override
    public <T> Future<T> async(Supplier<T> body) {
        throw notCompiled("async");
    }

    @Override
    public void join(List<? extends Future<?>> branches) {
        throw notCompiled("join");
    }

    @Override
    public <I, R> List<R> fanOut(String name, List<I> items, Function<I, R> body) {
        throw notCompiled("fanOut");
    }

    @Override
    public boolean awaitCondition(BooleanSupplier condition, Duration timeout) {
        throw notCompiled("awaitCondition");
    }

    @Override
    public Object repeatUntil(Supplier<?> body, Functions.Pred<?> condition, Backoff backoff) {
        throw notCompiled("repeatUntil");
    }

    @Override
    public List<Object> forEach(String name, List<?> items, Command task, String itemParameter) {
        throw notCompiled("forEach");
    }
}
