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
package examples;

import java.time.Duration;

import org.conductoross.conductor.sdk.Conductor;
import org.conductoross.conductor.sdk.Workflow;
import org.conductoross.conductor.sdk.WorkflowHandle;

import com.netflix.conductor.client.http.ConductorClient;
import com.netflix.conductor.sdk.workflow.task.WorkerTask;

import static org.conductoross.conductor.sdk.Conductor.sleep;

/**
 * Hello world: a workflow that calls two tasks, one after the other.
 *
 * <p>One class has the workflow and its tasks. A task is a {@code @WorkerTask} method; a worker
 * runs it wherever the class is hosted. The workflow is the {@code @Workflow} method, and it calls
 * the tasks directly: {@code greet(name)} does not run the method here, it schedules the task
 * {@code greet} on the server, waits for it and returns its output. The workflow is
 * durable: if this process stops, the execution waits on the server and goes on when a worker is
 * back.
 *
 * <pre>
 *   CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:helloWorld
 * </pre>
 *
 * The execution's id is printed: open it in the Conductor UI, at {@code /execution/<id>}, to see the two tasks.
 */
public class HelloWorld {

    @WorkerTask("greet")
    public String greet(String name) {
        return "Hello, " + name;
    }

    @WorkerTask("shout")
    public String shout(String text) {
        return text.toUpperCase() + "!";
    }

    @Workflow(name = "hello", version = 1)
    public String hello(String name) {
        String greeting = greet(name);
        sleep(Duration.ofSeconds(1));
        return shout(greeting);
    }

    public static void main(String[] args) {
        ConductorClient client = ConductorClient.fromEnvironment();
        try (Conductor conductor = Conductor.of(client)) {
            // hosts the workflow and its tasks in this process: workers poll the server for them
            conductor.host().workflows(HelloWorld.class).startHosting();

            // a stub: a call of its method runs the workflow on Conductor, not here
            HelloWorld helloWorld = conductor.proxy(HelloWorld.class);

            WorkflowHandle<String> run = conductor.start(() -> helloWorld.hello("World"));
            System.out.println("execution: " + run.workflowId());
            System.out.println("result:    " + run.result(Duration.ofSeconds(30)));
        } finally {
            client.shutdown();
        }
    }
}
