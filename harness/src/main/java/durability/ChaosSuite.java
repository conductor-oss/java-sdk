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
package durability;

import java.util.List;
import java.util.concurrent.Callable;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;

/**
 * Native workflows that {@link WorkflowChaos} runs under faults: what a worker process hosts, and
 * the cases a driver runs, each checking its own execution as it would without faults.
 */
public interface ChaosSuite {

    String name();

    /** Adds the suite's workflows and task objects to a host that is about to start. */
    void host(Workers workers);

    /**
     * The cases: each starts an execution through {@code driver} and returns {@code "PASS"} (or
     * text starting with it) when the execution ended as it does without faults, else what was
     * wrong. The checks are the suite's own: result, drawing, replay against the code.
     */
    List<Case> cases(Conductor driver) throws Exception;

    record Case(String id, Callable<String> run) {}

    /**
     * The suites by name: {@code branches}, {@code conformance}, {@code trips} (example 18), or the
     * name of any class that implements this interface.
     */
    static ChaosSuite named(String name) {
        return switch (name) {
            case "branches" -> new branches.BranchesChaos();
            case "conformance" -> new conformance.ConformanceChaos();
            case "trips" -> new TripBookingSuite();
            default -> {
                try {
                    yield (ChaosSuite) Class.forName(name).getDeclaredConstructor().newInstance();
                } catch (ReflectiveOperationException | ClassCastException e) {
                    throw new IllegalArgumentException("no chaos suite named " + name
                            + "; there are branches, conformance, trips, or the name of a ChaosSuite class", e);
                }
            }
        };
    }
}
