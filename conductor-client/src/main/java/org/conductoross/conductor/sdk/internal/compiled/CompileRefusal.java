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
import java.util.stream.Collectors;

/**
 * Why a workflow method was not compiled: each place in the code that is outside the compiled
 * language, or has no form on the server yet, with what to do instead. The workflow is not hosted
 * as compiled; it can run as a native workflow.
 */
public final class CompileRefusal extends RuntimeException {

    /** One place in the code: where ({@code Class.method:line}), why, and what to do. */
    public record Refusal(String site, String reason, String suggestion) {
        @Override
        public String toString() {
            return site + ": " + reason + (suggestion == null || suggestion.isBlank() ? "" : " (" + suggestion + ")");
        }
    }

    private final String workflow;
    private final List<Refusal> refusals;

    public CompileRefusal(String workflow, List<Refusal> refusals) {
        super("workflow " + workflow + " cannot be compiled:\n  "
                + refusals.stream().map(Refusal::toString).collect(Collectors.joining("\n  ")));
        this.workflow = workflow;
        this.refusals = List.copyOf(refusals);
    }

    public String workflow() {
        return workflow;
    }

    public List<Refusal> refusals() {
        return refusals;
    }

    /** Thrown while reading: one place that cannot be compiled. */
    static final class Refused extends RuntimeException {
        final Refusal refusal;

        Refused(String site, String reason, String suggestion) {
            super(site + ": " + reason, null, false, false);
            this.refusal = new Refusal(site, reason, suggestion);
        }

        /** The refusal a library wrapped in its own exception, or null. */
        static Refused within(Throwable e) {
            for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
                if (t instanceof Refused refused) {
                    return refused;
                }
            }
            return null;
        }
    }

    /** Thrown while reading: a value the server cannot read is needed here; the method is refused for it. */
    static final class NeedsJava extends RuntimeException {
        final String why;
        final String site;

        NeedsJava(String why, String site) {
            super(site + ": " + why, null, false, false);
            this.why = why;
            this.site = site;
        }
    }
}
