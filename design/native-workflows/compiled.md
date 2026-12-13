# Compiled workflows (Beta)

A `@Workflow(compiled = true)` method is compiled, when its host starts, into a regular workflow
definition that the server runs on its own. Its calls are tasks and its decisions SWITCHes. There is
no replay, no continuation, and **no task that runs the workflow's Java**: the graph is fixed when it
is registered, every execution of it runs that graph, and code changed later does not change an
execution already running.

What a user may write is in [docs/compiled-workflows.md](../../docs/compiled-workflows.md). This note
says how it is compiled and why.

## A closed language

The compiler accepts a small language and refuses the rest. It has no fallback that runs the
workflow's Java on a host: that would make every Java construct legal, and every construct a
question (does the host see the same list, the same static, the same number of calls as the
server?). A closed language has no such questions.

- **Default refuse.** A construct compiles only if the compiler has a server form for it that is
  exact. Anything else is a refusal at start, with the line and what to do instead.
- **No side effects.** Nothing in the language changes a value after it is made: no `list.add`, no
  field or array store, no call into other code. A value is a constant, a place on the server
  (`${ref.output...}`), or built once from those (`List.of`, `Map.of`, a record).
- **An internal error is a refusal.** If the compiler fails on a method, the method is refused
  (`the compiler could not read this code`), never registered on a guess.

The rule for users is one sentence: a compiled workflow calls tasks, decides between them, and
passes values along; everything else belongs in a task.

## How a method is read

1. **Every path, from the bytecode** (`Evaluator` over `Flow`: post-dominators, loops, try blocks),
   not by running the method: a stand-in value cannot tell when `x > 30` reads it.
2. **Only constants are computed at start**: literals, `static final` values javac inlines, enum
   constants, calls of a fixed list of JDK methods on constants whose answer is the same on every JVM
   (not `Set.of` order, an identity hash, `Math.sin`, the text of a double), and the SDK's own
   builders, which carry run-time values as markers and end in the command they would send.
3. **Every decision is a server step.**

## What a method becomes

| Code | Definition |
|---|---|
| a call (task stub, `task(..)`, `llm`, `http`, `child`, `sleep`, `event`, `startWorkflow`, `mcp`, `index`, `search`) | its task, not optional: a task that fails fails the workflow, as uncaught code does |
| the workflow's input; each typed result of a call | a check (`check_input`, `check_<ref>`): a SWITCH whose script answers `ok` or the reason; see "Values from outside" |
| a value passed on | `${ref.output...}`, `${workflow.input...}`; `a + x + b` as `"a ${x} b"` where the server writes `x` as Java does; otherwise JavaScript |
| `new Record(...)`, `List.of`, `Map.of` | an object or list of values. A record with a component that may be null goes through a `JSON_JQ_TRANSFORM` that drops null keys, as the SDK's encoder does |
| `if`, `switch`, `?:`, `&&`, `\|\|`, `switchOn` | a SWITCH (graaljs), one case per arm; arms that call nothing fold into the value |
| `async(..)`, then `join(..)` | a FORK_JOIN with a lane per branch, and a JOIN on the last step of each lane; see "Loops and forks" |
| `fanOut(items, item -> a task)` | a `JSON_JQ_TRANSFORM` that makes a task and its input per item, a FORK_JOIN_DYNAMIC, a JOIN, and a `JSON_JQ_TRANSFORM` that puts the results in item order |
| `forEach(items, tasks::aTask)` | a DO_WHILE over the list with the task as its body, and a `JSON_JQ_TRANSFORM` that puts the results in item order |
| a value that differs where arms meet | a workflow variable holding *where* it is: `${${workflow.variables.phi_1}}` |
| `int` arithmetic, comparisons, `equals`, `isEmpty`, `length`, `startsWith`... | JavaScript, with Java's semantics (32-bit wraparound, `equals` false across classes) |
| `return` | the output (`outputParameters`), or `TERMINATE(COMPLETED)` from inside an arm |
| `throw new X("message")` | `TERMINATE(FAILED)` with the native reason (`IllegalStateException: message`) |
| where the JVM would throw (a null dereferenced, `/ by zero`, an index out of bounds, a failed cast) | the script answers the reason instead of a case, and the SWITCH's default fails the workflow with it |
| anything else | refused |

JavaScript never contains a value: every literal and path is a binding (`$.b0`), so no user text is
ever code. A small prelude (`J`) gives Java's behaviour where JavaScript's differs.

## Loops and forks

The three have the shapes a native run hands the server for the same code, so an execution reads
the same in the UI. What differs is that the list may be known only when the workflow runs, and
that no code is there to read the results: the definition does both.

- **`forEach`** is a DO_WHILE whose input `_items` is the list and whose body is the one task, given
  `${<loop>.output.loopItem}`. The server keeps each pass's output under its number, and a
  `JSON_JQ_TRANSFORM` after the loop reads them in order into a list. An empty list makes no pass.
- **`async` and `join`**: each `async` body is read into a lane of its own. `join` writes the
  FORK_JOIN with the lanes started since the last one, and a JOIN on the last step of each. A lane
  that calls nothing gets a `SET_VARIABLE`, as the server does not run an empty lane. A branch's
  value is what its body ended with, read after the JOIN. Code between `async` and `join` would run
  beside the branches in a native run, and a fork has no lane for it: it is refused.
- **`fanOut`** is a FORK_JOIN_DYNAMIC. The body is read once, with a placeholder for the item: it
  must be one call to a task of the code's workers, given the item whole. A `JSON_JQ_TRANSFORM`
  before the fork makes, for each item, a task named `<ref>_item_<n>` and its input; one after the
  JOIN reads the outputs by those names, in item order. The body may not owe a check (a value that
  may be null, a division): it does not run for an empty list, so no place before the fork is right
  for the check.

In all three the items are handed on by jq as they are (`3.0` stays `3.0`), and the gathered list is
checked against `List<R>` of the task's result type, as a single call's result is.

A task of a compiled workflow is not optional, so one that fails in a loop or a lane fails the
workflow there. A native run makes the same server tasks optional, lets the loop or the fork end,
and then raises the failure in the code. The reason is the same; the tasks that ran after the
failure are not. This is the third difference the user page lists. `WorkflowHandle` words the
reason as the code names the task: a pass `<ref>__<n>` as `<ref>`, and an item's task
`<ref>_item_<n>` as the native run numbers its calls.

## Failing where Java throws

No host runs the code, so no JVM writes the exception's message. The compiler writes the reason when
it compiles: the exception's name, what failed, and the line.

```text
ArithmeticException: / by zero (LoanDecision.decide:95)
```

A script that can fail is wrapped: a helper that would throw in Java throws `Fail(why)`, the wrapper
returns `why + ' (' + AT + ')'` instead of a case key, no case has that key, and the SWITCH's
`defaultCase` is `[SET_VARIABLE {}, TERMINATE FAILED ${ref.output.evaluationResult[0]}]`. The empty
SET_VARIABLE is there because the server works out the input of a branch's first task before it
keeps the SWITCH's own output: the TERMINATE has to be second to read the reason. Only a failing run
takes that branch.

Checks are made on the path that dereferences, and before the next task: a failure comes where Java
computes it, never after a later task has run.

## Values from outside

A native run decodes the workflow's input and each call's result into its Java type. A compiled run
has no host to decode them, and a script that rebuilt a value would change it (JavaScript returns
the double `3.0` as `3`). So the server **checks** the value against the declared type and the code
then reads it **as it was sent** (`Inbound`).

- The check is of shape: text for a `String`, a whole number in range for an `int`, one of the
  constants' names for an enum, each component for a record, and so on. Null is admitted wherever
  Java can hold it: anywhere but a primitive.
- A value that is not admitted fails the workflow there: `<path>: expected <type>, got <what> (<line>)`.
- A declared type the check cannot describe (a record with logic or Jackson annotations, an enum
  with its own `toString`, a class) is refused at start.
- This is checked for every typed call, a worker of this code's included: the check is of what
  arrived, whoever sent it.

A value in the form the SDK's encoder writes for the type gives the same run compiled and native. A
value in another form that the type still admits (`4` for a `double`) is used as sent.

## Numbers

- `int`: JavaScript with 32-bit wraparound; `/` and `%` fail on zero.
- `double`: compared in JavaScript (the comparison is exact). A double the workflow computes is
  written nowhere, since JSON would not keep Java's form; one that arrived is passed on by reference,
  untouched (`3.0` stays `3.0`, `-0.0` stays `-0.0`). Negation is `-x`, not `0 - x`.
- `long`, `float`, casts between number types, and the text of a double: refused on run-time values.
- `char`: a one-character string in JSON; a char the arms set to constants is held as its code and
  written as the character.

## Hosting

- `@Workflow(compiled = true)`, or `conductor.workflow.<name|all>.compiled=true`. Off by default.
- The host compiles when it starts; a method that cannot be compiled fails the start with every line
  and why, before anything is registered or polled.
- A definition the server refuses does not keep the host's others from being registered: they are
  registered one by one, and the host logs which the server refused and why.
- Compiling a name and version already registered as a native workflow is refused: give the compiled
  workflow a new version.
- The host polls its `@WorkerTask`s, and the workflow's native code type too, so executions of a
  version registered as a native workflow keep running. It polls no task of the compiled workflow
  itself: there is none.
- `Conductor.definitions(Class)` shows the compiled definition. `metadata.compiled` carries the
  compiler's version and the hash of the code.

## Not done yet

- Not compiled (refused, with the line): `for` and `while` loops over run-time data and loops that
  call tasks; `repeatUntil`, `doWhile`; a `fanOut` whose body is not one worker task (an `http`
  call, a `child`, several steps); `try`/`catch`/`finally`; signals, updates, queries, `@Variable`,
  `awaitCondition`; `once`, `now`, `random`; human and external waits whose result is an `Optional`;
  helper methods; lambdas other than the cases of `switchOn`, the branches of `async` and the body
  of `fanOut`.
- The compiler constructs the workflow object and JDK or SDK exceptions at start, and reads
  javac's `$SwitchMap$` tables reflectively. A constructor with side effects runs them at start.
- Of the 54 example workflows, 25 compile today (`CompileReportTest` prints the list and every
  refusal).

Next, in order of what the examples need: Java loops and `repeatUntil` (DO_WHILE, with loop state
held as paths like the variables above), try/catch (an optional task and a SWITCH on its status),
and a `fanOut` body of several steps (a sub-workflow per item).

## Verification

- `CompilerTest` (conductor-client): the definitions written, the checks, the failing branches, one
  refusal per construct outside the language, and that no compiled definition has a task other than
  the server's own and the code's workers.
- `CompiledFidelityTest` (harness, a real server): each fixture runs native and compiled with the
  same inputs and must end alike: decisions of every shape, early returns, nulls, int overflow and
  division by zero, an index out of bounds, chars, doubles passed on (`3.0`, `-0.0`, `1e21`), a
  computed task name, `${...}` and unicode in text, a failing task; a loop, a fork and a dynamic fork
  over lists of several items, one item and none, a null list, a failing item and a failing branch,
  and branches that hold a fork, a loop, a dynamic fork and a timer of their own; and, for values
  from outside, each kind of value a type does not admit, with the reason the run must fail with.
- `CompileReportTest` (native-examples): every example compiles or says why not, and none crashes
  the compiler.
- `compiled.fuzz.CompiledFuzzTest` (harness, `./gradlew :harness:compiledFuzz -PfuzzSeed=N`): random
  programs in the compiled language, each run native and compiled with typed inputs and with raw
  JSON from another client, compared on the outcome and on every task's input.
  `-PfuzzOutside=true` adds code outside the language, which must be refused and never crash the
  compiler. Each seed's sources, definitions and report are in `build/fuzz/seed-<seed>`.
- `compiled.AdversarialTest` (harness, `:harness:compiledFuzz`): cases written to break the compiler
  (short-circuits, `$` in text, number forms, equality across classes, casts, names, aliasing,
  lambdas, static state); each matches native, or is refused at start.

`compiled.Outcomes` (harness) is the comparison all three server suites share: the same outcome, but
for the two specified differences in how a run ends (the compiler's reason where the JVM throws; a
value its type does not admit). The third, a failure in a loop or a fork ending the run at once,
does not change the outcome: `CompiledFidelityTest.aFailedItemEndsACompiledLoopThere` holds it.
