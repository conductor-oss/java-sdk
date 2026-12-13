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

import java.lang.reflect.Type;
import java.util.List;
import java.util.Objects;

import org.objectweb.asm.Handle;

/** A value on the operand stack or in a local while the compiler reads a method. */
sealed interface Value {

    /** Known now, the same in every execution: a constant, a stub, a builder. */
    record Concrete(Object value) implements Value {}

    /**
     * Known only when the workflow runs: where the server reads it, its Java type, and whether it
     * can be null there (a dereference of a value that can be null is guarded).
     */
    record Sym(Expr expr, Type type, boolean nullable) implements Value {}

    /** An object between NEW and its constructor. */
    record Uninit(String internalName, int id) implements Value {}

    /** A lambda the code made: its body is compiled where it is called, not run. */
    record Closure(Handle impl, List<Value> captured, Class<?> iface, String ifaceMethod) implements Value {}

    static Value of(Object v) {
        return new Concrete(v);
    }

    static boolean same(Value a, Value b) {
        if (a instanceof Concrete ca && b instanceof Concrete cb) {
            return ca.value() == cb.value() || Objects.equals(ca.value(), cb.value()) && !(ca.value() instanceof Object[]);
        }
        return Objects.equals(a, b);
    }
}
