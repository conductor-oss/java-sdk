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
package branches;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;

import durability.ChaosSuite;

/** {@link Check}'s cases, for {@code durability.WorkflowChaos}: every shape of {@link Branches}. */
public class BranchesChaos implements ChaosSuite {

    @Override
    public String name() {
        return "branches";
    }

    @Override
    public void host(Workers workers) {
        workers.workflows(Branches.class).tasks(new BranchTasks());
    }

    @Override
    public List<Case> cases(Conductor driver) throws Exception {
        if (Check.CASES.isEmpty()) {
            Check.defs();
        }
        Map<Integer, String> marks = Check.markers();
        Path dir = Files.createTempDirectory("branches-chaos");
        List<Case> cases = new ArrayList<>();
        for (Check.Case k : Check.CASES) {
            cases.add(new Case(k.id(), () -> Check.run(driver, k, marks, dir)));
        }
        return cases;
    }
}
