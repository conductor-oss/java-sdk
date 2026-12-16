# Compiled workflows: what you can write

`@Workflow(compiled = true)` turns a workflow method into a definition the server runs on its own.
No workflow code runs on your hosts while it executes. Only the tasks do.

**The rule.** A compiled workflow calls tasks, decides between them, and passes values along.
Everything else belongs in a task.

**The promise.** A compiled workflow ends as the same code ends as a native workflow: the same tasks
with the same inputs, the same result, the same failure. A method that breaks the rule is rejected
when the host starts, with the line and the reason. It is never run differently from what it says.

## Allowed

- **Steps**: a task method (`tasks.charge(order)`), `task("name")`, `llm`, `http`, `mcp`, `child`,
  `startWorkflow`, `sleep`, `event`, `index`, `search`, `switchOn`. A lambda or a method reference is
  allowed only as the argument of one of these.
- **Decisions**: `if`/`else`, `switch` on an `int`, a `String` or an enum, `?:`, `&&`, `||`, `!`.
- **Comparisons**: `==`, `!=`, `<`, `>` on `int`, `double` and `boolean`; `== null`; `equals` on
  strings and enums; `Objects.equals`.
- **Text**: `+` with strings, `int`s, `boolean`s and enums; `isEmpty`, `length`, `startsWith`,
  `endsWith`, `contains`.
- **Numbers**: `int` arithmetic. `double` arithmetic inside a comparison (`price * 1.2 > limit`).
- **Values**: `new MyRecord(...)`, `List.of(...)`, `Map.of(...)`; record accessors (`order.id()`),
  `list.get(i)`, `list.size()`, `list.isEmpty()`, `map.get("key")`.
- **Ends**: `return`, and `throw new IllegalStateException("...")` or another JDK exception with a
  message.
- **Local variables**, assigned as often as you like.

Types for the workflow's input, task parameters and results: `String`, `int`, `long`, `double`,
`boolean`, enums, plain records of these, and `List` and `Map<String, ...>` of these. A plain record
has no logic in its constructor or accessors and no Jackson annotations.

## Not allowed

| Not allowed | Do this instead |
|---|---|
| Changing a value: `list.add`, `map.put`, setting a field, arrays, `StringBuilder` | Build it in one expression (`List.of`, a record), or in a task |
| Calling other code: your own helper methods, `String.format`, regex, parsing, streams, `Math`, logging | Move it into a task |
| A loop over run-time data, `try`/`catch`/`finally` | Not supported yet. Keep the workflow native |
| Signals, updates, queries, `@Variable`, `async`, `fanOut`, `once`, human and external waits | Not supported yet. Keep the workflow native |
| Reading the environment: a static field that is not a constant, a field of the workflow object other than its task classes, the clock, random numbers, system properties | Pass the value in as input, or get it from a task |
| `long` arithmetic, a computed `double` that is passed on or put into text, `==` on strings | Use `int`, use `equals`, or do it in a task |
| A record with logic or Jackson annotations, or a class that is not a record | Use a plain record |

## Two differences from a native run

1. **A task must return what its Java type says.** A task declared to return `int` that sends `"7"`
   fails the workflow. A native run would convert it.
2. **The message of an error Java raises itself.** A null or a division by zero fails the workflow at
   the same place as in Java. The message names the exception and the line, such as
   `ArithmeticException: / by zero (LoanDecision.decide:105)`, where a native run has the JVM's own
   text. An exception you throw yourself keeps its message exactly.

## Example

```java
@Workflow(name = "loan_decision", compiled = true)
public Decision decide(Application app) {
    CreditReport report = tasks.creditReport(app.applicant());
    if (report.bankrupt() || report.score() < 500) {
        tasks.notifyApplicant(app.applicant(), "declined");
        return new Decision(app.applicant(), "DECLINED");
    }
    if (app.amount() > app.income() * 5) {
        String note = tasks.manualReview(app.applicant(), report.score());
        return new Decision(app.applicant(), "REVIEW: " + note);
    }
    tasks.notifyApplicant(app.applicant(), "approved");
    return new Decision(app.applicant(), "APPROVED");
}
```
