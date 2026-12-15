# Compiled workflows (Beta)

> **Beta.** Compiled workflows are new. What you can write in one, and the definition it is turned
> into, may change between releases. Keep a workflow native if you cannot afford that yet, and please
> report anything this page gets wrong.

`@Workflow(compiled = true)` turns a workflow method into a regular Conductor workflow definition
that the server runs on its own. No workflow code runs on your hosts while it executes. Only the
tasks do.

**The rule.** A compiled workflow calls tasks, decides between them, and passes values along.
Everything else belongs in a task.

**The promise.** A compiled workflow ends as the same code ends as a native workflow: the same tasks
with the same inputs, the same result, the same failure. A method that breaks the rule is refused
when the host starts, with the line and the reason. It is never run differently from what it says.
There are [three differences](#differences-from-a-native-run), all listed below.

**The specification.** [The compiled workflow language](compiled-workflows-spec.md) defines the
language in no programming language: the rules that make a workflow deterministic, and what a
program means. [Its Java binding](compiled-workflows-java.md) lists, entry by entry, the Java that
is read as each construct, by the construct's id in the specification. The compiler reads both: it
accepts only what a rule of the binding lists, and a rule is in force only for constructs the
specification has. Code it does not list is refused, not guessed at. This page is the guide; the
specification is exact.

**Audience and prerequisites.** Java developers who write native workflows (a `@Workflow` method
hosted with `Conductor.of(client).workflows(...)`); see the
[native workflow examples](../native-examples/README.md). You need Java 21+, a Conductor server, and
`org.conductoross:conductor-client:<VERSION>` from
[Maven Central](https://search.maven.org/search?q=g:org.conductoross).

**OSS and Orkes.** A compiled definition uses only standard system tasks (`SWITCH` and `INLINE` with
`graaljs`, `FORK_JOIN`, `FORK_JOIN_DYNAMIC`, `JOIN`, `DO_WHILE`, `SUB_WORKFLOW`, `DYNAMIC`, `HTTP`,
`START_WORKFLOW`, `WAIT`, `SET_VARIABLE`, `JSON_JQ_TRANSFORM`, `TERMINATE`, and `LLM_CHAT_COMPLETE` for
`llm`) and your own workers. This repository tests it against Conductor OSS.

## Try it

[Loan decision](../native-examples/src/main/java/examples/deterministic/LoanDecision.java) is a
complete compiled workflow with its workers and a `main`. With a server on `localhost:8080`:

```shell
CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:loanDecision
```

Expected result: the steps the method was compiled into, then one line per application.

```text
compiled into: [check_input (SWITCH), credit_report (SIMPLE), check_credit_report (SWITCH), if_bankrupt (SWITCH), ...]
ana: Decision[outcome=approved, reason=score 780, 1000 a month, reference=letter-ana-approved]  (<workflow id>)
bo: Decision[outcome=approved, reason=score 680, 1000 a month, reference=letter-bo-approved]  (<workflow id>)
cy: Decision[outcome=declined, reason=a bankruptcy is on file, reference=letter-cy-declined]  (<workflow id>)
dee: Decision[outcome=declined, reason=score 600, 5000 a month, reference=letter-dee-declined]  (<workflow id>)
```

The workflow method, in full:

```java
@Workflow(name = "loan_decision", version = 1, compiled = true)
public Decision decide(Application application) {
    CreditReport credit = tasks.creditReport(application.applicant());
    if (credit.bankrupt()) {
        return new Decision("declined", "a bankruptcy is on file",
                tasks.notifyApplicant(application.applicant(), "declined"));
    }
    int monthly = application.amount() / application.months();
    boolean affordable = monthly * 3 <= application.income();
    String outcome;
    if (credit.score() >= 720 && affordable) {
        outcome = "approved";
    } else if (credit.score() >= 620 && affordable) {
        outcome = tasks.manualReview(application.applicant(), credit.score());
    } else {
        outcome = "declined";
    }
    String reference = tasks.notifyApplicant(application.applicant(), outcome);
    return new Decision(outcome, "score " + credit.score() + ", " + monthly + " a month", reference);
}
```

`Conductor.definitions(LoanDecision.class)` returns the definition without a server, and
`DurableTestEnvironment.inMemory()` runs the workflow in a unit test, as it does a native one.

Cleanup: the example registers the definition `loan_decision` (version 1) and the task definitions
of its workers on the server. Remove the workflow definition with
`curl -X DELETE http://localhost:8080/api/metadata/workflow/loan_decision/1` if you do not want to keep it.

## Examples: one per Conductor task

[Primitives](../native-examples/src/main/java/examples/deterministic/Primitives.java) has one small
compiled workflow for each Conductor task, with its workers, a `main` and a
[test](../native-examples/src/test/java/examples/deterministic/PrimitivesTest.java). Every snippet
in this section is one of its methods.

| The Java you write | The Conductor task it becomes |
|---|---|
| [`tasks.chargeCard(..)`](#a-task-call-simple) | `SIMPLE`, run by your worker |
| [`task("ship_by_" + mode)`](#a-task-named-at-run-time-dynamic) | `DYNAMIC` |
| [`http("ref").get(url).as(Type.class)`](#a-web-api-call-http) | `HTTP` |
| [`if` / `else`, `switchOn(value).when(..)`](#a-decision-switch) | `SWITCH` |
| [`async(..)` and `join(..)`](#branches-at-once-fork_join) | `FORK_JOIN` and `JOIN` |
| [`fanOut(items, item -> a task)`](#a-task-per-item-at-once-fork_join_dynamic) | `FORK_JOIN_DYNAMIC` and `JOIN` |
| [`forEach(items, tasks::aTask)`](#a-task-per-item-in-turn-do_while) | `DO_WHILE` |
| [`child(..)`, `startWorkflow(..)`](#another-workflow-sub_workflow) | `SUB_WORKFLOW`, `START_WORKFLOW` |
| [`sleep(duration)`](#a-timer-wait) | `WAIT` |
| [`return` in a branch, `throw`](#ending-early-terminate) | `TERMINATE` |
| text and arithmetic, such as `"paid: " + payment` | `INLINE` |

Run them all, with a server on `localhost:8080`. The stub is the web API the HTTP example calls:

```shell
python3 native-examples/stubs/ai_stub.py 8765 &
CONDUCTOR_SERVER_URL=http://localhost:8080/api ./gradlew :native-examples:primitives
```

Expected result: one line per workflow.

```text
SIMPLE             to ana: paid, thank you: PAY-ana-4250
DYNAMIC            o-1 leaves by truck
HTTP               ana's order 1042 ships as S-1 with dhl
SWITCH (if)        road:o-1
SWITCH (switchOn)  road:o-1
FORK_JOIN          Paid[payment=PAY-ana-4250, fraudScore=21]
FORK_JOIN_DYNAMIC  [mug reserved for o-1, tea reserved for o-1, pot reserved for o-1]
DO_WHILE           [packed mug, packed tea, packed pot]
SUB_WORKFLOW       o-1 paid as PAY-ana-4250, fraud score 21
WAIT               to ana: how was your order?
TERMINATE          PAY-ana-4250
TERMINATE (throw)  FAILED: IllegalArgumentException: order o-2 has no items
```

Cleanup: stop the stub with `kill %1`. The example registers eleven definitions named `primitive_...`
(version 1) and the task definitions of its workers.

The snippets use this input and these workers:

```java
public record Order(String id, String customer, String country, List<String> skus, int totalCents, boolean express) {}

public static class Tasks {
    @WorkerTask("charge_card")
    public String chargeCard(String customer, int cents) { ... }
    // send_email, fraud_score, book_courier, review_order, reserve_stock, pack_item, ship_by_air, ship_by_road
}
```

### A task call (`SIMPLE`)

A call to a task method is a task your worker runs. Its result is a value the next step reads.

```java
@Workflow(name = "primitive_worker_task", compiled = true)
public String workerTask(Order order) {
    String payment = tasks.chargeCard(order.customer(), order.totalCents());
    return tasks.sendEmail(order.customer(), "paid, thank you: " + payment);
}
```

### A task named at run time (`DYNAMIC`)

`task(name)` calls a task by its name. The name can be a value known only when the workflow runs:
the definition has one task, and the server reads which worker to give it to when it gets there.

```java
@Workflow(name = "primitive_dynamic_task", compiled = true)
public String dynamicTask(Order order) {
    String mode = order.express() ? "air" : "road";
    return task("ship_by_" + mode).input("orderId", order.id()).as(String.class);
}
```

### A web API call (`HTTP`)

The server makes the call and checks the answer against the record you name. No worker is involved.

```java
@Workflow(name = "primitive_http", compiled = true)
public String httpTask(String apiUrl, String orderId) {
    RemoteOrder order = http("get_order").get(apiUrl + "/orders/" + orderId)
            .retries(2, Duration.ofSeconds(1))
            .as(RemoteOrder.class);
    Shipment shipment = http("create_shipment").post(apiUrl + "/shipments")
            .body(Map.of("orderId", order.id(), "status", order.status()))
            .as(Shipment.class);
    return order.customer() + "'s order " + order.id() + " ships as " + shipment.shipmentId() + " with " + shipment.carrier();
}
```

### A decision (`SWITCH`)

An `if` is a decision the server makes. Each side holds the tasks written in it, and a variable set
on each side (`carrier`) is read from the side that ran.

```java
@Workflow(name = "primitive_if_else", compiled = true)
public String ifElse(Order order) {
    String carrier;
    if (order.express()) {
        carrier = "air";
    } else if (order.country().equals("PT")) {
        carrier = "road";
    } else {
        carrier = "sea";
    }
    if (order.totalCents() > 50_000) {
        String review = tasks.reviewOrder(order.id());
        return "held for " + review;
    }
    return tasks.bookCourier(carrier, order.id());
}
```

`switchOn` is one `SWITCH` with a case per value, under the name you give it:

```java
@Workflow(name = "primitive_switch", compiled = true)
public String switchCases(Order order) {
    return switchOn("by_country", order.country())
            .when("PT", () -> tasks.bookCourier("road", order.id()))
            .when("US", () -> tasks.bookCourier("air", order.id()))
            .otherwise(() -> tasks.bookCourier("sea", order.id()))
            .get();
}
```

### Branches at once (`FORK_JOIN`)

Each `async` is a branch, the branches run at the same time, and `join` waits for all of them.

```java
@Workflow(name = "primitive_fork_join", compiled = true)
public Paid forkJoin(Order order) {
    Future<String> payment = async(() -> tasks.chargeCard(order.customer(), order.totalCents()));
    Future<Integer> fraud = async(() -> tasks.fraudScore(order.customer()));
    join(payment, fraud);
    return new Paid(payment.resultNow(), fraud.resultNow());
}
```

Start the branches one after another, then `join` them all, with nothing in between. Read a branch
with `resultNow()` after the `join`. A branch can hold several steps, a decision, or a fork of its
own.

### A task per item, at once (`FORK_JOIN_DYNAMIC`)

`fanOut` runs one task per item of a list, all at the same time, however long the list is when the
workflow runs. The results come back in the order of the items. An empty list gives an empty list.

```java
@Workflow(name = "primitive_dynamic_fork", compiled = true)
public List<String> dynamicFork(Order order) {
    return fanOut("reserve_each", order.skus(), sku -> tasks.reserveStock(order.id(), sku));
}
```

The body is one call to a task of your workers. It passes the item as it is, with any other values
it needs (`order.id()` here), and returns the task's result. Anything more belongs in the task.

### A task per item, in turn (`DO_WHILE`)

`forEach` runs one task per item, one after another, in the order of the list.

```java
@Workflow(name = "primitive_loop", compiled = true)
public List<String> loop(Order order) {
    return forEach("pack_each", order.skus(), tasks::packItem);
}
```

`forEach` takes a method reference to a task whose only parameter is the item. A Java `for` or
`while` loop that calls a task is not compiled: write it as `forEach` (in turn) or `fanOut` (at
once).

### Another workflow (`SUB_WORKFLOW`)

`child` runs another workflow and waits for its result. `startWorkflow` starts one and does not
wait. The other workflow can be compiled or native.

```java
@Workflow(name = "primitive_sub_workflow", compiled = true)
public String subWorkflow(Order order) {
    Paid paid = child(Primitives::forkJoin, order);
    startWorkflow(Primitives::waitStep, order);
    return order.id() + " paid as " + paid.payment() + ", fraud score " + paid.fraudScore();
}
```

### A timer (`WAIT`)

The server holds the execution for the duration. Nothing runs on your hosts meanwhile.

```java
@Workflow(name = "primitive_wait", compiled = true)
public String waitStep(Order order) {
    tasks.sendEmail(order.customer(), "your order is on its way");
    sleep(Duration.ofSeconds(2)); // days, in a real workflow
    return tasks.sendEmail(order.customer(), "how was your order?");
}
```

### Ending early (`TERMINATE`)

A `return` inside a branch completes the workflow there. A `throw` fails it, with the exception and
its message as the reason.

```java
@Workflow(name = "primitive_terminate", compiled = true)
public String terminate(Order order) {
    if (order.skus().isEmpty()) {
        throw new IllegalArgumentException("order " + order.id() + " has no items");
    }
    if (order.totalCents() == 0) {
        return "nothing to charge";
    }
    return tasks.chargeCard(order.customer(), order.totalCents());
}
```

### Larger examples

| Example | What it shows |
|---|---|
| [Loan decision](../native-examples/src/main/java/examples/deterministic/LoanDecision.java) | decisions on a task's result, arithmetic, a division by zero that fails as Java does |
| [Ticket triage](../native-examples/src/main/java/examples/deterministic/TicketTriage.java) | a model routes a ticket, and a Java `switch` on its answer picks the team |
| [Invoice matching](../native-examples/src/main/java/examples/deterministic/InvoiceMatching.java) | code the server cannot run (a regex, `Integer.parseInt`) moved into a task |
| [Customer onboarding](../native-examples/src/main/java/examples/deterministic/CustomerOnboarding.java) | a compiled parent with a compiled child, a native child, and a workflow it starts and leaves |

## What you can write

This is the summary. [The Java binding](compiled-workflows-java.md) lists every
method, step and type by name, with the conditions each is admitted under.

- **Steps**: a task method (`tasks.charge(order)`), `task("name")`, `http`, `llm`, `child`,
  `startWorkflow`, `sleep`, `switchOn`, `async` with `join`, `fanOut`, `forEach`, `workflowId()`. A
  lambda or a method reference is allowed only as a case of `switchOn`, a branch of `async`, the body
  of `fanOut`, the task of `forEach`, and the workflow that `child` or `startWorkflow` names.
- **Decisions**: `if`/`else`, `switch` on an `int`, a `char`, a `String` or an enum, `?:`, `&&`, `||`,
  `!`.
- **Comparisons**: `==`, `!=`, `<`, `<=`, `>`, `>=` on `int`, `double` and `boolean`; `==` on enum
  constants and with `null`; `equals` on strings and enums; `Objects.equals` on strings, `int`s,
  `boolean`s, `char`s and enums.
- **Text**: `+` with strings, `int`s, `long`s, `boolean`s, `char`s and enums; `String.valueOf` of
  these; `isEmpty`, `length`, `startsWith`, `endsWith`, `contains`.
- **Numbers**: `int` arithmetic, with Java's results (it wraps at 32 bits, `/` and `%` by zero
  fail). `double` arithmetic inside a comparison (`price * 1.2 > limit`).
- **Values**: `new MyRecord(...)`, `List.of(...)`, `Map.of("key", value, ...)`; record accessors
  (`order.id()`); `list.get(0)` with the index written in the code, `list.size()`, `list.isEmpty()`;
  `map.get("key")` with the key written in the code; an enum's `name()` and `ordinal()`.
- **Ends**: `return` with a value, and `throw new IllegalStateException("...")`. The exceptions are
  `IllegalStateException`, `IllegalArgumentException`, `RuntimeException`,
  `UnsupportedOperationException` and the SDK's `WorkflowFailedException`, each with a message.
  `Objects.requireNonNull(value, "message")`.
- **Local variables**, assigned as often as you like. A loop whose turns are known when the host
  starts (`for (int i = 0; i < 3; i++)` with no task call in it) is unrolled.

**Types** for the workflow's input, task parameters and results: `String`, `int`, `long`, `double`,
`boolean`, `char` and their boxes, enums, plain records of these, and `List<T>` and `Map<String, T>`
of these. `Object` and `Map<String, Object>` may be passed along, not read. A plain record has no
logic in its constructor or accessors and no Jackson annotations (on it or on what it implements); a
plain enum has no `toString` of its own and no Jackson annotations.

## What is refused

The host does not start. Each refusal names the workflow, the line, and what to do instead:

```text
workflow ship_order cannot be compiled:
  Orders.ship:41: calls String.trim, which is not in the compiled workflow language (docs/compiled-workflows-java.md lists what a compiled workflow may contain: move it into a task, or keep this workflow native)
```

| Refused | Do this instead |
|---|---|
| Changing a value: `new ArrayList<>()`, `list.add`, `map.put`, setting a field, arrays, varargs other than `join(a, b)`, `StringBuilder` | Build it in one expression (`List.of`, `Map.of`, a record), or in a task |
| Calling other code: your own helper methods, `String.format`, `trim`, `toUpperCase`, regex, parsing, streams, `Math`, `Optional`, logging | Move it into a task |
| A `for` or `while` loop that calls a task | Use `forEach` (one after another) or `fanOut` (at once) |
| A step between `async` and `join`, a branch that `join` does not wait for, a branch read before `join` or passed on as a value | Start the branches, `join` them all, then read each with `resultNow()` |
| A `fanOut` body that does more than call one task of your workers with the item, or that reads a part of the item | Pass the item whole and do the rest in the task |
| A loop over run-time data that computes without a task, `try`/`catch`/`finally` | Not supported yet. Keep the workflow native |
| Signals, updates, queries, `@Variable`, `repeatUntil`, `doWhile`, `once`, `now()`, `random()`, `sleepUntil`, a workflow method that returns nothing | Not in the language yet. Keep the workflow native |
| The steps `human`, `mcp`, `agent`, `event`, `index` and `search`; `put` and `delete` of `http` | Not in the language yet. Call them from a task, or keep the workflow native |
| Reading the environment: a static field that is not a constant javac inlines, a field of the workflow object other than its task classes, the clock, random numbers, system properties | Pass the value in as input, or get it from a task |
| `long` or `float` arithmetic, casts between number types, a computed `double` that is passed on or put into text, a `double` in text, `==` on strings or boxed numbers, `instanceof` | Use `int`, use `equals`, or do it in a task |
| A list, a map or a record written into text (`"items " + list`) | Build the text in a task |
| A list or a map chosen by `?:`; a list or a map built from a value `?:` chose in the same expression | Assign the list in the arms of an `if`/`else`; give the chosen value a variable of its own first |
| A record with logic or Jackson annotations, an enum with its own `toString`, a class that is not a record, your own exception classes | Use a plain record or enum; throw a JDK exception |
| Anything else [the Java binding](compiled-workflows-java.md) does not list | Move it into a task, or keep the workflow native |

[Invoice matching](../native-examples/src/main/java/examples/deterministic/InvoiceMatching.java) shows
the usual fix: its regular expression and `Integer.parseInt` live in a task (`read_invoice`), and the
workflow is what is left.

## Differences from a native run

**1. A value from outside must be what its Java type says.** The workflow's input and each task's
result are checked on the server where they arrive. A native run decodes them with Jackson, which
converts some values (`"7"` to `7`, a missing `int` to `0`); a compiled run does not.

| Declared type | Admitted |
|---|---|
| `String` | text, or null |
| `int`, `long`, `short`, `byte` | a whole number in range. Null or missing only for the boxed type (`Integer`...) |
| `double`, `float` | a number, or the text `"NaN"`, `"Infinity"`, `"-Infinity"`. Null or missing only for the boxed type |
| `boolean` | `true` or `false`. Null or missing only for `Boolean` |
| `char` | text of one character |
| an enum | the name of one of its constants, or null |
| a record | an object whose components are each admitted. Other keys are let through |
| `List<T>`, `Map<String, T>` | a list or an object of admitted values, or null |
| `Object`, `Map<String, Object>` | anything |

A value that is not admitted fails the workflow there, before any later task runs, with a reason
that names it:

```text
workflow.input.times: expected int, got text (Orders.ship:38)
find_order.output.total: expected int, got null (Orders.ship:40)
```

A value that is admitted is used exactly as it was sent. If you send what the SDK itself writes for
the type, the compiled run and the native run are the same.

One consequence to know: a task that returns a record never hands the workflow `null` (in a native
run either: the SDK decodes its empty output into a record of defaults). Say "nothing found" with a
component, as `InvoiceMatching.Invoice.found` does.

**2. The reason of an error Java raises itself.** A null that is dereferenced, a division by zero or
an index out of bounds fails the workflow at the same place as in Java. No JVM runs the workflow to
write the message, so the compiler wrote it when the host started: the exception and the line.

```text
ArithmeticException: / by zero (LoanDecision.decide:95)
NullPointerException: workflow.input.customer is null (Orders.ship:44)
IndexOutOfBoundsException: index 2, size 1 (Orders.ship:47)
```

A native run has the JVM's own text there (`Cannot invoke "String.isEmpty()" because ...`). An
exception you throw yourself keeps its message exactly: `IllegalStateException: no name for a3`.

**3. A task that fails inside a `forEach` or a `fanOut` ends the workflow at once.** A task that
fails after its retries fails the workflow there: the items after it do not run, and the other
items' tasks are cancelled. A native run goes through the rest of the list, or waits for every item,
and then fails. Both runs fail with the same reason:

```text
task pack_each_task FAILED: no stock for tea
```

When more than one item of a `fanOut` fails, the two runs may report different ones. A `forEach` or
a `fanOut` inside an `async` branch is the same.

Branches started with `async` run as in a native run: a failure ends its own branch, the other
branches run to their end, and then the workflow fails with the failure of the first branch given to
`join`, whichever failed first. A task of a branch that fails is marked `COMPLETED_WITH_ERRORS` on
the server, so that the other branches go on.

## Common failure modes

| What you see | Cause | Fix |
|---|---|---|
| The host fails to start with `workflow <name> cannot be compiled` | The method uses something outside the rule above | Follow the suggestion in the message, or remove `compiled = true` |
| `... the compiler could not read this code (an internal error: ...)` | A bug in the compiler. The workflow is refused, not run on a guess | Keep the workflow native and report it with the message |
| A run fails with `<path>: expected <type>, got <what>` | A task or a caller sent a value the declared type does not admit | Fix the sender, or widen the declared type |
| A run fails where the native run of the same input succeeded with a default | A missing `int`, `double` or `boolean` | Send the value, or declare the boxed type and handle `null` |
| Registering fails because the name and version are already a native workflow | Compiling a name and version already registered natively is refused | Give the compiled workflow a new version |

Turn compiling off without changing the code with `conductor.workflow.<name>.compiled=false` (or
`conductor.workflow.all.compiled=false`): the same method then runs as a native workflow.

## Limits of the Beta

- The language is what [its Java binding](compiled-workflows-java.md) lists, and it is small on
  purpose: each entry is there because a test runs it as native Java and as compiled, on a server,
  and compares the two. More is added the same way.
- `for` and `while` loops over run-time data, `try`/`catch`, `repeatUntil`, `doWhile`, signal, update
  and query handlers, `@Variable` and helper methods are not compiled yet.
- The body of `fanOut` is a task of your workers. An `http` call, a `child` or several steps per item
  are not compiled yet: put them in a task, or keep the workflow native.
- The workflow object is constructed when the host starts, to compile its method: keep its
  constructor free of side effects.
- A JSON object's key order is not kept for a record with a component that may be null (the value is
  the same JSON object).

## Security

Values are never code: every value a script of the definition reads is bound as an input, so text
from a caller or a model is never evaluated. A failure reason from an input check can contain the
number that was sent (`got the number 3000000000`), never text. As for any workflow, do not put
secrets in workflow input or task results; provider credentials belong on the Conductor server.

## Next steps

- [Native workflow examples](../native-examples/README.md): the compiled examples and their tests.
- [The compiled workflow language](compiled-workflows-spec.md): the specification.
- [Its Java binding](compiled-workflows-java.md), which the compiler reads, and
  [its Conductor binding](compiled-workflows-conductor.md).
- [How a method is compiled](../design/native-workflows/compiled.md): the definition each construct becomes.
- [Workflow testing](workflow-testing.md) and [reliability](reliability.md).
