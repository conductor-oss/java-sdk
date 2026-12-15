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
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;

import org.conductoross.conductor.sdk.Backoff;
import org.conductoross.conductor.sdk.Functions;
import org.conductoross.conductor.sdk.internal.Command;
import org.conductoross.conductor.sdk.internal.Engine;
import org.conductoross.conductor.sdk.internal.compiled.CompileRefusal.Refused;

/**
 * The engine the SDK's builders see while a workflow is compiled: a call they end with is
 * captured (it becomes a task), a {@code switchOn} becomes a SWITCH, {@code async} and {@code join}
 * a FORK_JOIN, and what has no graph form yet is refused at its line. ({@code forEach} and {@code
 * fanOut} are compiled before the SDK is called: their items may be known only at run time.)
 */
final class CompileEngine implements Engine {

    private final Evaluator ev;

    private CompileEngine(Evaluator ev) {
        this.ev = ev;
    }

    /** Runs {@code body} with this engine bound, as the SDK's static API finds it. */
    static Binding bound(Evaluator ev) {
        return new Binding(new CompileEngine(ev));
    }

    record Binding(CompileEngine engine) {
        <T> T call(Supplier<T> body) {
            Engine before = Engine.CURRENT.get();
            Engine.CURRENT.set(engine);
            try {
                return body.get();
            } finally {
                if (before == null) {
                    Engine.CURRENT.remove();
                } else {
                    Engine.CURRENT.set(before);
                }
            }
        }
    }

    private Refused notYet(String what) {
        return new Refused(ev.siteNow(), what + " is not compiled yet", "keep this workflow native");
    }

    @Override
    public Object call(Command command) {
        if (!command.blocking()) {
            ev.emitCall(command);
            return null;
        }
        throw new Command.Capture(command);
    }

    @Override
    public Object once(String name, Supplier<?> supplier) {
        throw notYet("once");
    }

    @Override
    public Instant now() {
        throw notYet("now()");
    }

    @Override
    public double random() {
        throw notYet("random()");
    }

    @Override
    public <T> Future<T> async(Supplier<T> body) {
        return ev.async(body);
    }

    @Override
    public void join(List<? extends Future<?>> branches) {
        ev.join(branches);
    }

    @Override
    public <I, R> List<R> fanOut(String name, List<I> items, Function<I, R> body) {
        // the compiler reads a fanOut the code writes before the SDK is called: this is one it did not see
        throw notYet("a fanOut called from outside the workflow method");
    }

    @Override
    public boolean awaitCondition(BooleanSupplier condition, Duration timeout) {
        throw notYet("awaitCondition");
    }

    @Override
    public Object repeatUntil(Supplier<?> body, Functions.Pred<?> condition, Backoff backoff) {
        throw notYet("repeatUntil");
    }

    @Override
    public List<Object> forEach(String name, List<?> items, Command task, String itemParameter) {
        // as fanOut: read before the SDK is called
        throw notYet("a forEach called from outside the workflow method");
    }

    @Override
    public Object switchOn(String name, Object value, Map<String, Supplier<?>> cases, Supplier<?> otherwise) {
        return ev.switchOn(name, value, cases, otherwise);
    }

    @Override
    public boolean loopAgain(String name, BooleanSupplier condition) {
        throw notYet("doWhile");
    }

    @Override
    public String workflowId() {
        return ev.markers.of(new Value.Sym(new Expr.Path("workflow.workflowId"), String.class, false));
    }
}
