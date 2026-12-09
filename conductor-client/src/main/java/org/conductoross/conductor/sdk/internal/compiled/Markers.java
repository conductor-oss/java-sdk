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

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.conductoross.conductor.sdk.internal.compiled.Value.Concrete;

/**
 * Stand-ins for values known only at run time, so the SDK's own builders can carry them: each is a
 * string no workflow writes, found again in the command a builder ends with and replaced by where
 * the server reads the value.
 */
final class Markers {

    static final Pattern PATTERN = Pattern.compile("\u0000\u0001m(\\d+)\u0001\u0000");

    private final List<Value> values = new ArrayList<>();

    String of(Value v) {
        values.add(v);
        return "\u0000\u0001m" + (values.size() - 1) + "\u0001\u0000";
    }

    Value value(String marker) {
        Matcher m = PATTERN.matcher(marker);
        if (!m.matches()) {
            throw new IllegalArgumentException("not a marker");
        }
        return values.get(Integer.parseInt(m.group(1)));
    }

    /** What an object handed back by the SDK or a lambda stands for. */
    Value valueOf(Object o) {
        if (o instanceof String s && PATTERN.matcher(s).matches()) {
            return value(s);
        }
        return new Concrete(o);
    }

    /** A value as an object for real code: constants as themselves, the rest as markers. */
    Object objectOf(Value v) {
        if (v instanceof Concrete c) {
            return c.value();
        }
        return of(v);
    }
}
