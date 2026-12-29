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

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workers;

import com.netflix.conductor.client.http.ConductorClient;

/**
 * A worker process of {@link WorkflowChaos}: hosts the workflows and tasks of the suites named in
 * {@code CHAOS_SUITES} and keeps running, through whatever the nemesis does to it.
 */
public class ChaosWorker {

    public static void main(String[] args) throws InterruptedException {
        Conductor conductor = Conductor.of(ConductorClient.fromEnvironment());
        Workers host = conductor.host().tasks();
        for (String name : System.getenv().getOrDefault("CHAOS_SUITES", "branches,conformance").split(",")) {
            ChaosSuite.named(name.trim()).host(host);
        }
        host.startHosting();
        System.out.println("chaos worker started");
        Thread.currentThread().join();
    }
}
