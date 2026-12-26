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
package org.conductoross.conductor.sdk;

import java.io.Serializable;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Serializable functional interfaces for method references and lambdas. A method reference such
 * as {@code OrderWorkflow::process} or {@code tasks::labelItem} passed where one of these is
 * expected can be resolved, through {@code SerializedLambda}, to the method it names, so the SDK
 * reads names from the annotations and the parameter and return types from the method. Nothing
 * depends on generic type arguments surviving compilation.
 */
public final class Functions {

    private Functions() {}

    public interface Fn0<T, R> extends Serializable {
        R apply(T target);
    }

    public interface Fn1<T, A, R> extends Serializable {
        R apply(T target, A a);
    }

    public interface Fn2<T, A, B, R> extends Serializable {
        R apply(T target, A a, B b);
    }

    public interface Fn3<T, A, B, C, R> extends Serializable {
        R apply(T target, A a, B b, C c);
    }

    public interface Fn4<T, A, B, C, D, R> extends Serializable {
        R apply(T target, A a, B b, C c, D d);
    }

    /**
     * The task {@code forEach} runs for each item: a task method by reference, such as
     * {@code this::process} or {@code tasks::labelItem}, or a lambda whose body is one task call,
     * such as {@code item -> deposit(item, toAccount, txnId)}. The task may return a value or
     * nothing.
     */
    public interface ItemTask<I> extends Serializable {
        void apply(I item);
    }

    /** One call of a workflow proxy, for {@link Conductor#start(WorkflowCall)}. */
    public interface WorkflowCall<R> extends Serializable {
        R call() throws Exception;
    }

    /** One call of a workflow proxy, of a workflow that returns nothing. */
    public interface VoidWorkflowCall extends Serializable {
        void call() throws Exception;
    }

    public interface Proc0<T> extends Serializable {
        void apply(T target);
    }

    public interface Proc1<T, A> extends Serializable {
        void apply(T target, A a);
    }

    public interface Proc2<T, A, B> extends Serializable {
        void apply(T target, A a, B b);
    }

    public interface Proc3<T, A, B, C> extends Serializable {
        void apply(T target, A a, B b, C c);
    }

    public interface Proc4<T, A, B, C, D> extends Serializable {
        void apply(T target, A a, B b, C c, D d);
    }

    /** The body {@code fanOutEach} runs for each item, returning nothing. */
    public interface ItemAction<I> extends Serializable {
        void accept(I item);
    }

    /** A condition given as a method reference to a boolean property, e.g. {@code JobStatus::done}. */
    public interface Pred<T> extends Predicate<T>, Serializable {}

    /** The body of a switch case. Serializable so that its compiled code can be located. */
    public interface CaseBody<R> extends Supplier<R>, Serializable {}

    /** A switch case body with no result. */
    public interface CaseAction extends Runnable, Serializable {}

    /** The condition of a {@code doWhile}. Serializable so that its compiled code can be located. */
    public interface Condition extends BooleanSupplier, Serializable {}
}
