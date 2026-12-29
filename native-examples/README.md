# Native workflow examples

Workflows written as plain Java: a `@Workflow` method calls tasks, decides with `if` and `switch`,
loops with `for` and `while`, and Conductor runs it durably on the server. Each example is a single
class with a `main` that hosts the workflow, starts it and prints the result, and a test next to it.
They come in three packages:

- [`examples`](src/main/java/examples): the SDK, a feature at a time. Read them in this order.
- [`examples.agentic`](src/main/java/examples/agentic): agents as workflows: models, tools, conversations.
- [`examples.deterministic`](src/main/java/examples/deterministic): workflows compiled into a definition
  the server runs on its own, with no replay.

### Examples

| Example | What it shows |
|---|---|
| [Hello world](src/main/java/examples/HelloWorld.java) | a workflow that calls two `@WorkerTask` methods, one after the other |
| [Conditionals](src/main/java/examples/Conditionals.java) | decisions in plain Java (`if`, `switch`) and with `switchOn` |
| [Loops](src/main/java/examples/Loops.java) | each loop twice: plain Java `for`, `while` and `do`-`while`, then `forEach`, `repeatUntil` and `doWhile` |
| [Parallel](src/main/java/examples/Parallel.java) | `async` and `join`; `fanOut`, a branch per item |
| [Sub workflows](src/main/java/examples/SubWorkflows.java) | `child` to wait for a workflow's result, two at once with `async`, `startWorkflow` to start one and carry on. The deterministic counterpart is [Customer onboarding](src/main/java/examples/deterministic/CustomerOnboarding.java) |
| [Dynamic sub workflow](src/main/java/examples/DynamicSubWorkflow.java) | `child(ref, definition, input, R.class)`: a rules task picks an order's fulfilment steps, and the workflow builds a JSON workflow of them, with input and output mappings, and runs it as a child; `literal(...)` keeps the customer's gift note as text; nothing is registered for the child |
| [Signals](src/main/java/examples/Signals.java) | `@Signal`, `@Update`, `@Query`, `@Variable` and `awaitCondition`: a shopping cart |
| [Timers](src/main/java/examples/Timers.java) | durable `sleep`, `now()`, and `@Schedule` |
| [Error handling](src/main/java/examples/ErrorHandling.java) | retries, `NonRetryableException`, `catch (TaskFailure e)`, undoing with a saga, `WorkflowFailedException`. Tasks run at least once, so a task that charges or books should be idempotent; [Side effects](src/main/java/examples/SideEffects.java) passes the refund its id as an idempotency key |
| [HTTP](src/main/java/examples/HttpCalls.java) | `http(ref)`: GET and POST from the server, typed responses |
| [Human in the loop](src/main/java/examples/HumanInTheLoop.java) | `human(ref)` for a person's decision, `external(ref)` for another system, with timeouts; `run.nextHumanTask(timeout)` and `complete(answer)` to answer from the client |
| [LLM](src/main/java/examples/LlmCalls.java) | `llm(ref)`: text, and structured output read into a record |
| [Loan pre-qualification](src/main/java/examples/LoanPrequalification.java) | fan-out and fan-in: four vendor checks over HTTP at once, each in an `async` lane, and a `join` that waits for all four. One vendor is flaky: only its lane is retried, and the other three answers are kept. Plain Java then decides: a declined application ends there, a referred one gets a memo from a model. The [test](src/test/java/examples/LoanPrequalificationTest.java) answers the checks from stubs; the flaky vendor is checked against a real server, in the harness's `ExamplesServerTest` |
| [MCP](src/main/java/examples/McpTools.java) | `mcp(ref)`: list an MCP server's tools and call them |
| [Agent](src/main/java/examples/AgentCalls.java) | `agent(ref)`: a conversation with an A2A agent, and a long-running agent in `async` |
| [Agent harness](src/main/java/examples/AgentHarness.java) | a durable agent loop: a model plans each step, the workflow calls MCP tools, delegates to helper agents and asks a person |
| [Strict determinism](src/main/java/examples/StrictDeterminism.java) | a workflow that calls `Math.random()`, `UUID.randomUUID()` and `Instant.now()` is refused when its workers start under `strictDeterminism`; the same workflow with `random()`, `once` and `now()` runs |
| [Side effects](src/main/java/examples/SideEffects.java) | a refund: its id, made with `once`, is the payment's idempotency key, the same on every run; the auto-approve limit is read with `once` and kept though an operator changes it; `random()` picks one in ten for audit; the payment and the email are tasks. `main` keeps nothing in memory and prints how many times the code ran against how many times the `once` lambda did ([test](src/test/java/examples/SideEffectsTest.java)) |
| [Unit testing](src/main/java/examples/OrderFulfilment.java) | testing a workflow whose workers are all local, with no server ([test](src/test/java/examples/OrderFulfilmentTest.java)). Each test runs in memory (`DurableTestEnvironment.inMemory()`), then through the real worker path against a server inside the test (`inMemoryServer()`). Timers are skipped, and a Mockito spy makes a worker fail once |
| [Remote workers](src/main/java/examples/Checkout.java) | a workflow that calls workers run by other teams and services: one through a Java interface, one by name ([test](src/test/java/examples/CheckoutTest.java)). The test mocks the interface with Mockito (`when`, `thenThrow`, `verify`, `inOrder`) and stubs the by-name worker with `env.task(...)` |
| [Chaos testing](src/main/java/examples/TripBooking.java) | trips booked while workers die, come back and get cut off, each ending as it does without faults. In a unit test, three hosts of an in-memory server under `env.chaos(seed)` ([test](src/test/java/examples/TripBookingChaosTest.java)). Against a real server, the harness books the same trips ([`TripBookingChaos`](src/main/java/examples/TripBookingChaos.java)) under `harness/workflow-chaos.sh` with worker processes killed, paused and cut off |
| [Reusing workers](src/main/java/examples/Reuse.java) | a workflow that hosts no task of its own: it calls workers another team already runs ([`ExistingWorkers`](src/main/java/examples/ExistingWorkers.java)), by name and through a typed interface, in a task domain |
| [repeatUntil with @OutputParam](src/main/java/examples/RepeatUntilOutputParam.java) | `repeatUntil` on a task that names its result with `@OutputParam` |
| [Pull request review](src/main/java/examples/PullReviewCrew.java) | a coordinator model splits a diff into groups, a reviewer per group runs in a child workflow of its own, all at once, and a writer merges the findings into one comment; a reviewer that fails is retried, and a group that never succeeds is named as skipped. The linter is a Python worker ([`linter_worker.py`](workers/linter_worker.py)): start it first with `python3 native-examples/workers/linter_worker.py` |

### Agentic

| Example | What it shows |
|---|---|
| [Tool calling](src/main/java/examples/agentic/SupportAgent.java) | an agent whose tools are your `@WorkerTask` methods: `Tool.of(Tasks::orderStatus, "...")`, `.tools(...).send()`, and a plain Java loop that runs the tools the model asks for (`call.run()`), sends their results back as turns, and stops at a step or token budget |
| [Chat](src/main/java/examples/agentic/Chat.java) | a conversation that is a workflow: each message an `@Update`, the history a `@Variable`, every answer asked with the whole conversation (`.messages(history)`); it lives as long as the conversation, holding no thread while it waits |
| [Research](src/main/java/examples/agentic/Research.java) | a planner model splits a topic into questions (structured output), `fanOut` researches each in a lane of its own, a writer combines the findings |
| [Reflection](src/main/java/examples/agentic/Reflection.java) | draft, review by a judge model (structured output), revise with its feedback, until it approves or the rounds run out |
| [RAG](src/main/java/examples/agentic/Handbook.java) | answers from your own documents: `index(ref, DOCS).add(id, text)` into a vector index, every document at once; `search(ref, DOCS).query(question)` for the nearest, given to the model as its only context, with the sources returned |
| [Guardrails](src/main/java/examples/agentic/Guardrails.java) | a moderator model screens the request; the main model falls back to another on `TaskFailure`; a worker redacts the answer; `maxTokens` caps its cost |
| [Coding harness](src/main/java/examples/agentic/CodingAgent.java) | a model writes code; each turn it answers with a file, which the harness saves to the workspace, or with tool calls: `compile`, `run`, `git_commit`, `git_push`, workers whose results go back to it. A compile error comes back, the model fixes the code, and it ends by committing and pushing. The tools are dummies over an in-memory workspace |
| [Support desk](src/main/java/examples/agentic/SupportTicket.java) | a model routes each ticket, a `switchOn` hands it to that team's agent or to a person ([`SupportTicket`](src/main/java/examples/agentic/SupportTicket.java)); `fanOut` handles a whole inbox at once ([`SupportDesk`](src/main/java/examples/agentic/SupportDesk.java)) |

### Deterministic

`@Workflow(compiled = true)` compiles the method into a definition the server runs with no replay,
ending exactly as the native run of the same code would. [Compiled workflows](../design/native-workflows/compiled.md)
explains what compiles, how a compiled run stays exact, and what is refused (each place with its
line) when the host starts.

| Example | What it shows |
|---|---|
| [Loan decision](src/main/java/examples/deterministic/LoanDecision.java) | a **deterministic** workflow: `@Workflow(compiled = true)` compiles the method, when its host starts, into a regular definition the server runs on its own, with no replay. Its ifs on a task's result are SWITCHes, `monthly * 3 <= income` JavaScript with Java's meaning, `outcome` set in each arm read from the arm that ran, the early `return` a TERMINATE; `months = 0` fails with `ArithmeticException: / by zero`, as Java does |
| [Ticket triage](src/main/java/examples/deterministic/TicketTriage.java) | a deterministic workflow around a model: the model routes the ticket (`as(Route.class)`), a Java `switch` on its team is a SWITCH with a case per team, an urgent ticket pages the on-call. The model's answer is decoded as Java decodes it, by a check task: one that does not fit `Route` fails the run as the native one fails |
| [Invoice matching](src/main/java/examples/deterministic/InvoiceMatching.java) | a deterministic workflow with Java the server cannot run: a regex and `Integer.parseInt` read the email, so **glue** tasks run that Java on a host, up to the next task, and a SWITCH takes the arm they reach (pay, or flag); the rest of the graph is the server's |
| [Customer onboarding](src/main/java/examples/deterministic/CustomerOnboarding.java) | a deterministic workflow made of sub-workflows: `child` waits for a compiled child (`verify_identity`, whose early return ends it) and decides on its result; a **native** child (`provision_account`, a loop over services, not compiled yet) is called the same way; `startWorkflow` starts a compiled welcome series and does not wait. The native counterpart is [Sub workflows](src/main/java/examples/SubWorkflows.java) |

Strict determinism goes with [Determinism in native workflows](../design/native-workflows/determinism.md),
which explains why workflow code must take the same path each time it runs and how to write it so.

Each example has an in-memory test next to it, under `src/test/java` in the same package. The test runs the
workflow without a server, with the answers of tasks, models, tools and agents given by the
test. Use them as a starting point for testing your own workflows.

## Running

You need a Conductor server. The HTTP, LLM, MCP and agent examples, loan pre-qualification, the
agentic ones, and ticket triage also need the stub in
`stubs/ai_stub.py`, which stands in for a web API, chat models, an embedding model, an MCP server
and an A2A agent:

```shell
python3 native-examples/stubs/ai_stub.py 8765 &
```

Start the server with these settings:

| Setting | Needed by |
|---|---|
| `conductor.workflow-message-queue.enabled=true` | Signals (and Chat), for their signal, update and query handlers |
| `conductor.ai.litellm.baseURL=http://localhost:8765` | LLM, loan pre-qualification, agent harness, the agentic examples and ticket triage, so that the server's LiteLLM provider reaches the stub's models |
| `conductor.ai.ollama.baseURL=http://localhost:8765` | RAG, for the stub's embeddings, through the server's Ollama provider |
| `conductor.vectordb.instances[0].name=docs`, `.type=postgres`, `.postgres.datasourceURL=jdbc:postgresql://...`, `.postgres.user`, `.postgres.password` | RAG: a Postgres database with the pgvector extension (`CREATE EXTENSION vector`), as the vector database `docs` |
| `conductor.a2a.callback.url=<the server's URL>` | only for agents called with `pushNotifications(...)` (not used in the agent example) |

Then run any example by its class name, from the repository root:

```shell
export CONDUCTOR_SERVER_URL=http://localhost:8080/api
./gradlew :native-examples:helloWorld
./gradlew :native-examples:agentHarness
./gradlew :native-examples:loanDecision
```

Each prints the execution's id: open it in the Conductor UI, at `/execution/<id>`, to see the diagram. Set `STUB_URL`
when the stub is not on `http://localhost:8765`.

These tasks set `CONDUCTOR_DEV=true`, which runs the workflows in dev mode: a pause at a breakpoint does not time out
the continuation, and every continuation replays. An example started with your IDE's Debug is in dev mode too, since the
debugger is on its command line; `CONDUCTOR_DEV=false` turns it off.

Run the examples' tests:

```shell
./gradlew :native-examples:test --tests 'examples.*'
```

Each test closes the `DurableTestEnvironment` it makes: with try-with-resources, or in an
`@AfterEach` for one kept in a field.

## The SDK's own checks

The checks of native workflows themselves (correctness suites in memory and against a real
server, the kitchensink, the durability bench and its chaos runs, the drawing checks) are not
examples: they are in the [`harness`](../harness/README.md#native-workflow-harness) module.
