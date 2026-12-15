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
package compiled;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * How a native run and a compiled run of the same code are compared. They end alike: the same
 * result, or the same failure. One difference is specified (docs/compiled-workflows.md): where the
 * JVM itself raises the exception in a native run (a null dereferenced, a division by zero, an
 * index out of bounds), no JVM runs the compiled workflow, so its reason is the one the compiler
 * wrote: the same exception, and the line of the code.
 */
public final class Outcomes {

    private Outcomes() {}

    /** How an outcome that is a failure starts: the handle's message is the status, then the reason. */
    public static final String FAILED = "failed FAILED: ";

    /** {@code <Exception>[: <message>] (<Class>.<method>:<line>)}: a reason the compiler wrote. */
    private static final Pattern COMPILER_REASON = Pattern.compile("(\\w+)(?:: .*)? \\([\\w$.]+:\\d+\\)", Pattern.DOTALL);

    /**
     * Whether the outcomes ({@code result ...} or {@code failed ...}) are those of runs that ended
     * alike: the same text, or a native failure with a JVM exception and a compiled one with the
     * compiler's reason for the same exception.
     */
    public static boolean alike(String nativeOutcome, String compiledOutcome) {
        if (nativeOutcome.equals(compiledOutcome)) {
            return true;
        }
        if (!nativeOutcome.startsWith(FAILED) || !compiledOutcome.startsWith(FAILED)) {
            return false;
        }
        Matcher m = COMPILER_REASON.matcher(compiledOutcome.substring(FAILED.length()));
        String nativeReason = nativeOutcome.substring(FAILED.length());
        return m.matches() && (nativeReason.equals(m.group(1)) || nativeReason.startsWith(m.group(1) + ": "));
    }

    /** {@code <where>: expected <type>, got <what> (<Class>.<method>:<line>)}: the reason of a check of a value from outside. */
    private static final Pattern NOT_ADMITTED = Pattern.compile("[\\w.\\[\\]]+: expected .+, got .+ \\([\\w$.]+:\\d+\\)", Pattern.DOTALL);

    /**
     * Whether a compiled run failed because a value from outside (its input, a task's result) is
     * not one its Java type admits. This is the other specified difference: the server checks the
     * value where it arrives and the run fails there, where a native run's decoder may convert it
     * (the text "3" to the int 3) and go on.
     */
    public static boolean notAdmitted(String compiledOutcome) {
        return compiledOutcome.startsWith(FAILED) && NOT_ADMITTED.matcher(compiledOutcome.substring(FAILED.length())).matches();
    }
}
