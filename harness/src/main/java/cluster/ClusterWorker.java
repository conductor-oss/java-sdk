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
package cluster;

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;

import com.netflix.conductor.client.http.ConductorClient;

/**
 * A worker process of the cluster chaos test: one pod. It hosts every workflow and task of {@link
 * ClusterWorkflows} against {@code CONDUCTOR_SERVER_URL} under the worker id {@code
 * CONDUCTOR_WORKER_ID}, and runs until it is killed.
 *
 * <p>{@code CC_LEASE_SECONDS} (default 30, the SDK's default) is how long a step of workflow code
 * is this worker's before the server gives it to another: after a kill, that long at most.
 */
public class ClusterWorker {

    /** Printed once the worker polls: the test waits for it before it starts executions. */
    public static final String READY = "cluster worker started";

    public static void main(String[] args) throws InterruptedException {
        Conductor conductor = Conductor.of(ConductorClient.fromEnvironment());
        long lease = Long.parseLong(System.getenv().getOrDefault("CC_LEASE_SECONDS", "30"));
        ClusterWorkflows.host(conductor.host().tasks()).continuationTimeout(Duration.ofSeconds(lease)).startHosting();
        System.out.println(READY);
        Thread.currentThread().join();
    }
}
