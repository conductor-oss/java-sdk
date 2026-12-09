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
package compiled.fuzz;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.netflix.conductor.sdk.workflow.task.InputParam;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

/** The types and tasks the generated programs use. */
public final class FuzzTypes {

    private FuzzTypes() {}

    public enum Kind { RED, GREEN, BLUE }

    public record Inner(String name, Integer score) {}

    /** A program's input: every kind of value a workflow reads, each of which may be missing. */
    public record In(String s, String t, int i, int j, double d, boolean b, Kind k, Inner inner, Long big, List<String> xs,
            Map<String, Integer> m) {}

    /** A record result: its null fields are dropped by the native encoder and kept by the server. */
    public record Out(String a, int n, boolean f, Kind k, double d) {}

    /** Plain workers with no retries: a failure is the program's, at once. */
    public static class Tasks {

        @WorkerTask(value = "fz_up", retryCount = 0)
        public String up(@InputParam("s") String s) {
            return s == null ? "NULL" : s.toUpperCase(Locale.ROOT) + "!";
        }

        @WorkerTask(value = "fz_len", retryCount = 0)
        public int len(@InputParam("s") String s) {
            return s == null ? -1 : s.length();
        }

        @WorkerTask(value = "fz_flag", retryCount = 0)
        public boolean flag(@InputParam("s") String s) {
            return s != null && s.length() % 2 == 0;
        }

        @WorkerTask(value = "fz_kind", retryCount = 0)
        public Kind kind(@InputParam("s") String s) {
            return s == null ? null : Kind.values()[Math.floorMod(s.length(), 3)];
        }

        @WorkerTask(value = "fz_inner", retryCount = 0)
        public Inner inner(@InputParam("s") String s, @InputParam("n") int n) {
            return new Inner(s, n % 3 == 0 ? null : n);
        }

        @WorkerTask(value = "fz_half", retryCount = 0)
        public double half(@InputParam("n") int n) {
            return n / 2.0;
        }

        @WorkerTask(value = "fz_pair", retryCount = 0)
        public String pair(@InputParam("a") String a, @InputParam("b") String b) {
            return a + "|" + b;
        }

        @WorkerTask(value = "fz_add", retryCount = 0)
        public int add(@InputParam("a") int a, @InputParam("b") int b) {
            return a + b;
        }

        @WorkerTask(value = "fz_big", retryCount = 0)
        public long big(@InputParam("n") int n) {
            return n * 1_000_000_007L;
        }

        @WorkerTask(value = "fz_dbl", retryCount = 0)
        public double dbl(@InputParam("d") double d) {
            return d * 3;
        }

        @WorkerTask(value = "fz_chars", retryCount = 0)
        public List<String> chars(@InputParam("s") String s) {
            List<String> out = new ArrayList<>();
            if (s != null) {
                for (char c : s.toCharArray()) {
                    out.add(String.valueOf(c));
                }
            }
            return out;
        }

        @WorkerTask(value = "fz_note", retryCount = 0)
        public String note(@InputParam("o") Object o) {
            return "note:" + o;
        }

        @WorkerTask(value = "fz_fail", retryCount = 0)
        public String fail(@InputParam("why") String why) {
            throw new IllegalStateException(why);
        }
    }
}
