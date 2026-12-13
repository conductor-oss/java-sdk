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
There are [two differences](#two-differences-from-a-native-run), both listed below.

**Audience and prerequisites.** Java developers who write native workflows (a `@Workflow` method
hosted with `Conductor.of(client).workflows(...)`); see the
[native workflow examples](../native-examples/README.md). You need Java 21+, a Conductor server, and
`org.conductoross:conductor-client:<VERSION>` from
[Maven Central](https://search.maven.org/search?q=g:org.conductoross).

**OSS and Orkes.** A compiled definition uses only standard system tasks (`SWITCH` and `INLINE` with
`graaljs`, `SET_VARIABLE`, `JSON_JQ_TRANSFORM`, `TERMINATE`) and your own workers. This repository
tests it against Conductor OSS.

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

## What you can write

- **Steps**: a task method (`tasks.charge(order)`), `task("name")`, `llm`, `http`, `mcp`, `child`,
  `startWorkflow`, `sleep`, `event`, `index`, `search`, `switchOn`. A lambda or a method reference is
  allowed only as a case of `switchOn`.
- **Decisions**: `if`/`else`, `switch` on an `int`, a `String` or an enum, `?:`, `&&`, `||`, `!`.
- **Comparisons**: `==`, `!=`, `<`, `<=`, `>`, `>=` on `int`, `double` and `boolean`; `==` on enum
  constants and with `null`; `equals` on strings and enums; `Objects.equals`.
- **Text**: `+` with strings, `int`s, `boolean`s, `char`s and enums; `String.valueOf` of these;
  `isEmpty`, `length`, `startsWith`, `endsWith`, `contains`.
- **Numbers**: `int` arithmetic, with Java's results (it wraps at 32 bits, `/` and `%` by zero
  fail). `double` arithmetic inside a comparison (`price * 1.2 > limit`).
- **Values**: `new MyRecord(...)`, `List.of(...)`, `Map.of("key", value, ...)`; record accessors
  (`order.id()`); `list.get(0)` with the index written in the code, `list.size()`, `list.isEmpty()`;
  `map.get("key")` with the key written in the code; an enum's `name()` and `ordinal()`.
- **Ends**: `return`, and `throw new IllegalStateException("...")` or another JDK or SDK exception
  with a message. `Objects.requireNonNull(value, "message")`.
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
  Orders.ship:41: calls String.trim, which is not one of the calls a compiled workflow can make (a compiled workflow calls tasks, the SDK's steps, record accessors and a short list of String, List and Map methods: move it into a task, or keep this workflow native)
```

| Refused | Do this instead |
|---|---|
| Changing a value: `new ArrayList<>()`, `list.add`, `map.put`, setting a field, arrays, varargs, `StringBuilder` | Build it in one expression (`List.of`, `Map.of`, a record), or in a task |
| Calling other code: your own helper methods, `String.format`, `trim`, `toUpperCase`, regex, parsing, streams, `Math`, `Optional`, logging | Move it into a task |
| A loop over run-time data, a loop that calls a task, `try`/`catch`/`finally` | Not supported yet. Keep the workflow native |
| Signals, updates, queries, `@Variable`, `async`, `fanOut`, `forEach`, `repeatUntil`, `once`, `now()`, `random()`, human and external waits with an `Optional` result | Not supported yet. Keep the workflow native |
| Reading the environment: a static field that is not a constant javac inlines, a field of the workflow object other than its task classes, the clock, random numbers, system properties | Pass the value in as input, or get it from a task |
| `long` or `float` arithmetic, casts between number types, a computed `double` that is passed on or put into text, a `double` in text, `==` on strings or boxed numbers, `instanceof` | Use `int`, use `equals`, or do it in a task |
| A record with logic or Jackson annotations, an enum with its own `toString`, a class that is not a record, your own exception classes | Use a plain record or enum; throw a JDK exception |

[Invoice matching](../native-examples/src/main/java/examples/deterministic/InvoiceMatching.java) shows
the usual fix: its regular expression and `Integer.parseInt` live in a task (`read_invoice`), and the
workflow is what is left.

## Two differences from a native run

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

- Loops over run-time data, `try`/`catch`, `async`/`fanOut`, signal, update and query handlers,
  `@Variable` and helper methods are not compiled yet.
- The workflow object is still constructed when the host starts, to compile its method: keep its
  constructor free of side effects.
- A definition compiled by an earlier SDK version could contain **glue** tasks, which ran workflow
  Java on a host. This version neither writes nor hosts them. Let executions of such a definition
  finish on hosts running the earlier version, or terminate them, before you upgrade the last host.
- A JSON object's key order is not kept for a record with a component that may be null (the value is
  the same JSON object).

## Security

Values are never code: every value a script of the definition reads is bound as an input, so text
from a caller or a model is never evaluated. A failure reason from an input check can contain the
number that was sent (`got the number 3000000000`), never text. As for any workflow, do not put
secrets in workflow input or task results; provider credentials belong on the Conductor server.

## Next steps

- [Native workflow examples](../native-examples/README.md): the four compiled examples and their tests.
- [How a method is compiled](../design/native-workflows/compiled.md): the definition each construct becomes.
- [Workflow testing](workflow-testing.md) and [reliability](reliability.md).
