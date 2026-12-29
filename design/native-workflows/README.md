# Native workflows

Status: implemented. The SDK lives in `conductor-client` under `org.conductoross.conductor.sdk`
(public API), `.internal` (replay engine, host internals) and `.testing` (in-memory test
environment and replay check). The examples are the `native-examples` module; the runnable kitchensink and the SDK's checks, benches and chaos runs are the `harness` module. The
server side is on `conductor-oss/conductor` branch `design/native-workflows`; its
`proposals/native-workflows/06-implementation.md` lists what was validated and where the
implementation differs from this design (fan-out lanes instead of dynamic-fork stages, a
stateless always-replaying worker, `startWorkflow` returning nothing, and the embedded test tier
and debugger not yet built).

Workflows written as ordinary Java. Any method on any class becomes a workflow with `@Workflow`.
Tasks are today's `@WorkerTask` classes, unchanged. A workflow takes its task classes as
constructor parameters and calls them directly (`tasks.reserve(order)`): what it gets is a stub
whose calls schedule the task. A task with no Java method is called by name, `task("name")`. Real `if`,
`switch`, loops, `try`/`catch`, local variables and helper methods. No base class, no interface,
no compiler, no annotation processor. The SDK uses `SerializedLambda` to resolve method
references, reflection on the referenced methods for input and output types, `StackWalker` for
call sites, and ASM to read compiled code when it draws the graph and to write the task stubs. ASM
is bundled inside the `conductor-client` jar under `org.conductoross.conductor.shaded`, not a
dependency of it, so an application's own version never clashes with it.

**Task stubs.** The SDK creates the workflow object, a new one for each replay, and passes a stub
for each constructor parameter whose class has `@WorkerTask` methods. A call on the stub schedules
the task (on replay it returns the recorded result), as `task(...)` does; calling a method that is
not a `@WorkerTask` method throws. The stub is a generated subclass, created without running the
task class's constructor, so a task class with dependencies needs nothing extra; a final task
class or task method fails with a clear message. A real task object in the workflow would run its
methods inside the workflow on every replay, so it is rejected: a field holding one fails when the
workflow is created, and `new` of a task class in workflow code fails when the code is read.
Outside Spring a workflow constructor may take only task classes; anything else needs
`conductor.host().workflows(Type.class, factory)`, whose factory gets the task stubs from
`Conductor.stub(OrderTasks.class)`. In Spring other parameters are injected.

**One class for both.** A workflow class can have `@WorkerTask` methods of its own, and its workflow
calls them directly: `withdraw(amount)`. The SDK creates such a workflow as an instance of a
generated subclass whose task methods schedule their tasks; its constructor runs and its fields are
its own. The class, its constructor and its task methods must be open to a subclass: a final class,
a private constructor, or a private, static or final task method fails when the workflow is hosted.
So does a factory, whose instances are not of the subclass. Registering the class is enough:
`conductor.host().workflows(MoneyTransfer.class).startHosting()` finds its tasks and runs them on an ordinary
instance created for them. An object given to `.tasks(...)` that has the same task runs it instead,
which is how a test passes a mock, or an application an instance it set up itself.
`.discoverTasks(false)` (in Spring, `conductor.workflows.discover-tasks=false`) hosts the workflow
and leaves its tasks to another process.

**The one sentence:** every static call imported from `Conductor` goes to the server and shows in
the graph; everything else is just Java.

## Files

| File | What it is |
|---|---|
| `design/native-workflows/determinism.md` | the guide to determinism: how a replay works, what is recorded, what retry and rerun do, how to write a workflow that takes the same path every time, and the strict determinism check |
| `design/native-workflows/compiled.md` | compiled workflows: `@Workflow(compiled = true)` turns the method, when its host starts, into a regular definition the server runs with no replay, with Java the server cannot compute exactly in glue tasks; what each construct becomes, how a compiled run ends exactly as the native one, and what is refused |
| `harness/src/main/java/kitchensink/KitchenSinkWorkflow.java` | a plain class whose `@Workflow` method mirrors `rest/src/main/resources/kitchensink/kitchensink.json` in section 1, and adds timers, loops, signals, updates, queries, human tasks, callbacks, compensation and LLM in section 2, iteration, MCP and A2A agents in section 3, the constructs composed inside each other in section 4, and Conductor's own constructs in section 5 (`switchOn`, `doWhile`, `forEach`, `repeatUntil`, `fanOut`, a workflow started by name, `random()`, `workflowId()`); sections 2 to 4 decide with plain `if` and `switch` and loop with plain `for` and `while`, which are code and leave no task; section 1's decision is `switchOn("switch_oddEven", ...)`, the SWITCH of the JSON kitchensink |
| `harness/src/main/java/kitchensink/SubFlow.java` | `sub_flow_1` as a `@Workflow` method, called as a typed child |
| `harness/src/main/java/kitchensink/KitchenSinkTasks.java` | the tasks: today's `@WorkerTask` class, unchanged |
| `harness/src/main/java/kitchensink/KitchenSinkModel.java` | input, output and payload records |
| `harness/src/main/java/kitchensink/Main.java` | host and client through one `Conductor` entry point |
| `native-examples/src/main/java/examples/` | the examples to learn from (`native-examples/README.md`), in three packages: `examples` (hello world, conditionals, loops, parallel, sub workflows, signals, timers, error handling, HTTP, human in the loop, LLM, MCP, an agent, an agent harness...), `examples.agentic` and `examples.deterministic`; one class each, with a Gradle task named after it (`./gradlew :native-examples:helloWorld`) and an in-memory test in the same package |
| `harness/src/main/java/primitives/` | one workflow per construct, each file showing its alternatives side by side: `TaskCalls` (stub, by name), `SwitchCase` (`if`, `switch` over strings, ints and enums, switch expressions, `switchOn`), `Loops` (`for`, for-each, `while`, `do`-`while`, `doWhile`, `forEach`, `repeatUntil`), `Parallel` (`async`, `join`, `fanOut`), `SubWorkflows` (`child`, `startWorkflow`), `Timers` (`sleep`, `sleepUntil`, `awaitCondition`, `@Schedule`), `Messages` (`@Variable`, `@Signal`, `@Update`, `@Query`), `Errors` (retries, `TaskFailure`, compensation, failing the run), `SideEffects` (`once`, `now`, `random`, `workflowId`), `SystemTasks` (HTTP, event, human, external wait, LLM, MCP, agent); `PrimitivesServerTest` runs them all against a real server, checks each result and the execution, and replays each execution against its code |
| `harness/src/main/java/conformance/Conformance.java` | 160 scenarios, each with an expected result and graph: in memory (`ConformanceTest`), against a real server (`ConformanceServerTest`, `./gradlew :harness:serverTest`) and under worker faults (`workflow-chaos.sh`) |
| `harness/src/main/java/loops/LoopShapes.java` | each loop shape written twice, in plain Java and with its construct: `do`-`while` and `doWhile`, `for (;;)` with a break and `doWhile`, for-each and `forEach`, a polling `while` and `repeatUntil`; checks the result against a server |
| `native-examples/src/main/java/examples/agentic/SupportTicket.java` | an agentic customer-service ticket: a model (LLM_CHAT_COMPLETE) reads the ticket and answers, as a typed `Routing` record, which team should take it; a `switchOn` on that team hands the ticket to the team's agent (AGENT over A2A), or to a person (HUMAN) when no team fits; a second model call drafts the customer's reply. Runs against the stub's chat model through the server's LiteLLM provider (`--conductor.ai.litellm.baseURL=http://localhost:8765`); `SupportTicketTest` runs it in process with stubbed answers |
| `native-examples/src/main/java/examples/agentic/SupportDesk.java` | the same for an inbox of tickets, all at once: `fanOut` over the tickets, each handled by `SupportTicket`'s code |
| `harness/src/main/java/agents/Agents.java` | AI agents through AGENT tasks against the stub A2A agent (`native-examples/stubs/ai_stub.py`): two long-running agents started in `async` lanes while the workflow goes on, one polled (`pollInterval`) and one calling back (`pushNotifications`, which needs `conductor.a2a.callback.url`), joined at the end; a conversation (`agent(ref)` is the conversation; each `ask` continues it), a header, structured output in an artifact, an agent that asks for input answered by a person, and a failing agent caught as `TaskFailure`; checks the result and the execution against a server |
| `harness/src/main/java/switches/Switches.java` | `switchOn` edge cases against a server: a case with tasks, a nested switch, an empty case, the default case, and a value no case handles (the workflow fails) |
| `harness/src/main/java/failures/Failures.java` | an unchecked exception from workflow code: thrown by the workflow method it fails the workflow with the exception as the reason; thrown in an `async` lane nothing joins, the workflow completes and the exception is in the log of the task the lane ran last |
| `harness/src/test/java/kitchensink/KitchenSinkTest.java` | unit tests with a mocked task class and the in-memory environment, plus a replay test |

## Round 4: what changed and why

| Before | Now | Why |
|---|---|---|
| `class X extends DurableWorkflow<I, O>` with an abstract `run` | `@Workflow` on any method of any class | the annotation is the whole contract; nothing to extend or implement |
| `ActivityInterface` + `ActivityImpl`, stub by proxy | one `@WorkerTask` class, taken as a constructor parameter and called directly, `tasks.task1(mod, oddEven)` | today's worker model, no interface to write; the SDK generates the stub, the compiler checks the arguments, reflection on the method gives the types at runtime |
| "activities" | "tasks" everywhere: `task(...)`, `TaskFailure`, `.tasks(...)` on the host | Conductor's term |
| inherited methods | static methods on `Conductor`, normally static-imported so calls read bare | no base class to occupy the inheritance slot |
| all fields durable, `transient` opts out | `@Variable` fields are workflow variables; other fields are ordinary | a service class has injected clients and caches; those must never be persisted, and `@Variable` maps to `workflow.variables` by name |
| `run(name, () -> ...)` | `once(name, () -> ...)` | `run` collided with the natural name for a workflow method |
| generics on the workflow class | generics only where Java infers them: `Future<T>`, `WorkflowHandle<R>`, `Optional<T>` | erasure never matters because the runtime takes every type from the referenced method, not from a type parameter |

## How it reads

```java
public class OrderService {

    private final InventoryTasks inventory;   // stubs from Conductor: calls schedule the tasks
    private final PaymentTasks payments;

    public OrderService(InventoryTasks inventory, PaymentTasks payments) {
        this.inventory = inventory;
        this.payments = payments;
    }

    @Variable private String stage = "new";

    @Signal("cancel")
    public void cancel(CancelRequest r) { stage = "cancelled"; }

    @Workflow(name = "order", version = 1)
    public OrderResult processOrder(OrderRequest order) {
        Future<FraudResult> fraud = async(() -> http("fraud").post(FRAUD_URL).body(order).as(FraudResult.class));
        List<Reservation> reserved = fanOut(order.items(), item -> inventory.reserve(item));
        join(fraud);
        if (fraud.resultNow().flagged()) return OrderResult.rejected();

        Payment payment = switch (order.paymentMethod()) {
            case CARD    -> payments.chargeCard(order);
            case INVOICE -> payments.issueInvoice(order,
                                 human("approval").assignee("finance").await(Approval.class, Duration.ofDays(2)).orElseThrow());
        };
        sleep(Duration.ofMinutes(5));
        return OrderResult.ok(payment);
    }
}
```

`InventoryTasks.reserve` and `PaymentTasks.chargeCard` are `@WorkerTask` methods, exactly as a
worker is written today. The workflow takes the task classes as constructor parameters and gets
task stubs, so each call schedules the task (see Task stubs above). The workflow has a compile-time dependency on the task classes, which is
what makes the arguments type-checked; a task owned by another team or written in another language
is called by name with `task("name").input(...).as(T)`, or through a typed interface of
`@WorkerTask` methods that nothing in this process implements or hosts (`reuse/Reuse.java`). A
worker that polls in a domain is reached with `.taskToDomain(...)` on the start builder. A task
definition owned by someone else is never overwritten at registration, so its retries and timeouts
stay its owner's.

If deployed code stops matching a running execution, the execution is held, not failed: it stays
running, shows why on the execution page, and continues when a compatible build is running. Graph
discovery and `switchOn` previews read the compiled code and run nothing; `workers.discovery(false)`
leaves the graph out of the registered definition.

An execution keeps, in `metadata.native.graph` of its definition, the graph its code had when it
started. The graph is written once, at registration and at start, and never changes after; it has
the shape of a workflow definition's `tasks`. The execution page draws what ran (The diagram,
below). A worker whose code has another graph holds the execution and names the difference, so
changed code needs a new `@Workflow` version while executions run
(`conductor.workflow.<name>.strictDefinition=false` relaxes this: determinism.md, rule 7).

The `switch` on the payment method is plain Java: it is code, so the execution shows the calls of
the arm taken, `charge_card` or `approval` then `issue_invoice`, in order, and no SWITCH. The fraud
check is code too. When the decision should be a step of the workflow, with every arm drawn, the
one taken marked and the value recorded, write it as `switchOn`:

```java
Payment payment = switchOn("payment", order.paymentMethod())
        .when(CARD,    () -> payments.chargeCard(order))
        .when(INVOICE, () -> payments.issueInvoice(order,
                             human("approval").assignee("finance").await(Approval.class, Duration.ofDays(2)).orElseThrow()))
        .get();
```

## The API, in one table

Static methods on `org.conductoross.conductor.sdk.Conductor`.

| Call in workflow code | Server task | Wakes the code |
|---|---|---|
| `tasks.method(args...)` on a task stub | SIMPLE, named by `@WorkerTask`; retried per its definition (by default 3 retries, 60 seconds apart, as a task of any Conductor workflow), then marked optional so a final failure reaches the code | when the task completes, or fails after its retries |
| `task(name).input(...).as(T)` | SIMPLE, name chosen at runtime | when the task completes |
| `once(name, () -> ...)`, with a value or, for an action to run once, without | none; the value is recorded (`recorded`) on the continuation marker of the task the code pauses on next | never; runs in place |
| a plain `if`, `switch`, `for`, `while`, `do`-`while`, `break`, `continue` | none: it is code, which replay runs again. The calls made inside it are tasks like any other, in the order made, with nothing around them | at each call inside it |
| `doWhile(name, () -> { ... }, () -> condition)` | no task of its own: its body runs, then again while the condition holds, as ordinary code; each pass's outcome is recorded, so a replay makes the same number of passes; every step made from the body or the condition is tagged with `name` in `metadata.loops` (inside the `doWhile` and `forEach` loops around the call) and its pass in `metadata.passes`. The execution diagram draws a DO_WHILE named `name` whose iterations are the passes, each showing the tasks that ran in it. Another `doWhile` or a code-bodied `forEach` inside the body nests | at each call inside it |
| `async(() -> ...)` returning a `java.util.concurrent.Future` (a `Future<Void>` for a body that returns nothing), `join(f1, f2)` then `resultNow()`, or `Future.get()` | FORK_JOIN + JOIN, one branch per async block that calls the server, each with its own continuation points; a block that returns without a server call is plain Java. `async` does not wait: lanes still running at the next durable call get a JOIN that completes at once, and a later `join` or `get` adds a JOIN naming those lanes. It works inside another `async` block, and a join waits for what the lane started. | each branch when its own task completes |
| `fanOut(items, item -> ...)`, returning the `List` of results once every item is done; `fanOutEach(items, item -> ...)` for a body that returns nothing | FORK_JOIN with one branch per item + JOIN; drawn as FORK_JOIN_DYNAMIC + JOIN in an untaken case or the registered definition, where the items are not known | once |
| `child(Other::method, input)` / `childAsync(...)`, for a `@Workflow` method with a result or without | SUB_WORKFLOW, typed by the referenced `@Workflow` method | when the child completes |
| `child(name, version, input, R.class)`, for any registered definition | SUB_WORKFLOW naming it; the result is the child's output as `R` | when the child completes |
| `child(ref, definition, input, R.class)`, for a `WorkflowDef` the code builds (by hand, or with `ConductorWorkflow.toWorkflowDef()`) | SUB_WORKFLOW `ref` carrying the definition inline; nothing is registered, the server starts the child from the copy in the task. The definition is read when the call is first made, so a replay gets the result of the child that ran. Its mappings (`${workflow.input.x}`, `${task.output.y}`) are sent as written; data put into it goes through `literal(value)`, which escapes every `${` so the child does not evaluate it. A definition with no name, no tasks, or a native one is refused at the call. The registered graph and an untaken case show it as SUB_WORKFLOW `ref` without its definition, which exists only at run time | when the child completes |
| `startWorkflow(name, version, input)` / `startWorkflow(Other::method, input)` | START_WORKFLOW | never (fire and forget); a failure shows in the UI only |
| `sleep(duration)` | WAIT with duration | when the timer fires |
| `repeatUntil(body, condition, backoff)` | DO_WHILE { WAIT, task }; the first check runs after one interval | once, when the loop ends |
| `sleepUntil(instant)` | WAIT with `until`; the server resolves it to the minute, so the instant is rounded up to the next minute | when the time is reached |
| `forEach(name, items, this::method)` or `forEach(name, items, item -> method(item, a, b))` | DO_WHILE over `items` that the server runs, one task per item, one after another. A method reference names a task that takes the item as its only parameter; a lambda that is exactly one task call, read from its compiled body, has as arguments the item, values captured from the code before it, or constants. The task may return a value or nothing (`null` per item) | once, when every item is done |
| `forEach(name, items, item -> { ... })` with any other body (an `if`, a computed argument, several calls, a helper method) | no task of its own: a loop of the code, as `doWhile`, one pass per item in order. Every step the body makes is tagged with `name` in `metadata.loops`, its pass (the item's index + 1) in `metadata.passes` and the number of items in `metadata.loopItems`, so the diagram's DO_WHILE has one iteration per item, also for an item whose pass called nothing. Returns a list of nulls, one per item | at each call inside it |
| `mcp(ref).server(url).listTools()` / `.call(tool, args)` | LIST_MCP_TOOLS / CALL_MCP_TOOL, run by the server's MCP client; retried like HTTP (`.retries(count, delay)`) | when the call completes |
| `agent(ref).remote(cardUrl).ask(text)` / `agent(ref).conductor(name, version).ask(text)` | AGENT: an A2A call to a remote agent (an agent card URL is discovered), or a Conductor agent | when the agent replies |
| `external(ref).await(T.class, timeout)` | WAIT completed by `POST /api/tasks/{workflowId}/{ref}/COMPLETED` | when completed or timed out |
| `awaitCondition(() -> ..., timeout)` | WAIT completed by the handler lane | when the condition holds or times out |
| `human(ref)...await(T, timeout)`, with `.title(text)`, `.assignee(who)` and `.input(map)` for what the person is asked | HUMAN with a retry-style timeout policy, so a timeout is an empty result, not a failed workflow; the title is its `displayName` input, the assignee its `assignee` input, which the server does not act on | when answered or timed out |
| `human(ref)...awaitUnless(T, timeout, () -> ...)` | HUMAN as `await`, marked `metadata.until`; a handler run whose condition holds releases it with `status: SKIPPED` and `conductor.endedBy: condition` in its output. A server that does not know the status completes it, and the output still says why. A condition that already holds creates no task | when answered, when the condition holds, or timed out; `HumanOutcome.ended()` says which |
| `http(ref).get/post(...).as(T)` / `.asJson()` | HTTP | when the call completes |
| `event(ref).to(sink).send(payload)` | EVENT | never |
| `llm(ref).model(...).prompt(...).as(T)`; `.messages(history)` for a conversation; `.tools(Tool.of(Tasks::m, "..."))` and `.send()` for the tools the model asks for, run by `call.run()` | LLM_CHAT_COMPLETE | when the call completes |
| `llm()`, `mcp()`, `human()`: the same calls with no ref | the same task, named `llm`, `mcp`, `human` (then `_2`, `_3`, …, as task calls are); name a ref only where code finds the task by it, such as completing a human task | as the call with a ref |
| `index(ref, VectorIndex).add(id, text)` / `search(ref, VectorIndex).query(text)` | LLM_INDEX_TEXT / LLM_SEARCH_INDEX, embedded and stored by the server in its vector database | when the call completes |
| `switchOn(name, value).when(key, body)…otherwise(body).get()` / `.run()` | SWITCH named `name` (`evaluatorType: native-code`, `switchCaseValue` the value's string form), with every declared case as a branch and a default branch: the taken case's body runs inline as ordinary workflow code and its calls land inside that branch, in the fragment or after the task the code paused on there; each untaken case shows a preview of the calls its body would have made (`<task>_if_<key>` entries, never run); the first call after the body is anchored after the switch (`metadata.after`). The server records `selectedCase` in the task's output and the UI marks that branch. A key is compared with the value's string form; declaring a key twice is an error at the call | never by itself; the body's calls wake the code as usual |
| `now()`, `random()` | none; recorded with the continuation | never |
| `@Variable` fields | workflow variables, written by every continuation's completion (only what changed); readable as `workflow.variables` | never |
| `@Signal`, `@Update` methods | handler lane: no task; a marker on the execution (`nativeState.handlers`) that each message wakes, and whose poll hands the worker the claimed messages; each message applied once: every handled message is in `nativeState.replies` by the client's message id (an update with its reply), kept 10 minutes, at most 500 | handler runs on a worker between continuations |
| `@Query` methods | none: the client restores an instance from the execution's `@Variable` values and runs the method itself | never; works on completed executions, writes nothing, and any change the method makes is discarded. It sees messages the execution has applied, not ones still queued |
| `return value` / `throw WorkflowFailedException` | workflow output / FAILED with reason | |
| any other unchecked exception the workflow method throws | FAILED, with `<SimpleName>: <message>` as the reason; tasks that ran stay as they are, and a FAILED task named after the exception (a `TERMINATE` entry the code appends, never scheduled) marks where it threw, with that line as its site, tagged with the code loops (`doWhile`, `forEach`) it was in. An uncaught `TaskFailure` shows its own task FAILED instead. A retry removes the mark and runs the code again from its last continuation, so a fixed build continues the execution. In an `async` lane it is raised where the code waits for the lane (`join`, `get`); a lane nothing waits for does not fail the workflow, and the worker writes the exception to the log of the task the lane ran last | |
| `catch (TaskFailure e)` | none; the task stays FAILED in the UI, the lane continues | |

Plain Java control flow costs nothing and draws nothing: an `if`, `switch` or loop is code, and
only the calls it makes are steps. Replay runs it again; when it now takes another way, the next
call differs from the recorded one, and that is a divergence (determinism.md). Seeing a decision
with every branch and which one was taken is a core Conductor capability, so it is one call away:
`switchOn` is a real SWITCH task, with a name and case keys of your choosing, the value recorded as
`switchCaseValue`, the arms not taken showing what they would have run, and a value no case handles
running `otherwise`, or failing the workflow with `switch <name> has no case for <value>` when there
is none. A `switchOn` takes the case it recorded whatever value the code computes then, so a value
that came from something unrecorded cannot move a retry or rerun to another case.

Input and output mapping: a `@Workflow` method with one record parameter takes the record's fields
as the workflow input, which is how the JSON kitchensink's `{"mod", "oddEven", "task2Name"}` maps
onto `KitchenSinkInput`. A null record and a record of nulls are the same input `{}`: the method
receives a record whose fields are null. Several parameters map by name. The return value is the
workflow output. Task methods map the same way. Parameter names need `-parameters` or
`@InputParam`, as today, and registration fails fast with that message when neither is present.

Method references and overloads: a `@WorkerTask` or `@Workflow` method that is overloaded cannot be
referenced unambiguously, and the compiler says so. Do not overload them.

### Workflow options

| Option | Where | Server behaviour |
|---|---|---|
| failure workflow | `@Workflow(failureWorkflow = "name", failureWorkflowVersion = n)` | started when the execution fails or times out, with `workflowId`, `reason` and `failureStatus` in its input; the failed execution's output gets `conductor.failure_workflow` |
| schedule | `@Schedule(cron = "0 0 9 * * MON-FRI", zone = "UTC", input = "{}")` on the `@Workflow` method, repeatable | registered with the Conductor scheduler (`POST /api/scheduler/schedules`) when the workers start; needs `conductor.scheduler.enabled=true`. Registration overwrites the schedule, including `paused`, so a schedule paused in the UI is resumed by the next worker start unless the annotation says `paused = true` |
| priority | `conductor.newExecution(X::run).priority(5).start(input)` | the execution's priority (0 to 99), used to order its tasks in the queues |
| continuation timeout | `conductor.host().workflows(X.class).continuationTimeout(Duration.ofSeconds(30))`, or `conductor.workflow.<name>.continuationTimeout` / `conductor.workflow.all.continuationTimeout` (seconds, or ISO-8601 such as `PT2M`) | the continuation lease (`metadata.native.continuationTimeoutSeconds`): how long a continuation handed to a worker may go unanswered before the server hands it to another worker; 30 s by default, an hour in dev mode; must exceed the longest replay |
| code kept in memory | `conductor.host().workflows(X.class).parkTimeout(Duration.ofHours(1))`, or `conductor.workflow.<name>.parkTimeout` / `conductor.workflow.all.parkTimeout` (seconds, or ISO-8601); `conductor.workflow.<name>.maxParked` (1000). On by default; `parkTimeout=0`, or dev mode, replays every continuation | the execution is pinned to the host that holds it: `nativeState.pinnedTo` and `stamp` from the completion's `pin`; its next continuation is offered to that host's own queue first, and to any host after `conductor.app.nativeWorkflow.pinTimeout` (5 s). See "Code kept in memory" under "How an execution runs" |
| strict determinism | `conductor.workflow.<name>.strictDeterminism=true`, else `conductor.workflow.all.strictDeterminism`; off by default | none: the host refuses to start when the workflow's code reads a random source or the clock directly (rule 1 under "Rules for workflow code"), instead of warning |
| hosting | `@Workflow(threadCount = 20, pollingInterval = 100, pollTimeout = 500)`, overridden by `conductor.workflow.<name>.threadCount` (and `pollingInterval`, `pollTimeout`), else `conductor.workflow.all.*`; `conductor.workflow.<name>.paused=true` stops polling | none: each hosted workflow is a `TaskRunner` worker of its code type, as a `@WorkerTask` is of its task type: at most `threadCount` continuations at once (virtual threads), long polls of `pollTimeout` ms, `pollingInterval` ms between empty polls, each completed with a plain task update (the next continuation comes from the poll, always outstanding). Properties are system properties, or the Spring environment. A hosted `@WorkerTask` reads `conductor.worker.<task>.*`, else `conductor.worker.all.*`, else its annotation (`threadCount` 1 by default), as `AnnotatedWorkerExecutor` and Spring do |

## The developer's day

### First five minutes

```bash
conductor server start                      # local server and UI, as today
conductor init java order-service           # scaffolds a Maven project: one workflow, one task class, one test
cd order-service && ./mvnw -q compile exec:java
```

- `Conductor.of(client)` is the single entry point, over any `ConductorClient`: one from its
  builder, `ConductorClient.fromEnvironment()` (reads `CONDUCTOR_SERVER_URL` and
  `CONDUCTOR_AUTH_KEY`/`CONDUCTOR_AUTH_SECRET`, falling back to the local server), an Orkes
  `ApiClient` with keys, or the Spring bean. `conductor.host().workflows(...).tasks(...).startHosting()` starts the workers,
  `conductor.start(Cls::method, input)` starts an execution and returns its `WorkflowHandle`
  (a workflow method takes no parameter to four: `start(Cls::method)`, `start(Cls::method, a, b)`,
  and the same for `execute`, `attach`, `newExecution`, `child` and `startWorkflow`): the
  id, the UI link, signals, updates and queries, and the result, either blocking with
  `result(timeout)` or as a `CompletableFuture` with `resultAsync()`, which completes with the
  return value or with a `WorkflowFailedException`. One thread per `Conductor` checks every pending
  future; cancelling one only stops waiting. Closing a `Conductor` stops its workers and cancels
  the futures still waiting; the client stays its creator's to shut down.
- A workflow can also be started by calling its method, on a proxy: `MoneyTransfer transfers =
  conductor.proxy(MoneyTransfer.class)`. `transfers.transferMoney(a, b, amount)` starts an
  execution, waits for it and returns its result; `conductor.start(() -> transfers.transferMoney(a,
  b, amount))` starts one and returns its `WorkflowHandle` at once, for a workflow that runs long.
  The wait has no limit unless `proxy(Type.class, timeout)` sets one. Each call starts a new
  execution, so repeating one that timed out does the work again. The proxy is a generated
  subclass, as a task stub is: the class and its workflow methods cannot be final. An object made
  with `new` is an ordinary object whose workflow method runs in the caller's thread, without
  Conductor; `start(() -> ...)` refuses one it finds in a captured variable or a field. A proxy is
  for client code: called in workflow code it throws, and `child` is the call to use there.
- A server that is down never fails the application. `startHosting()` returns at once; the definitions
  are registered in the background, retried for as long as it takes with waits of 1, 2, 4...
  seconds up to a minute (randomised, so that many hosts do not retry in step), and each failed
  attempt is logged as an error. Polling backs off the same way. Only a fault in the code, such as
  a workflow class that cannot be created, fails `startHosting()`.
- Spring Boot: the starter auto-configures a `Conductor` bean over the configured `ConductorClient`
  bean (the Orkes `ApiClient`, with keys, when one is configured), so it can be injected, and
  hosts the application's workflows with no setup code: every class with a `@Workflow` method
  under the application's packages, found as JPA entities are. A workflow class need not be a
  bean; each replay gets a new instance, with task stubs (below) for its task-class constructor
  parameters and other parameters and `@Autowired` fields injected from the context.
  Where a workflow class is injected, it is as a proxy: `orders.process(order)` starts an execution
  and waits for its result, for at most `conductor.workflows.call-timeout` when that is set, and
  `conductor.start(() -> orders.process(order))` returns its handle. This holds for a class that
  is a `@Component` too, whose object then only runs its `@WorkerTask` methods, and in a service
  that hosts no workflows. A `@Bean` method that returns `conductor.proxy(Type.class,
  timeout)` gives one class a timeout of its own.
  `@WorkerTask` beans stay on the starter's worker executor (one poller per task); the starter also registers their task definitions. Hosting
  starts when the application has started and stops before the context closes;
  `conductor.workflows.enabled=false` turns it off in a service that only starts workflows.
  Example: `native-examples-spring`. Planned: `spring-boot-devtools` hot restart with in-flight
  executions surviving it. The build sets `-parameters`.
- Finding executions: `conductor.search(OrderService::processOrder).status(RUNNING).startedAfter(t)
  .limit(20).list()` gives typed `WorkflowHandle`s, newest first, and `.count()` how many there are.
  It has only conditions the server indexes: status, correlation id, start time, and the text of the
  input and output. A server ignores a condition on anything else, `@Variable`s included, and answers
  with executions that do not match it, so there is no such condition to give; `query` reads the
  variables of an execution found.
- Managing one: a handle has `pause()`, `resume()` and `terminate(reason)` for a running execution,
  `retry()` for one that failed (on from the failed task, or from where the code threw), and
  `restart()` and `rerunFrom(taskReferenceName)` for one that has ended. Pause, resume and
  terminate are tried again when the server did not apply them (it cannot be reached, or it answers
  408, 425 or 429, or 503 with a `Retry-After` header), three more times at most, after 2, 4 and 8
  seconds (the `ConductorClient`'s `retryWaits`, which every client of it shares). They are sent
  once when the server might have applied them: it got the request and gave no answer in time, or a
  proxy answered 502, 504, or 503 with no `Retry-After`. The call then fails, and the status of the
  execution says what happened. `completeTask` is tried again the same way. Signals and updates are
  also tried again when it is not known whether the server applied them: the code applies a signal
  or an update once for each id. These are the client's own attempts: OkHttp can still send a
  request again by itself when a pooled connection breaks. Retry, restart and rerun are always sent once,
  since a repeat would run tasks twice. A restart runs the code
  registered now for the execution's version from its start; a rerun keeps what was recorded before
  the task. The server refuses signals and updates for a paused execution. The
  in-memory test server serves the search and all of these, and a `TestRun` has `pause()`,
  `resume()`, `retry()`, `restart()` and `rerunFrom(...)`; it refuses a rerun from a task in a fork or a loop,
  which needs a Conductor server.
- Answering people's tasks: `run.humanTasks()` lists the human tasks the execution is waiting on
  now, in the order asked (in a loop, `review`, then `review_2`; in parallel lanes, all of them),
  and `run.nextHumanTask(timeout)` waits for the first. Each `HumanTaskHandle` has what the workflow
  asked, `ref()`, `title()`, `assignee()`, `input()` and `input(name, Type.class)`, and
  `complete(answer)`, which the workflow's `await(Type.class, timeout)` reads as that type.
  `complete` refuses a task that is no longer waiting (answered, timed out, or closed by
  `awaitUnless`), since the server would drop the answer without a word. A task is listed once
  it is in progress, as `completeTask` waits for. `completeTask(ref, answer, timeout)` stays for a
  caller that knows the ref, and for `external(ref)` waits.
- Existing users: a `@WorkerTask` class is already a task class. Add a `@Workflow` method that
  calls it. Nothing else changes.

### Writing

- Names are optional everywhere except `once()`. Tasks are named by `@WorkerTask`, server steps by
  call site. The `.ref("task_2")` and `"fanout1"` in the kitchensink exist only to match the JSON.
- `@Workflow` without arguments names the workflow after the method in snake case, version 1.
  `@Workflow("incident")` is the same as `@Workflow(name = "incident")`; both with different names
  is refused. The method must be public: a `@Workflow` method that is not is refused, naming it.
- One instance of the workflow class serves one execution, and its `@Variable` fields are that
  execution's state. Name the class after what one execution is (`IncidentWorkflow`, not
  `Workflows`), and keep separate workflows in separate classes.
- Configuration comes in one of two ways:
  - **The workflow input**, for what changes from one execution to the next. It is recorded with
    the execution, shows in the UI and is the same on every replay.
  - **A constructor**, for what belongs to the deployment, such as an endpoint or a token. Register
    the class with a factory: `conductor.workflows(IncidentWorkflow.class, () -> new
    IncidentWorkflow(config.lokiUrl()))`. Nothing it gets is recorded. It runs on every host and
    for every replay, so it must give each host the same values, or a replay differs from the run
    it replays. A class made by a factory cannot have `@WorkerTask` methods of its own, which would
    run in the workflow on every replay: move them to a task class its constructor takes. A
    `workflowStub` never runs the constructor, so client code does not need the configuration.

  ```java
  public class IncidentWorkflow {
      private final String lokiUrl;

      public IncidentWorkflow(String lokiUrl) {
          this.lokiUrl = lokiUrl;
      }

      @Workflow("incident")
      public Report run(Alert alert) {
          Logs logs = http("logs").get(lokiUrl + "/loki/api/v1/query?query={service=\"" + alert.service() + "\"}")
                  .as(Logs.class);
          return new Report(alert.service(), logs.lines());
      }
  }

  conductor.workflows(IncidentWorkflow.class, () -> new IncidentWorkflow(System.getenv("LOKI_URL"))).init();
  ```
- A `@WorkerTask` method is ordinary Java that runs on the worker, not workflow code: `Conductor`'s
  workflow calls (`http`, `sleep`, `child`, ...) fail there with a message that says so. In a task,
  use plain Java, such as an HTTP client.
- `.as(T)`, on a task, an HTTP call or any other result, decodes with the SDK's Jackson, which
  ignores properties `T` does not have. So a snake_case response such as `{"channel_id": ...}`
  leaves `channelId` null: name the property with `@JsonProperty("channel_id")`, or the record
  with `@JsonNaming(PropertyNamingStrategies.SnakeCaseStrategy.class)` (Jackson 3,
  `tools.jackson.databind`).
- An API that reports a failure with a 200 and a flag (Slack's `{"ok": false, "error": ...}`)
  completes its HTTP task. Check the flag after the call and throw: `throw new
  TaskFailure("slack", "FAILED", reply.error())` fails the workflow as a failed task does, and a
  `catch (TaskFailure f)` around the call handles both.
- Records in, records out. The SDK's Jackson is preconfigured for records, `Optional`, `java.time`
  and enums.
- Execution metadata is static too: `workflowId()`, `correlationId()`, `attempt()`.
- Logging: SLF4J works as is; the SDK sets `workflowId` and `taskId` in the MDC on workflow and
  task threads.

### Running and debugging

- Breakpoints just work: the code runs on a plain thread while a continuation is processed.
  `devMode()` stretches the continuation lease to an hour so a pause at a breakpoint is not
  mistaken for a dead worker, scales timers down, and logs every pause with its source line and
  the UI link. The environment variable `CONDUCTOR_DEV` (`true` or `false`) sets it for every host
  of the process; the examples' Gradle tasks set it to `true`. When it is not set, dev mode is on
  in a JVM started for a debugger (`-agentlib:jdwp`, as an IDE's Debug starts it), with a warning
  in the log: a host left with JDWP on in production would otherwise hold a dead host's
  executions for an hour. `devMode(...)` in the code decides instead of both.
- Attach to any execution: `DurableDebugger.attach(KitchenSinkWorkflow.class, workflowId)` re-runs
  the class in the IDE against the recorded results of a real execution, local or production, with
  breakpoints and the real data. The CLI prints the invocation: `conductor workflow debug <id>`.
- Stack traces point at your code; SDK frames are stripped. `TaskFailure` carries the worker's
  exception class, message and stack.
- Every task links to source: the call site shows in the UI as `KitchenSinkWorkflow.kitchenSink:98`.
- Change code and keep going: restart the worker, in-flight executions continue by name matching.

### Testing

- **Tier 1, in memory:** `DurableTestEnvironment.inMemory()` runs the workflow code in process and simulates server steps. Milliseconds per test; `KitchenSinkTest` shows it.
  - **Your task classes:** a call such as `tasks.task1(...)` lands on the registered object: the real class, or a Mockito mock.
  - **Workers that run elsewhere** (another service or language): stub them by name with `env.task("charge")`. Its methods are `.respond(output)`, `.answer(input -> output)`, `.fail(reason)` (retried as the server retries it, then FAILED) and `.terminal(reason)` (FAILED_WITH_TERMINAL_ERROR at once); `env.task("charge_2")` answers one call.
  - **Server steps:** HTTP, human, external waits, LLM, MCP and agent steps answer from `env.http(...)`, `env.human(...)` and the other stubs.
  - **Timers:** skipped, and the run's `now()` moves by what they skipped.
  - **Failures:** a failed run throws `WorkflowFailedException` with the reason a server gives (`"IllegalStateException: boom"` for an exception the code threw).
- **Tier 2, the real path:** `DurableTestEnvironment.inMemoryServer()`, the same test API, as Temporal's test environment does it.
  - **What runs:** a Conductor server for native workflows inside the test's process, with the SDK's real workers, replay and in-memory parking talking to it over HTTP. Task objects run as polled workers. Continuations are offered, leased, fenced and batched as on a server.
  - **Clock:** while a test waits on `result()`, the server's clock jumps over idle time, so a month-long sleep takes milliseconds.
  - **What it catches:** what tier 1 cannot, such as replay divergence, lanes and joins across continuations, parking, and how task input reaches a worker. Running the examples' suites this way found that a `null` argument failed its task on a worker.
  - **Cost:** about 50 ms per test.
  - **A whole suite:** `CONDUCTOR_TEST_ENGINE=server` runs a suite written for tier 1 this way.
  - **Differences from tier 1:**
    - signals and updates go to the running execution;
    - `ranTasks()` lists the server's tasks: forks first, loop passes as `ref__n`, and a `throw` task where the code threw; `now`, `random` and `once` are not tasks there.
  - **Chaos in a unit test:** `.hosts(3)` runs the workflows on three hosts. `env.host(i)` kills one, starts it again, cuts it off or heals it, and `env.chaos(seed)` does that at random while executions run. Example 18 shows it.
  - **Failover:** `ParkedFailoverTest` uses it to check that:
    - an execution held in memory is handed over within the 5 s pin timeout when its worker goes quiet;
    - a zombie worker's late completion is refused, and a returning worker replays rather than continuing its stale copy.
- **What to assert:** the graph, with `run.ran("forkx")`, `run.tasks("sub_flow_1")` and `run.inputOf("charge")`. A failed run can be inspected too. `run.query(...)` reads a `@Query`, and `run.describe()` says what ran (on the server, with inputs and outputs). In tier 1:
  - a `switchOn` counts as ran under its name (`run.ran("route")`), and the taken body simply runs (`DirectEngine.switchOn`);
  - a plain `if` or `switch` is code, not a step.
- **The definition, with no server:** `Conductor.definitions(Fulfilment.class)` returns the JSON that would be registered. `DiscoveryTest` checks the task names, the fork branches, the switch cases, `inputParameters` and the handler inventory.
- **Replay tests:** `DurableReplay.assertCompatible(cls, recordedExecution)` re-runs current code against an execution exported with `conductor workflow export <id>`, and fails where replay would hold the execution; the changes replay does not detect pass it (the rule 7 table in [determinism.md](determinism.md#7-change-code-with-executions-in-flight-carefully)).
- **Under faults, on a real server:** `harness/workflow-chaos.sh` runs every branches and conformance case on several worker processes while workers are killed, paused and cut off. Each must end exactly as without faults: same result, same drawing, a replay that matches. Any workflow can be added as a `durability.ChaosSuite` named in `CHAOS_SUITES`, as example 18's `TripBookingChaos` is.
- **Examples:** 16 (local workers), 17 (remote workers mocked with Mockito) and 18 (chaos) in `native-examples` show each kind of test.
- **Task classes:** they're plain classes; test them with nothing.
- **Closing:** an environment holds threads, and in tier 2 (or with `CONDUCTOR_TEST_ENGINE=server`)
  a server and a client. Close it: `try (DurableTestEnvironment env = DurableTestEnvironment.inMemory()...)`
  in the test, or, for one kept in a field, `env.close()` in an `@AfterEach`.

### Deploying

- Continuations are fully distributed: any machine polling the shared queue of the code type can
  run any of them. Task domains do not apply to workflow code: a start's `taskToDomain`, `*`
  included, routes its tasks only. A new `@Workflow(version)` has its own code type and queue.
- A host keeps the executions it is running in memory and the server sends their continuations
  back to it first ("Code kept in memory", below). Nothing has to be configured, and nothing
  depends on it: a host that stops, restarts or is replaced by a deploy drops what it held, and
  each of those executions is replayed once by whichever host takes its next continuation, at
  most `conductor.app.nativeWorkflow.pinTimeout` (5 s) later. Every start makes a new queue for
  the host, `pin-<workerId>-<random>:<codeType>`, polled only while the host holds executions of
  that workflow; the queues and poll records of hosts that are gone stay behind, empty.
- Definitions in GitOps: `start()` registers definitions from the annotations by default;
  `conductor.register(OrderService.class, …)` registers them without starting workers, for a
  deploy step, and the static `Conductor.definitions(OrderService.class)` returns the same JSON
  for review or to diff in a change.
- What gets registered is a real definition, not an empty one. `Registration.skeleton` calls
  `Replayer.discover`, which reads the compiled workflow method (`CodeReader`, on ASM) and runs
  nothing. Every call becomes a definition entry under the plain reference name an execution would
  allocate: `switchOn` switches with all their cases (`switchCaseValue: ""`), `async` blocks as FORK_JOIN +
  JOIN when the code joins them and as a fork with a non-waiting JOIN when it does not, a later
  `join` as a JOIN of its own (named `join`), `fanOut` as FORK_JOIN_DYNAMIC + JOIN, `repeatUntil` and a one-task `forEach` as DO_WHILE, `sleep` and
  `awaitCondition` as WAIT, child, HTTP, event, LLM, MCP and agent entries; no `metadata.preview`
  marks. Every SIMPLE entry gets an inline `taskDefinition` so registration validates without a
  registered task definition. The definition also carries `inputParameters` (the components of a
  single record parameter, or the parameter names) and, under `metadata.native`, the class and
  method it is generated from, the continuation timeout and whether it has handlers. When the code
  cannot be read the graph is empty and registration logs why. It shows every call the code can make, not one path: the calls in
  every arm of an `if` or `switch`, in a loop body once, and in a catch block after its try, in
  place, with no SWITCH or DO_WHILE around them, since plain Java is code. A `doWhile`, or a
  `forEach` whose body is code, is a DO_WHILE entry named by the code holding its body; entries
  inside it carry `metadata.loops` (outermost first), as an execution's do. Every entry has `inputParameters`, and an INLINE entry its `evaluatorType` and `expression`, as
  a hand-written definition's would.
- Schemas: registration reads, by reflection, the JSON Schema of each `@WorkerTask`'s input (one
  property per parameter, named as calls name it) and output (an object's properties, any other
  value as `result`), and of the `@Workflow` method's input and output, shaped as the SDK sends the
  data (`JsonSchemas`). They are registered by name in the schema registry (`<task>_input`,
  `<task>_output`, `<workflow>_input`, `<workflow>_output`), versioned by content: a schema
  identical to a registered version reuses it, any other is the next version, so re-registering
  the same code changes nothing and builds running side by side keep theirs. Task and workflow
  definitions reference them with `enforceSchema: false`: they document the data, and the code
  decides what it accepts. A server without a schema registry is skipped with a warning.
  Reading follows lambdas and methods of the workflow's own package. Inputs are not read beyond
  constant reference names, case keys, an HTTP method and URI and an event sink; a task name
  computed at run time shows as `task`; a call through an interface or into another package is not
  followed.
- Migration: `conductor workflow convert --java <name>` generates a `@Workflow` method from an
  existing JSON definition. Existing workers and JSON sub-workflows keep working, since task names
  are task names and `child("legacy_flow", 2, input, Out.class)` calls any registered definition.

### Errors a developer will actually hit

Two kinds of exception, on the two sides of a workflow:

- **In workflow code**, a call that fails throws `TaskFailure`, which has the task's reference name,
  status and reason. Catch it around the call to handle the failure, the way a `catch` handles any
  Java exception; uncaught, it fails the workflow.
- **In client code**, `result()` (and a `workflowStub` call) throws `WorkflowFailedException` when
  the execution ended without completing, with its id, status and reason, and
  `WorkflowTimeoutException` when it is still running at the limit given; the execution keeps
  running.

| Situation | What happens |
|---|---|
| Parameter names missing (no `-parameters`) | registration fails with the flag to add, or `@InputParam("name")` |
| A `@Variable` field is not serializable | registration fails naming the field |
| Method reference to an overloaded task method | compile error (ambiguous reference) |
| A `@Workflow` method that is not public | registration fails: `Incident.on is annotated @Workflow but is not public: make it public` |
| `@Workflow("a")` with `name = "b"` | registration fails: the method names its workflow twice |
| A workflow call (`http`, `sleep`, `child`, ...) in a `@WorkerTask` method or other code no workflow runs | `IllegalStateException` naming the call and where it was made; in a `@WorkerTask` method, that a worker task runs as ordinary Java |
| A class made by a factory has `@WorkerTask` methods of its own | registration fails: move them to a task class its constructor takes |
| No worker in this process for a referenced task | warning at start: tasks will wait for another worker |
| `once()` lambda throws | the exception is raised in the code at once, without retries; uncaught, the workflow fails with it |
| A task fails and nothing catches `TaskFailure` | the workflow fails with that reason; the task shows FAILED, the failure is one continuation later than a JSON workflow's |
| A task fails inside an `async` lane and the lane does not catch it | `join(...)` and `get()` raise it in the caller |
| An `async` block makes no server call | allowed; it is plain Java and never appears in the graph |
| The code has other calls than the definition the execution started with | the execution is held with a message naming the first difference and both source lines, and continues when the build it started on is running |
| Replay diverges | the execution is held with a message naming the call and its source line, and retried with backoff until a compatible build runs it |
| `switchOn` value matches no case and there is no `otherwise` | the SWITCH is drawn with every case, then `WorkflowFailedException` at the call: the workflow fails with `switch <name> has no case for <value>` |
| A task is called before `async` lanes are joined | both run; the code goes on and the lanes run on their own |
| The method returns with lanes never joined | they still run: the execution stays `RUNNING` until they finish |
| A lane nothing joins fails | the execution is not failed; the failure shows on the lane's task |
| A `switchOn` case key is declared twice | `IllegalArgumentException` at the call (`case <key> of <name> is declared twice`) |
| The code now computes a different `switchOn` value than the recorded execution took | the recorded case runs and a warning names both; a divergence only when the code no longer declares the recorded case and has no `otherwise` |
| Two workers hold the same continuation | only one holds the lease; the other's completion is refused (409) and that worker stops |
| The code catches `Throwable` or `Error` around a call | the execution runs as if it caught `Exception`; a lane that keeps calling after the worker has dropped its copy of the execution is parked for good, and a warning names the workflow, the lane and the line (rule 10) |

## How an execution runs

**Lanes and continuation markers.** The `@Workflow` method is a lane. Each `async` block is
another lane. A lane pauses when it needs a result from the server, and the pause is not a task:
the last entry the lane scheduled, the task it waits on, carries `metadata.continuation = n` (its
lane is the entry's `metadata.lane`), and the server gives that task a continuation marker, which
holds the continuation's progress while the entry keeps saying which one it is. Everything the lane
scheduled since its last pause is sent as the completion of its previous continuation, and the
server appends it right after the task that lane last paused on: at the top level, inside a fork
branch, or inside a switch case. An execution holds exactly the tasks the code called. Lanes never
wait for each other except at `join` and `Future.get()`.

**Switches.** `switchOn` emits the SWITCH entry with every declared case (`Replayer.Lane.switchOn`)
and then runs the taken case's body inline, with the lane's output redirected into that case's
list: the body's calls are placed inside the case in the same fragment, and when the body pauses,
the lane's marker is on a task inside the case, so the next continuation's fragment is inserted
there too. Nesting is automatic; a `switchOn` inside a case does the same one level down. When a
continuation resumes inside a case and the body then returns, the lane remembers the switch
(`anchorAfter`) and the next entry it emits carries `metadata.after = <switch ref>`, so the server
inserts it after the switch rather than after the task the code paused on inside the case. An
anchor the server cannot find is a rejected fragment, and the workflow fails. A body that makes no
call is an empty branch and the code continues inline, with no anchor needed.

**Untaken cases are previewed.** When the switch is first emitted, every case the value did not
take (and the `otherwise` body, when a declared case was taken) is read from its compiled code
(`Replayer.previewOf`, `CodeReader`); nothing runs, so the live run cannot be touched and no value
can stop the reading. Case bodies are serializable lambdas, so the runtime lambda names its compiled
method. Each call becomes an entry with `metadata.preview: true` and a reference name
`<base>_if_<caseKey>` (nested previews compose the keys, `shipA_if_c_x`; `_2`, `_3` on a clash; the
names are reserved so later real calls never reuse them). `once`, `now` and `random` are not steps;
`async` bodies become the branches of one `fork_if_<key>` FORK_JOIN with its `_join`, marked as not
waiting when the code does not join them, and a later `join` or `get` a JOIN of its own; `fanOut` becomes
a FORK_JOIN_DYNAMIC + JOIN; `repeatUntil` and `forEach` become a DO_WHILE with `loopCondition: "false"`;
a nested `switchOn` becomes a SWITCH with `switchCaseValue: ""` and every case previewed; `awaitCondition`
a WAIT. A case that cannot be read is drawn empty and the run goes on. Preview
entries are never scheduled, since the switch takes another case; the server validates them like
any fragment entry (unique references, known types, lane). In the kitchensink's odd run, case
`"0"` shows `task_4_if_0`, then the dynamic fork `fanout1_if_0` and its join.

**Plain Java is code.** A plain `if`, `switch`, `for`, `while`, `break` or `continue` emits
nothing: replay runs it again, and the calls it makes are entries like any other, in the order the
code makes them, at the level of the lane that makes them. Nothing about it is read from the
compiled code at run time, so the way javac lays a method out never changes what an execution
shows. A replay that takes another way reaches another call than the recorded one, which is a
divergence like any other. The durable operators are the explicit calls: `switchOn` (a SWITCH),
`doWhile` and a code-bodied `forEach` (loops of the code, drawn as a DO_WHILE), `forEach` with one
task and `repeatUntil` (a DO_WHILE the server runs), `async`/`join` (FORK_JOIN + JOIN) and `fanOut`.
`check_drawing.py` in the conductor repo's `specs/native-workflows/spec` checks this on generated
programs: the run is exactly the program's calls, in order, with no SWITCH, DO_WHILE, preview or
loop tag, and it replays.

**How a continuation reaches a worker.** When the task a lane paused on finishes and the decider
has evaluated it, its continuation can run, and the server pushes a message to the continuation queue, the workflow's code
type (`<workflow>.v<version>.code`). By default that is one shared queue and any worker can run
any continuation; task domains do not apply to workflow code. The SDK holds no per-execution
lock: the server's one-continuation-per-execution slot (the one leased marker) is what
serializes an execution. A decide offers the marker (`leased`, at its `retryCount`): the handler
lane while messages are queued, else the first continuation until it applied, else the one whose
task ended first. Workers poll with the ordinary
batch task poll, which hands back the finished task itself. The worker reads which continuation
it is from the task's `workflowTask.metadata` (`lane`, `continuation`) and completes with the ordinary
task update (`update-v2`), echoing that number as `n` and the marker's `retryCount` (`Workers`); a completion from
an earlier attempt, or one for an offer that already applied, is refused with 409. `retryCount` is
0 on the first offer and goes up each time an attempt ends without applying. The first continuation
(`<workflowId>|main`) and each handler run (`<workflowId>|handlers`) have no task, so the poll
builds one from the execution's `nativeState`, with the claimed messages for a handler run, and
gives it an entry whose `metadata` names the continuation (`main` #1, or `handlers` and the run
number), so the SDK reads lane and number the same way for every continuation. The first
continuation is always `main` #1 (`Execution.bootstrap()`); the handler marker's `n` is its run
number. A marker stores only `leased`, `retryCount`, and once applied `endTime`, `done`,
`recorded` and `resumedWith`; applied means `endTime` is set (`Execution.Marker.applied()`).

**A continuation is a replay, unless the code is still in memory.** The recording on the server
is all a worker needs: for a continuation it creates a
fresh instance of the class, fetches the execution with its tasks, replays every applied
continuation in the order the server applied them (`Execution.segments()`: the applied markers, the first continuation's included, by `endTime`, which the server keeps increasing within a run; `@Variable` fields
restored to each one's `resumedWith`), then runs the active continuation against the current
variables. Each call is matched by lane, task name and ordinal; a recorded result is returned, a
missing one is scheduled. Handler runs are not replayed; their effect is in the variables. This is
a replay engine, a small one: its input is the markers and the task list, not a generic event
history. The same mechanism powers `DurableReplay`.

**Code kept in memory.** Replaying every continuation costs more the longer an execution gets: the
k-th continuation fetches and replays the k-1 before it, so an execution of n tasks fetches and
replays in the order of n² task records over its life. So after a continuation the worker does not
tear the lanes down. They stay parked where they paused, on their virtual threads
(`ParkedExecutions`; `Replayer.begin`, `proceed`, `close`), and the next continuation wakes its
lane with the result of the task it waited for. Nothing is run again and nothing is fetched: the
poll hands out the awaited task, and with it the workflow's variables and the execution's stamp
(`TaskContinuation.variables`, `stamp`). A lane that waited on a loop the server ran
(`repeatUntil`, `forEach`) reads the loop's tasks, so that one continuation fetches the execution;
it still replays nothing.

This only pays if the next continuation reaches the process that holds the code, so the execution
is pinned to it. The workers name a task domain of their own on every start
(`pin-<workerId>-<random>`). Each completion that leaves lanes parked carries
`pin: {domain, stamp}`; the server records both on the execution and offers the next continuation
to that domain's queue first, with the shared queue as a fallback once the pin timeout has passed
(5 s). The stamp is how the worker knows its copy is current: it continues from memory only when
the server hands back the stamp it sent last, which means that its completion was the last to
apply and nothing has changed what the code did since. In every other case it closes what it held
and replays: another host continued the execution, a completion was refused or deferred, or the
execution was retried, rerun or restarted (the server clears the stamp). **A retry and a rerun
therefore always replay**; what is kept in memory is never what decides where an execution is.

The copy is dropped after `parkTimeout` without a continuation (an hour by default), when a
workflow has more than `maxParked` executions held (1000; the ones idle longest go), and when the
workers close. Dropping one ends its lanes as the end of a continuation always did, by unwinding
their threads, so a `finally` block in workflow code runs then. Dev mode keeps nothing: every
continuation replays, which shows code that is not deterministic while it is being written.
Handler runs are not continued from memory; they fetch the execution as before.

Measured against a server built from the conductor branch (`localhost`, SQLite): a workflow of
203 tasks ran its method from the first line once with the code kept, and 205 times with
`parkTimeout=0`. With the host that held an execution killed mid-run, a second host continued it
after 5.3 s in each of four runs, replaying once.

**Failures.** A task the code waits on is first retried like any Conductor task: worker tasks
three times, 60 seconds apart, by default (`@WorkerTask(retryCount, retryDelaySeconds)`),
HTTP and LLM steps with the same policy (`http(ref).retries(count, delay)`). A worker that throws
`NonRetryableException` is not retried. When retries are exhausted the task is FAILED in the UI
and, because it is emitted as `optional`, the server schedules the lane's next continuation
instead of failing the workflow. The SDK throws `TaskFailure` at the call. Caught, the code
decides; uncaught, the lane ends with the error: the main lane fails the workflow with that
reason, and an `async` lane raises it in whoever calls `get()`. Fire-and-forget steps, events and
started workflows, never throw; their failures are visible in the UI. Timeouts take the same path:
a human task that nobody answers returns an empty result, and the task shows TIMED_OUT.

**Divergence policy.** Divergence is strict. A replay that reaches a call, fork, loop, wait,
switch or recorded value the recording does not have raises `NonDeterminismException`, with a
message naming the call and its source line, and the server holds the execution, retrying with
backoff, until a compatible build runs it.

The two constructs the code hands to the SDK as lambdas follow the recording instead, since the SDK
chooses what runs. A `switchOn` that is already recorded runs the case of its recorded
`switchCaseValue`, whatever value the code computes on the replay; only a recorded case the code no
longer declares, with no `otherwise`, is a divergence. A `doWhile` records the outcome of its
condition for each pass (`<name>_again`, `<name>_again_2`, ... among the continuation's recorded
values) and a replay makes the recorded number of passes. In both the code still computes its
value (the condition may call tasks, and a replay must reach every recorded call), and a value that
differs from the recording is logged as a warning naming the switch or loop. An execution recorded
before passes were recorded has none, and its loops replay by their conditions. Plain Java `if`,
`switch`, `for` and `while` cannot be steered this way and stay strict.

**Variables.** `@Variable` fields are written to `workflow.variables` by every continuation's
completion, together with the values the continuation started from (`resumedWith`); the server
applies only what changed and defers a completion whose base another completion has moved. A
replay restores the fields to each continuation's `resumedWith`, so handler writes are seen at the
same points as the first time.

## Rules for workflow code

[determinism.md](determinism.md) explains these with examples: how a replay works, what is recorded,
what a retry and a rerun do, and how to write a workflow that always takes the same path.

1. Anything non-deterministic or with a side effect that is not a task goes through `once()`,
   `now()` or `random()`. `once()` is at-least-once on worker loss, like any task. The host reads
   the compiled workflow code at `start()` and logs a warning for every place it can reach, through
   lambdas and helpers in the workflow's package, that asks the JVM itself for a random value or
   the time (`Math.random()`, an unseeded `new Random()`, `ThreadLocalRandom`, `SecureRandom`,
   `UUID.randomUUID()`, `System.currentTimeMillis()`, `System.nanoTime()`, `Instant.now()` and the
   other `java.time` `now()`s without a `Clock`, `new Date()`, `Calendar.getInstance()`), with its
   line and what to use instead. With `conductor.workflow.<name>.strictDeterminism=true` (or
   `conductor.workflow.all.strictDeterminism`) such a workflow is refused: `start()` throws
   `NonDeterminismException` listing every place, before anything is registered or polled. The
   lambda given to `once()`, task methods and handlers are not checked, and a helper in another
   package is not followed.
2. Calls are matched by task name and ordinal within their lane on a re-run; inputs are not
   compared. Adding a log line, or changing calls in code that running executions have not reached
   yet, is safe. Most changes to calls before the point they have reached hold them, but some are
   not detected and give a call the result recorded for another: two calls of the same task
   swapped, a call's input changed, and some calls added or removed. The table in
   [determinism.md](determinism.md#7-change-code-with-executions-in-flight-carefully) lists each change and
   what it does.
3. Blocking I/O belongs in tasks, which are retried, or in `once()` when it is small and safe to fail. Both are recorded and
   visible.
4. Wait with `sleep(Duration)`, never `Thread.sleep`: plain code runs again on every replay, so a
   `Thread.sleep` is repeated each time the code continues and holds a worker thread. The host
   reads the compiled workflow code at `start()` and logs a warning naming the workflow and the line
   of every `Thread.sleep` it can reach, through lambdas and helpers.
5. Plain code in a `finally` block also runs each time the lane pauses, as the lane is torn down.
   Keep side effects out of it. An untaken case or arm is only read from the compiled code, so
   nothing in it runs.
6. Tasks run at least once, as Conductor tasks do: a task whose worker is lost runs again on
   another. Make side effects idempotent, for example by passing the task a key that the system
   it calls uses to recognise a repeat.
7. Loops in workflow code are capped. Each task call and wait in a plain Java loop, a `doWhile` or
   a code-bodied `forEach` adds entries to the execution's definition, and the server caps them at
   `conductor.app.nativeWorkflow.maxDefinitionTasks` (the server's default was 5000 when this was
   written). A continuation that would pass the cap fails the execution, and a retry cannot
   recover it. The passes of `repeatUntil` and a one-task `forEach` run on the server and do not count.
8. A server-side loop reads its input once. `repeatUntil` and a one-task `forEach` take their input when the
   call is made: `@Signal` and `@Update` handlers and `@Variable` changes do not reach the loop,
   and a `@Query` sees the values from when it started. A loop that must react to messages is a
   plain Java loop or a `doWhile`, under the cap of rule 7.
9. Lanes must not share mutable state. Lanes that add to one list leave it in a different order in
   memory, on the server and after a replay. Return each lane's result through its `Future`, `join`
   or `fanOut`, and combine the results after the `join`.
10. Catch `Exception` around a call, never `Throwable` or `Error`. A failed task is a `TaskFailure`,
   an `Exception`. When the worker drops its copy of a paused execution (rule 5) it unwinds each
   lane with an `Error` thrown into the call the lane waits in, and from then on every call the
   lane makes throws the error again, as does a call whose own lambda (a condition, the body of a
   case) caught it and returned. Code that lets it pass ends there. Code that catches it cannot
   change the execution: what the continuation sent was built before the lanes were unwound,
   the conditions of waits were read before, and an unwound lane completes nothing. What a `catch`
   or `finally` block does outside Conductor, it does every time the copy is dropped. A lane that
   keeps calling, as a retry on any `Throwable` does, is parked for good after 10,000 calls, with a
   warning that names the workflow, the lane and the line. A parked lane uses no processor and
   holds its memory until the worker stops, so such code leaks a lane each time its copy is
   dropped. Code that catches the error and then waits on something of its own keeps its lane
   until that ends: dropping the copy waits two seconds for the lanes, all of them together, and
   logs the ones that have not ended.

**Method references and lambdas.** Where a call names a method (`child`, `startWorkflow`, the
client's `start`, `execute`, `newExecution`, `search` and `attach`, an LLM `Tool.of`, the test
environment's `start`, a handler for `signal`, `update` and `query`, a `repeatUntil` condition), it
takes a method reference or a lambda that does only what the reference would, such as
`(Orders o, Order order) -> o.process(order)` or `status -> status.done()`: the SDK reads the
lambda's compiled body and finds the method. Each takes a method that returns nothing as well as
one that returns a value.

## The diagram

The live execution shows the path taken, with status, inputs, outputs and source line per task.
There is nothing to fold: the execution holds exactly the tasks the code called, and a task the
code paused on shows its continuation (lane, number, state, applied time) in its panel.

**Drawn from what ran, with the standard diagram.** The execution's own definition, the tasks
the run appended in the order the code called them, is what the page draws. A plain `if`, `switch`
or loop has no task, so the diagram shows the calls it made in a line. A loop of the code
(`doWhile`, a `forEach` whose body is code) has no task on the server either: each task it made
says so in `metadata.loops` and its pass in `metadata.passes`. So when the execution is fetched,
the page puts each run of the loop in a DO_WHILE: one run per pass of the loop around it when
loops nest, the first named after the loop and the next ones `name_2`, `name_3`, …. It gives each
task the run as its `parentTaskReferenceName` and its pass as its iteration, and adds a DO_WHILE
task per run whose iterations are the passes (one per item for a `forEach`, from
`metadata.loopItems`). A DO_WHILE whose tasks name it as their parent draws, in the iteration
selected, only the tasks that ran in it: a pass that took the `if` shows its call, the pass after
it shows its own, and a nested loop shows the run of the outer pass selected. The server sets no
parent on these tasks: an LLM task's parent decides which earlier tasks become its conversation
history. From there nothing in the page asks whether the workflow is native: the diagram,
statuses and iterations are those of any workflow.

A `switchOn` shows as a SWITCH node with every declared case as a branch, the default included,
and the taken case marked from the task's `selectedCase`; the calls its body made sit inside that
branch, and the other branches show their preview entries (`<task>_if_<key>`) without a status,
as the untaken branches of a JSON switch do (`ui-next`'s switch mapper, unchanged).

**Reading a definition against an execution.** The definition page shows the discovered graph:
everything the code can call, every `switchOn` with all its cases, every fork, every durable loop, with the
reference names an execution would use (`pick`, `fork`, `fork_join`, `sleep`, `region`, `ship`,
`ship_2` for `DiscoveryTest`'s fulfilment workflow). An execution shows what the code did: the
server empties the discovered tasks from the execution's own copy of the definition at start
(`NativeContinuationService.initialize`), and that copy grows one fragment per continuation, so it
holds exactly the tasks the code called plus the previews of the switch cases it did not take.
A hello world registered as `[greet, shout]` runs with exactly two tasks; the kitchensink
registers 37 top-level entries and an odd-path execution grows a 45-entry copy. Every entry still
records its source line (`metadata.site`, via `StackWalker` skipping SDK frames), so both views
link to the code.

## Mapping to the JSON kitchensink

| JSON task | Type | In `KitchenSinkWorkflow.kitchenSink` |
|---|---|---|
| `task_1` | SIMPLE | `tasks.task1(...)` |
| `event_0` | EVENT | `event("event_0").to("conductor").send(stats)` |
| `task_2` | DYNAMIC | `task(input.task2Name()).ref("task_2")...as(OddEven.class)` |
| `oddEvenDecision` | DECISION | `switch (oddEven.oddEven()) { case "0" -> {...} case "1" -> {...} default -> throw new WorkflowFailedException(...); }`, a plain Java switch drawn as the SWITCH `switch_oddEven` (`native-code` on `switchCaseValue`) with cases `"0"` and `"1"`; the taken case holds the calls below. The JSON's reference name would need `switchOn("oddEvenDecision", ...)` |
| `task_4`, `fanout1`, `join1` | SIMPLE, FORK_JOIN_DYNAMIC, JOIN | `tasks.task4(...)`, `fanOut("fanout1", ...)`, inside case `"0"`; on the odd path the case shows the preview `task_4_if_0` |
| `forkx`, `task_10`, `wf3`, `task_11`, `wf4`, `join2` | FORK_JOIN, SIMPLE, SUB_WORKFLOW, JOIN | two `async` blocks and `join(wf3, wf4)`, inside case `"1"`; each branch is `task → child` as in the JSON; fork and join refs derive as `fork`, `fork_join`, child refs as `sub_flow_1`, `sub_flow_1_2` |
| `get_es_1` | HTTP | `http("get_es_1").get(...).asJson()` |
| `task_30` | SIMPLE | `tasks.task30(...)` |
| `outputParameters` | | the returned record |

## Server and CLI changes

Phase A runs the kitchensink with no server change: an outer DO_WHILE with a step task and an
inline SUB_WORKFLOW per fragment, the pattern the harness SDK proved. Branch independence and the
flat graph need Phase B:

1. Continuation markers: `continuation` on the task the code paused on (copied from the entry's
   `metadata.continuation`), and `nativeState` on the execution for the first continuation and
   the handler lane. The ordinary batch poll of the code type leases a marker and hands back the
   task; the ordinary `update-v2` completes it with a fragment the server appends immediately
   after that task, including inside a FORK_JOIN branch or a SWITCH case, or after the entry the
   fragment's first element names in `metadata.after` (code that left a `switchOn` case).
2. JOIN with live targets: a fork branch ends when its last task is terminal and its marker, if
   any, is applied and ended the lane.
3. Lease fencing: the server accepts a completion only for the current offer (`n` and `retryCount`).
4. Recorded values: `once`, `now` and `random` ride in the completion's `recorded` map and are
   stored on the marker; no task.
5. The definition view: planned as an observed graph merged from executions by call site; built
   instead as the graph the SDK discovers from the code at registration (above), with the server
   clearing it from each execution's copy (`NativeContinuationService.initialize`).
6. (Removed: a per-execution time scale for WAIT.)
7. Standing items: early-signal buffering in the per-workflow message queue,
   idempotency key on the public start endpoint, hide-by-metadata and source links in the diagram.

SDK: `retryCount`, `retryDelay` and `responseTimeout` attributes on `@WorkerTask`, so the task
definition comes from the annotation.

CLI: `conductor init java`, `conductor workflow debug <id>`, `conductor workflow export <id>`,
`conductor workflow convert --java <name>`.

Latency (push transport) and very large loops (incremental decide) are deferred to their own rounds.

## Open questions for review

1. **Compile-time dependency on task classes.** Calling by method reference means the workflow
   module depends on the task class, which may carry heavy dependencies. Teams can put task
   classes in a thin module, or call by name. Worth a stated convention.
2. **In-memory test fidelity.** Tier 1 simulates server steps rather than running the server. If
   the embedded server can boot in a second or two, it could be the only tier.
3. **`fanOut` stages.** Resolved: `fanOut` runs one lane per item (a FORK_JOIN generated at run
   time), so items progress independently; there are no stages and no hidden tasks.
4. **`once()` visibility versus cost.** Resolved: a recorded value costs nothing beyond its bytes
   on the continuation marker; it is visible in the task panel of the task the code paused on.

## Durability

The guarantees and how each was verified are in the server repository's
`proposals/native-workflows/DURABILITY.md`; how they compare with other durable execution engines
is in `proposals/native-workflows/COMPARISON.md`. `harness/chaos.sh` runs the
kitchensink while killing and restarting the worker and the server; every check must still pass.

## Running the kitchensink

```bash
export CONDUCTOR_SERVER_URL=http://localhost:8099/api   # a server built from the conductor branch
./gradlew :harness:kitchensink    # odd path, even path and charge-failure path, with checks
./gradlew :harness:test           # in-memory tests and the replay test against a recorded execution
```

`operator.OperatorServerTest` in the same module (`./gradlew :harness:serverTest`) exercises retry, rerun from a task and restart on a
native execution.
