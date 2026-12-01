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
| 18 | [Chaos testing](src/main/java/examples/ex18_chaos_testing/TripBooking.java) | trips booked while workers die, come back and get cut off, each ending as it does without faults. In a unit test, three hosts of an in-memory server under `env.chaos(seed)` ([test](src/test/java/examples/ex18_chaos_testing/TripBookingChaosTest.java)). Against a real server, the harness books the same trips ([`TripBookingChaos`](src/main/java/examples/ex18_chaos_testing/TripBookingChaos.java)) under `harness/workflow-chaos.sh` with worker processes killed, paused and cut off |

| 19 | [Tool calling](src/main/java/examples/agentic/ex19_tool_calling/SupportAgent.java) | an agent whose tools are your `@WorkerTask` methods: `Tool.of(Tasks::orderStatus, "...")`, `.tools(...).reply()`, and a plain Java loop that runs the tools the model asks for (`call.run()`), sends their results back as turns, and stops at a step or token budget |
| 20 | [Chat](src/main/java/examples/agentic/ex20_chat/Chat.java) | a conversation that is a workflow: each message an `@Update`, the history a `@Variable`, every answer asked with the whole conversation (`.messages(history)`); it lives as long as the conversation, holding no thread while it waits |
| 21 | [Research](src/main/java/examples/agentic/ex21_research/Research.java) | a planner model splits a topic into questions (structured output), `fanOut` researches each in a lane of its own, a writer combines the findings |
| 22 | [Reflection](src/main/java/examples/agentic/ex22_reflection/Reflection.java) | draft, review by a judge model (structured output), revise with its feedback, until it approves or the rounds run out |
| 23 | [RAG](src/main/java/examples/agentic/ex23_rag/Handbook.java) | answers from your own documents: `index(ref, DOCS).add(id, text)` into a vector index, every document at once; `search(ref, DOCS).query(question)` for the nearest, given to the model as its only context, with the sources returned |
| 24 | [Guardrails](src/main/java/examples/agentic/ex24_guardrails/Guardrails.java) | a moderator model screens the request; the main model falls back to another on `TaskFailure`; a worker redacts the answer; `maxTokens` caps its cost |
| 25 | [Coding harness](src/main/java/examples/agentic/ex25_coding_harness/CodingAgent.java) | a model writes code; each turn it answers with a file, which the harness saves to the workspace, or with tool calls: `compile`, `run`, `git_commit`, `git_push`, workers whose results go back to it. A compile error comes back, the model fixes the code, and it ends by committing and pushing. The tools are dummies over an in-memory workspace |

Examples 19 to 25 are agentic workflows, in [`examples/agentic`](src/main/java/examples/agentic), with the support desk below.

Example 15 goes with [Determinism in native workflows](../design/native-workflows/determinism.md),
which explains why workflow code must take the same path each time it runs and how to write it so.

Each example has an in-memory test next to it under `src/test/java/examples`. The test runs the
workflow without a server, with the answers of tasks, models, tools and agents given by the
test. Use them as a starting point for testing your own workflows.

## Running

You need a Conductor server. Examples 09, 11 to 14 and 19 to 25 also need the stub in
`stubs/ai_stub.py`, which stands in for a web API, chat models, an embedding model, an MCP server
and an A2A agent:

```shell
python3 native-examples/stubs/ai_stub.py 8765 &
```

Start the server with these settings:

| Setting | Needed by |
|---|---|
| `conductor.workflow-message-queue.enabled=true` | 06, for its signal, update and query handlers |
| `conductor.ai.litellm.baseURL=http://localhost:8765` | 11, 14 and 19 to 25, so that the server's LiteLLM provider reaches the stub's models |
| `conductor.ai.ollama.baseURL=http://localhost:8765` | 23, for the stub's embeddings, through the server's Ollama provider |
| `conductor.vectordb.instances[0].name=docs`, `.type=postgres`, `.postgres.datasourceURL=jdbc:postgresql://...`, `.postgres.user`, `.postgres.password` | 23: a Postgres database with the pgvector extension (`CREATE EXTENSION vector`), as the vector database `docs` |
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

- [`SupportTicket`](src/main/java/examples/agentic/support_desk/SupportTicket.java) and
  [`SupportDesk`](src/main/java/examples/agentic/support_desk/SupportDesk.java), in
  `examples/agentic/support_desk`: an agentic support desk. A model routes each ticket, a
  `switchOn` hands it to that team's agent or to a person, and `fanOut` handles a whole inbox at
  once (`./gradlew :native-examples:support_ticket`, `:native-examples:support_desk`).
- `reuse.Reuse`: a workflow that calls workers another team already runs, by name and through a
  typed interface, with a task domain.

## The SDK's own checks

The checks of native workflows themselves (correctness suites in memory and against a server in
Docker, the kitchensink, the durability bench and its chaos runs, the drawing checks) are not
examples: they are in the [`harness`](../harness/README.md#native-workflow-harness) module.
