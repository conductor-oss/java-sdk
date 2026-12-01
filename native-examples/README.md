# Native workflow examples

Workflows written as plain Java: a `@Workflow` method calls tasks, decides with `if` and `switch`,
loops with `for` and `while`, and Conductor runs it durably on the server. Read the examples in
order; each one is a single file with a `main` that hosts the workflow, starts it and prints the
result.

| # | Example | What it shows |
|---|---|---|
| 01 | [Hello world](src/main/java/examples/ex01_hello_world/HelloWorld.java) | a workflow that calls two `@WorkerTask` methods, one after the other |
| 02 | [Conditionals](src/main/java/examples/ex02_conditionals/Conditionals.java) | decisions in plain Java (`if`, `switch`) and with `switchOn` |
| 03 | [Loops](src/main/java/examples/ex03_loops/Loops.java) | each loop twice: plain Java `for`, `while` and `do`-`while`, then `forEach`, `repeatUntil` and `doWhile` |
| 04 | [Parallel](src/main/java/examples/ex04_parallel/Parallel.java) | `async` and `join`; `fanOut`, a branch per item |
| 05 | [Sub workflows](src/main/java/examples/ex05_sub_workflows/SubWorkflows.java) | `child` to wait for a workflow's result, `startWorkflow` to start one and carry on |
| 06 | [Signals](src/main/java/examples/ex06_signals/Signals.java) | `@Signal`, `@Update`, `@Query`, `@Variable` and `awaitCondition`: a shopping cart |
| 07 | [Timers](src/main/java/examples/ex07_timers/Timers.java) | durable `sleep`, `now()`, and `@Schedule` |
| 08 | [Error handling](src/main/java/examples/ex08_error_handling/ErrorHandling.java) | retries, `NonRetryableException`, `catch (TaskFailure e)`, undoing with a saga, `WorkflowFailedException` |
| 09 | [HTTP](src/main/java/examples/ex09_http/HttpCalls.java) | `http(ref)`: GET and POST from the server, typed responses |
| 10 | [Human in the loop](src/main/java/examples/ex10_human_in_the_loop/HumanInTheLoop.java) | `human(ref)` for a person's decision, `external(ref)` for another system, with timeouts |
| 11 | [LLM](src/main/java/examples/ex11_llm/LlmCalls.java) | `llm(ref)`: text, and structured output read into a record |
| 12 | [MCP](src/main/java/examples/ex12_mcp/McpTools.java) | `mcp(ref)`: list an MCP server's tools and call them |
| 13 | [Agent](src/main/java/examples/ex13_agent/AgentCalls.java) | `agent(ref)`: a conversation with an A2A agent, and a long-running agent in `async` |
| 14 | [Agent harness](src/main/java/examples/ex14_agent_harness/AgentHarness.java) | a durable agent loop: a model plans each step, the workflow calls MCP tools, delegates to helper agents and asks a person |
| 15 | [Strict determinism](src/main/java/examples/ex15_strict_determinism/StrictDeterminism.java) | a workflow that calls `Math.random()`, `UUID.randomUUID()` and `Instant.now()` is refused when its workers start under `strictDeterminism`; the same workflow with `random()`, `once` and `now()` runs |
| 16 | [Unit testing](src/main/java/examples/ex16_unit_testing/OrderFulfilment.java) | testing a workflow whose workers are all local, with no server ([test](src/test/java/examples/ex16_unit_testing/OrderFulfilmentTest.java)). Each test runs in memory (`DurableTestEnvironment.inMemory()`), then through the real worker path against a server inside the test (`inMemoryServer()`). Timers are skipped, and a Mockito spy makes a worker fail once |
| 17 | [Remote workers](src/main/java/examples/ex17_remote_workers/Checkout.java) | a workflow that calls workers run by other teams and services: one through a Java interface, one by name ([test](src/test/java/examples/ex17_remote_workers/CheckoutTest.java)). The test mocks the interface with Mockito (`when`, `thenThrow`, `verify`, `inOrder`) and stubs the by-name worker with `env.task(...)` |
| 18 | [Chaos testing](src/main/java/examples/ex18_chaos_testing/TripBooking.java) | trips booked while workers die, come back and get cut off, each ending as it does without faults. In a unit test, three hosts of an in-memory server under `env.chaos(seed)` ([test](src/test/java/examples/ex18_chaos_testing/TripBookingChaosTest.java)). Against a real server, [`TripBookingChaos`](src/main/java/examples/ex18_chaos_testing/TripBookingChaos.java) runs under `workflow-chaos.sh` with worker processes killed, paused and cut off |

Example 15 goes with [Determinism in native workflows](../design/native-workflows/determinism.md),
which explains why workflow code must take the same path each time it runs and how to write it so.

Each example has an in-memory test next to it under `src/test/java/examples`. The test runs the
workflow without a server, with the answers of tasks, models, tools and agents given by the
test. Use them as a starting point for testing your own workflows.

## Running

You need a Conductor server. Examples 09 and 11 to 14 also need the stub in `stubs/ai_stub.py`,
which stands in for a web API, a chat model, an MCP server and an A2A agent:

```shell
python3 native-examples/stubs/ai_stub.py 8765 &
```

Start the server with these settings:

| Setting | Needed by |
|---|---|
| `conductor.workflow-message-queue.enabled=true` | 06, for its signal, update and query handlers |
| `conductor.ai.litellm.baseURL=http://localhost:8765` | 11 and 14, so that the server's LiteLLM provider reaches the stub's model |
| `conductor.a2a.callback.url=<the server's URL>` | only for agents called with `pushNotifications(...)` (not used in 13) |

Then run any example by its number and name, from the repository root:

```shell
export CONDUCTOR_SERVER_URL=http://localhost:8080/api
./gradlew :native-examples:ex01_hello_world
./gradlew :native-examples:ex14_agent_harness
```

Each prints the execution's id: open it in the Conductor UI, at `/execution/<id>`, to see the diagram. Set `STUB_URL`
when the stub is not on `http://localhost:8765`.

Run the examples' tests:

```shell
./gradlew :native-examples:test --tests 'examples.*'
```

## More examples

- `agents.SupportTicket` and `agents.SupportDesk`: an agentic support desk. A model routes each
  ticket, a `switchOn` hands it to that team's agent or to a person, and `fanOut` handles a whole
  inbox at once.
- `reuse.Reuse`: a workflow that calls workers another team already runs, by name and through a
  typed interface, with a task domain.

## Everything else in this module

The other packages are the SDK's own checks, not examples to learn from.

Under `src/test/java`, each with an in-memory test (`./gradlew :native-examples:test`) and a test
against a real server (`<Name>ServerTest`, tagged `server`):
- `primitives`: one workflow per construct.
- `conformance`, `branches`: every SDK call shape and every if, switch, loop and lane shape, each case
  with its expected result and drawing, checked for what ran and replayed against the code.
- `loops`, `switches`, `failures`, `retrythrow`, `hold`, `operator` (retry, rerun, restart) and
  `agents.Agents`.

Under `src/main/java`:
- `kitchensink`: what `./gradlew :native-examples:run` runs.
- `durability`: the durability bench and its chaos runs.
- `drawing`: the drawing checks, driven by `check_drawing.py` in the conductor repository's spec.

### The server tests

```shell
./gradlew :native-examples:serverTest
```

runs every `*ServerTest` against a Conductor server in Docker, about two minutes in all. No
published image has native workflows yet, so the build makes one ([`server/Dockerfile`](server/Dockerfile))
from a server jar of the conductor repository's `design/native-workflows` branch: by default the
one in the conductor checkout next to this repository, built with
`cd ../../conductor && ./gradlew :conductor-server:bootJar` (JDK 25). Beside it a container runs
`stubs/ai_stub.py` for the AI and HTTP steps. The settings:

| Property | |
|---|---|
| `-PconductorServerJar=<path>` | the server jar to build the image from |
| `-PconductorServerImage=<image>` | an image to use as it is, built nowhere |
| `-PconductorServerUrl=<url>` | a running server instead of Docker, with its AI stub at `-PaiStubUrl` (as the server reaches it) |
| `-Pdocker=<path>` | the `docker` executable, when the Gradle daemon cannot find it |

The server's log is written to `build/conductor-server.log`.
