# Compiled workflows (Beta)

A `@Workflow(compiled = true)` method is compiled, when its host starts, into a regular workflow
definition that the server runs on its own. Its calls are tasks and its decisions SWITCHes. There is
no replay, no continuation, and **no task that runs the workflow's Java**: the graph is fixed when it
is registered, every execution of it runs that graph, and code changed later does not change an
execution already running.

What a user may write is in [docs/compiled-workflows.md](../../docs/compiled-workflows.md). This note
says how it is compiled and why. [The specification](../../docs/compiled-workflows-spec.md) defines
the language itself, in no programming language: the rules that make a workflow deterministic, and
what a program means.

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

## The specification drives the compiler

The language is defined in no programming language in one file, `spec.json` (in `conductor-client`,
beside the compiler), from which [docs/compiled-workflows-spec.md](../../docs/compiled-workflows-spec.md)
is generated. Each construct of it has an id: `type:int`, `expr:choice`, `op:int.div`,
`stmt:switch`, `step:task`, `check:types`, `front:constants`. An operation has its operands' kinds,
its result's kind, whether it takes null, and the fault where it has no result, as data. `Spec`
loads it and fails if it is not well formed (a construct with no kind, two with one id, a fault that
is not one, a table the page does not show).

Its Java binding is a second file, `language.json`, and
[docs/compiled-workflows-java.md](../../docs/compiled-workflows-java.md) is generated from it. Each
rule names the constructs of the specification it is read as (`"reads": ["op:int.div", ...]`), says
what is written in Java, what it becomes on the server, the conditions it is admitted under and how
it fails, and lists what it admits as the class file has it:

| An entry of the specification | What it admits |
|---|---|
| `insn IADD` | a JVM instruction |
| `ldc long` | a kind of constant an instruction loads |
| `call java.lang.String#startsWith(String)` | a JDK method, on run-time values or on constants only |
| `step org.conductoross.conductor.sdk.Conductor#child(Functions.Fn1, Object)` | an SDK method that is, or builds, a step |
| `make java.lang.IllegalStateException#<init>(String)` | a constructor |
| `bootstrap java.lang.invoke.StringConcatFactory#makeConcatWithConstants` | a dynamic call site |
| `type java.util.List` | the declared type of a value from outside |
| `form call.task` | a construct the compiler recognises by its shape: a task call, a record accessor |

`Language` loads the file when the SDK starts, with the specification, and fails if it is not well
formed: a rule that reads no construct, or one the specification does not have; a rule with a field
the compiler does not read, an instruction that is not one, a form the compiler does not implement.
`Language.withoutConstruct(id)` is the binding for the specification without that construct: every
rule that reads it admits nothing.
The compiler has no list of its own. Every place it accepts something asks `Language` for the entry
that admits it (`Evaluator.admit`): the instruction loop for each instruction it reads, `Pure` for a
JDK call, `Inbound` for a type, and so on. No entry, no acceptance: the construct is refused where it
is, as `which is not in the compiled workflow language`. A compile records the entries it was
admitted by (`Compiled.admittedBy`) and the constructs those are read as (`Compiled.reads`). The
definition's `metadata.compiled` holds the binding's version (`language`), the specification's
(`spec`), both also part of the definition's hash, and the constructs it is made of (`reads`).

These tests hold the specification, the binding, the compiler and the checks together, with no
judgement in them:

- **An entry is what admits.** For every workflow of the suites and every entry it was admitted by,
  the same compiler given the specification without that entry refuses the workflow
  (`LanguageTest`, `SpecCoverageTest`). So the compiler has no way to accept that the file does not
  control.
- **A construct is what admits.** For every workflow pair of `CompiledFidelityTest` and every
  construct it is made of, the compiler given the specification without that construct refuses it;
  and every construct the binding reads is in some pair (`SpecCoverageTest`).
- **The binding binds the whole specification.** Each construct is read by a rule, or listed under
  `unread` with why (`LanguageTest`).
- **Nothing is listed that is not checked.** Every entry is used by a workflow that
  `CompiledFidelityTest` runs as native Java and as compiled, on a server, and compares
  (`SpecCoverageTest`). A JDK call admitted on run-time values must be used on run-time values. An
  entry with no such workflow fails the build: it gets a pair in `harness/.../compiled/Conformance`,
  or it leaves the language.
- **The pages are the files.** `docs/compiled-workflows-spec.md` and `docs/compiled-workflows-java.md`
  must equal what `Spec` and `Language` render (`LanguageTest`; `./gradlew
  :conductor-client:compiledLanguageDoc` writes both).

The entries are what the compiler reads. A rule's conditions (`the index is a constant`, `the keys
are String constants`) are prose in the same file: the compiler enforces each in its code, a listed
method used outside them is refused with the conditions the file gives, and `LanguageTest` holds a
workflow outside each kind of condition that must be refused.

To add to the language: add the construct to `spec.json` if it is new (an operation also gets its
meaning in the harness's `compiled.core.Ops`, which reads its signature from the file), add the
entry to `language.json` with the constructs it reads, teach the compiler its server form if it is a
new form, add a native and compiled pair to `Conformance` with inputs that reach its edges, and
regenerate the pages. The build fails until all of them are there.

## How a method is read

1. **Every path, from the bytecode** (`Evaluator` over `Flow`: post-dominators, loops, try blocks),
   not by running the method: a stand-in value cannot tell when `x > 30` reads it.
2. **Only constants are computed at start**: literals, `static final` values javac inlines, enum
   constants, the JDK methods the specification lists, called on constants (each gives the same
   answer on every JVM; a result that depends on the order a `Set` or `Map` iterates in is refused),
   and the SDK builders the specification lists, which carry run-time values as markers and end in
   the command they would send.
3. **Every decision is a server step.**

## What a method becomes

| Code | Definition |
|---|---|
| a call (task stub, `task(..)`, `http`, `llm`, `child`, `startWorkflow`, `sleep`) | its task, not optional: a task that fails fails the workflow, as uncaught code does |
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
  beside the branches in a native run, and a fork has no lane for it: it is refused. Each branch
  runs to its own end (below).
- **`fanOut`** is a FORK_JOIN_DYNAMIC. The body is read once, with a placeholder for the item: it
  must be one call to a task of the code's workers, given the item whole. A `JSON_JQ_TRANSFORM`
  before the fork makes, for each item, a task named `<ref>_item_<n>` and its input; one after the
  JOIN reads the outputs by those names, in item order. The body may not owe a check (a value that
  may be null, a division): it does not run for an empty list, so no place before the fork is right
  for the check.

In all three the items are handed on by jq as they are (`3.0` stays `3.0`), and the gathered list is
checked against `List<R>` of the task's result type, as a single call's result is.

**A branch runs to its own end.** `join` rewrites each lane before it writes the fork:

- a task that can fail (any but the server's own SWITCH, SET_VARIABLE, INLINE, JSON_JQ_TRANSFORM,
  WAIT, JOIN and TERMINATE) is optional, so that its failure leaves the run going;
- a `TERMINATE FAILED` (a check that failed, a `throw`) becomes a `JSON_JQ_TRANSFORM` of the same
  name that keeps the reason;
- the steps after either are the `ok` case of a SWITCH that tests that the step did not fail
  (`J.ran(status)`, `J.none(reason)`), so the rest of the branch runs only if nothing in it failed.
  The cases of a SWITCH in the lane are rewritten the same way;
- a lane that can fail ends with an empty SET_VARIABLE, the step the JOIN waits for.

After the JOIN, one check SWITCH reads, branch by branch in the order `join` was given them, each
branch's failures (`J.stepok(status, taskId, reason)`, `J.thrown(reason)`) and then the checks the
branch's code owes after its last step. A task's failure is told as the server tells one that fails
the run, `Task <id> failed with status: FAILED and reason: '<reason>'`, so a run fails alike
whichever way it failed. A loop or a fork inside a lane is not rewritten (a fork's own lanes were,
when its `join` was read).

This is the run a native run makes, which makes a branch's tasks optional too, waits for every
branch, and raises the failure of the first branch given to `join`. A task in a `forEach` or a
`fanOut` is not optional, so one that fails fails the workflow there: the server lets a definition
read no item's task of a FORK_JOIN_DYNAMIC by its name. A native run lets the loop or the fork end,
and then raises the failure in the code. The reason is the same; the tasks that ran after the
failure are not. This is the third difference the user page lists. `WorkflowHandle` words the
reason as the code names the task: a pass `<ref>__<n>` as `<ref>`, an item's task `<ref>_item_<n>`
as the native run numbers its calls, and a branch's task, `COMPLETED_WITH_ERRORS`, with the status
the reason gives.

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
  `awaitCondition`; `once`, `now`, `random`, `sleepUntil`; the steps `human`, `mcp`, `agent`,
  `event`, `index` and `search`; a workflow method that returns nothing; helper methods; lambdas
  other than the cases of `switchOn`, the branches of `async` and the body of `fanOut`.
- The specification lists only what a server test compares with native Java, so it is short: a
  handful of `String`, `List`, `Map` and `Objects` methods, `int` and `double` arithmetic, five
  exception classes. A method that is not listed (`String.trim`, `Math.max`) is refused even on
  constants.
- The compiler constructs the workflow object and JDK or SDK exceptions at start, and reads
  javac's `$SwitchMap$` tables reflectively. A constructor with side effects runs them at start.
- Of the 54 example workflows, 25 compile today (`CompileReportTest` prints the list and every
  refusal).

Next, in order of what the examples need: Java loops and `repeatUntil` (DO_WHILE, with loop state
held as paths like the variables above), try/catch (an optional task and a SWITCH on its status),
and a `fanOut` body of several steps (a sub-workflow per item).

## Verification

- `LanguageTest` (conductor-client) and `SpecCoverageTest` (harness): the three checks of "The
  specification drives the compiler" above, and that code the specification does not list is
  refused at its line.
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
  Its `spec...` tests run the pairs of `Conformance`, which with the fixtures above use every entry
  of the specification: each `int` and `double` operator with overflow, infinities and NaN, every
  type and box, each `String` method, each exception class, a child and a started workflow, and
  `http` and `llm` against the stub.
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

- `compiled.core` (harness): [the specification](../../docs/compiled-workflows-spec.md) as code,
  written from it and not from the compiler, and three tests. See below.

`compiled.Outcomes` (harness) is the comparison `CompiledFidelityTest`, `CompiledFuzzTest` and
`AdversarialTest` share: the same outcome, but for the two specified differences in how a run ends
(the compiler's reason where the JVM throws; a value its type does not admit). The third, a failure
in a loop or a dynamic fork ending the run at once, does not change the outcome:
`CompiledFidelityTest.aFailedItemEndsACompiledLoopThere` holds it.

## The specification as code

`harness/src/test/java/compiled/core`:

| File | Is |
|---|---|
| `Core.java` | the language of the specification, as data |
| `Ops.java` | the meaning of each operation; its signature and fault are read from `spec.json` |
| `Check.java` | its validity checks |
| `Run.java` | what a program means, and the departures the two bindings list: an interpreter that reads no clock and keeps no state |
| `JavaReader.java` | the Java binding: reads the Java source of a `@Workflow` method into the language, or says which rule excludes it, or that the language has no word for it |
| `CoreRows.java` | workflows, each native and compiled, that between them apply every row of the operations table and meet every case of what a program means |

- **`CoreAgreementTest`.** For every workflow of the suites and of the compiler's unit tests (and of
  the fuzz rounds in `build/fuzz`): the compiler compiles it exactly when its source reads into a
  valid program that neither binding lists as not translated. A workflow the compiler compiles and
  the language has no word for fails the test.
- **`CoreReplayTest`** (a real server). Runs the workflows of `CoreRows` and replays each recorded
  run through the interpreter as its host: given the run's input and the answers its steps got, the
  interpreter must ask the same steps with the same inputs and end the same way. It also counts the
  runs in which a host departs from the specification, which are those the Conductor binding names.
- **`CoreCounterfactualTest`** (a real server). For each case of what a program means and each row
  of the operations table, a reading that differs there (the case not kept, the row with another
  result, the row given a result where it has none) must be told apart from the specification by a
  compiled run of `CoreRows`. A row no run tells apart is a row nothing checks.

On a server that is given (`-PconductorServerUrl`), the last two also read the runs the other suites
left there (`CompiledFidelityTest`, `DeterministicExamplesServerTest`, `AdversarialTest`,
`CompiledFuzzTest`): run those first.

```shell
./gradlew :harness:test --tests 'compiled.core.*'
./gradlew :harness:serverTest --tests 'compiled.core.*'
```

The reports are in `harness/build/core-agreement` (with the program of every workflow read, in
`programs.txt`) and `harness/build/core-replay`.
