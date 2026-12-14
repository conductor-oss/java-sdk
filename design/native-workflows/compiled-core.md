# The compiled workflow language: its rules and its meaning (Beta)

This note defines the language of compiled workflows without Java: the rules that make a workflow
deterministic, the language those rules leave, and what a program of it means. Java is one way to
write such a program and the Conductor server one way to run it; sections 5 to 7 say how each
relates to the language.

- [docs/compiled-workflows.md](../../docs/compiled-workflows.md): what a user may write.
- [docs/compiled-workflows-spec.md](../../docs/compiled-workflows-spec.md): the Java that is read as
  each construct of this note, generated from `language.json`.
- [compiled.md](compiled.md): how the compiler works.
- `harness/src/test/java/compiled/core`: this note as code (section 8).

## 1. What deterministic means

A workflow asks the world to do things and reads the answers.

- A **step** is one request: run a task, run a child workflow, start a workflow, wait, call an HTTP
  API, ask a model.
- The world **answers** a step with a value, or with a failure and its reason.
- A **run** of a program on an input is the steps it asked for, each with its input, and how it
  ended: completed with an output, or failed with a reason.

> **Deterministic:** the run is a function of the program, the input and the answer to each step.
> Of nothing else.

"Nothing else" is: which machine ran it, when, whether a JVM or the server evaluated it, how many
times the code was executed to get there, in which order the answers arrived, how a value was
spelled in JSON.

A native run is replayed from its recorded answers, and a compiled run is evaluated by the server
with no Java at all. If a run could depend on anything but the three things above, those would not
be one workflow.

## 2. The rules

A run is made by reading values, applying operations to them, choosing what comes next and asking
steps. Each rule closes one place where something else could get in.

| # | Rule | Without it |
|---|---|---|
| 1 | **One program.** A run is of one program, fixed when the run starts. | Code deployed while a run waits changes what its remaining steps are. |
| 2 | **Closed.** The program reads its input and the answers to its steps. | The time, a random number, a static field, an environment variable, the order of a hash set: each differs between two evaluations. |
| 3 | **Effects are steps.** The only thing the program does to the world is ask a step. | A log line or a call made by plain code happens once per evaluation, not once per run, and the server cannot make it. |
| 4 | **Values are data.** A value is what it holds. It has no identity and never changes. A number is its value however it is written (`3` and `3.0`), and a key that is null is a key that is absent. | "Are these the same object" has a different answer on every host, and a list changed after it was handed on is two lists. |
| 5 | **Operations are functions.** An operation has one result for given operands, written in this note. Where it has none, the run fails there, in a way this note also writes. | The text of a double is `1.0E10` in Java and `10000000000` in JavaScript. A division by zero is an exception, `Infinity` or `0`. |
| 6 | **The boundary is checked.** A value from outside (the input, an answer) is checked against its declared type where it arrives. A check never changes the value. | `"7"` arrives for an `int`: one host converts it, another fails three steps later. |
| 7 | **Order is written.** Operands are evaluated and steps asked in the order written. Things done at once do not see each other, and their results and failures are taken in the order written. | Two operands that both fail, or two branches that both fail, give a different reason on each host. |
| 8 | **Work is bounded.** Between two steps the program applies a number of operations fixed by its text. Repetition is over a list, one step per item. | Whether a loop ends before a host's time or memory limit is not a function of the program and its input. |

Rules 2 and 6 fix what is read, 4 what a value is, 5 what an operation gives, 7 what comes next, 3
what is asked, 8 that it ends, and 1 that the program is one. Section 4 uses exactly these to show
that a run is a function.

**No rule names a particular operation.** Division by zero is not a rule: it is rule 5, applied to
one row of the table in section 3. Six rows of that table have no result for some operands, and all
six fail the same way.

## 3. The language

### Values and types

A value is JSON: null, a boolean, a number, text, a list or an object.

| Type | Its values |
|---|---|
| `text` | text |
| `int` | a whole number from −2³¹ to 2³¹−1, however spelled (`3`, `3.0`, `3e0`) |
| `long` | a whole number from −2⁶³ to 2⁶³−1. It is passed on and written into text, and not computed with |
| `double` | an IEEE 754 binary64 number. JSON has no number for three of them, which are the texts `"NaN"`, `"Infinity"`, `"-Infinity"` |
| `bool` | `true` or `false` |
| `char` | text of one UTF-16 unit |
| `enum E` | text that is one of the names of `E` |
| record `R` | an object whose fields are of the types `R` declares. Other keys are let through |
| `list<T>` | a list of values of `T` |
| `map<T>` | an object whose values are of `T` |
| `any` | any value |
| `T?` | a value of `T`, or null |

### Expressions

| Expression | Value |
|---|---|
| `42`, `"EU"`, `true`, `null` | a constant |
| `x` | a variable |
| `r.f` | the field `f` of a record |
| `op(e, ...)` | an operation of the table below |
| `(c ? a : b)` | one of two: only the one chosen is evaluated |
| `R{f: e, ...}`, `[e, ...]`, `{k: e, ...}` | a record, a list, a map, made once |
| `text(e, ...)` | text made of parts |
| `run.id` | the id of the run, given with its input |

"And" and "or" that skip their second operand are choices: `a && b` is `(a ? b : false)`.

### Operations

An operand is never null unless the row says so: the checker asks for `need` first.

| Operation | Operands and result | No result when |
|---|---|---|
| `isnull(v)` | any value, null too → `bool` | |
| `need(v)` | `T?` → `T` | `v` is null |
| `int.add` `int.sub` `int.mul` | `int`, `int` → `int`, kept to 32 bits | |
| `int.div` `int.rem` | `int`, `int` → `int`. The quotient is rounded toward zero, and the remainder has the sign of the dividend | the divisor is 0 |
| `int.neg` | `int` → `int`, kept to 32 bits | |
| `int.and` `int.or` `int.xor` | `int`, `int` → `int`, bit by bit | |
| `int.shl` `int.shr` `int.ushr` | `int`, `int` → `int`. The count is its low 5 bits | |
| `int.lt` `int.le` `int.gt` `int.ge` | `int`, `int` → `bool` | |
| `int.toDouble` | `int` → `double` | |
| `double.add` `sub` `mul` `div` `rem` `neg` | `double` → `double`, as IEEE 754 has them. A division by zero is an infinity or NaN | |
| `double.lt` `le` `gt` `ge` `eq` | `double`, `double` → `bool`, as IEEE 754 has them. NaN is equal to nothing | |
| `bool.not` `bool.and` `bool.or` `bool.xor` | `bool` → `bool` | |
| `eq.int` `eq.bool` `eq.char` `eq.text` `eq.enum` | `T?`, `T?` → `bool`. Null is equal to null alone | |
| `char.code` | `char` → `int`, its UTF-16 unit | |
| `text.isEmpty` `text.length` | `text` → `bool`, `int`. The length is in UTF-16 units | |
| `text.startsWith` `text.endsWith` `text.contains` | `text`, `text` → `bool`, unit by unit | |
| `text.hash` | `text` → `int`: the sum of unit *i* × 31^(length − 1 − *i*), kept to 32 bits | |
| `enum.name` `enum.ordinal` | `enum E` → `text`, `int`: the name, and its place among the names of `E` from 0 | |
| `list.size` `list.isEmpty` | `list<T>` → `int`, `bool` | |
| `list.at(l, i)` | `list<T>`, `int` → `T` | `i` is not from 0 to the size − 1 |
| `map.get(m, k)` | `map<T>`, a key written in the program → `T?` | |
| `as.text(v)` `as.bool(v)` | `any` → `text?`, `bool?` | `v` is not text (not a boolean) and not null |

`text(...)` writes text, a char and an enum name as they are, an `int` and a `long` in decimal, a
`bool` as `true` or `false`, and null as `null`.

What the table leaves out, it leaves out by a rule:

- **The text of a double** the program reads when it runs. Hosts write it differently (rule 5). A
  double written in the program has its text fixed when the program is made.
- **Equality of two doubles as objects**, which in Java is of their bits (NaN equals NaN, `0.0` is
  not `-0.0`), and JSON does not keep the sign of a zero (rule 4). `double.eq` is the one equality.
- **Computing with a `long`**, and its equality: the server's numbers are binary64, exact only to
  2⁵³ (rule 5).
- **Conversions between number types** when the program runs: hosts round, wrap or saturate (rule 5).
- **"The same object"** (rule 4), and anything that reads a clock, a random number, a field or a
  set's order (rule 2).

### Statements

| Statement | Does |
|---|---|
| `let x: T = e`, `x = e` | gives a variable a value |
| `t = <step>` | asks a step, and names its answer |
| `if e { ... } else { ... }` | runs one of two |
| `switch e { case k, ... { ... } default { ... } }` | runs the case whose constant `e` equals. `e` is an `int`, a `char`, `text`, a `bool` or an enum |
| `fork { a = branch { ...; e } b = branch { ...; e } }` | runs the branches at once, and gives each variable its branch's result |
| `xs = each item in list: <task>` | asks the task for each item, in turn |
| `xs = all item in list: <task>` | asks the task for each item, at once |
| `return e` | ends the run: completed, with `e` as its output |
| `fail kind: e` | ends the run: failed, with the text `e` as its reason |

There is no loop and no call. The only repetition is `each` and `all` (rule 8).

### Steps

| Step | Asks the world to | Its answer |
|---|---|---|
| `task name(k: e, ...) : T` | have a worker run the task | the task's result |
| `child W(e) : T` | run workflow `W` to its end | its output |
| `start W(e)` | start workflow `W` | nothing |
| `sleep d` | wait | nothing |
| `http {method, uri, headers, body} : T` | make the HTTP request | the response's body |
| `llm {model, system, prompt} : T` | ask the model | its answer |

How long the world tries before it answers (retries, timeouts) is the world's, and no part of the
request.

### A valid program

The checker admits a program when all of these hold. A program it admits never applies an operation
outside its row.

| Check | Holds when |
|---|---|
| variables | each is declared once, and read only where every path has given it a value |
| types | each expression has one type, and a value is used only as a type that holds all its values |
| operations | each is a row of the table, given operands of the row's types. A value that may be null is not given to a row that has no result for null |
| order | nothing is written after the run has ended, and a `switch` names a constant once |
| branches | a branch reads the variables around it and sets none, ends with its result, and does not return from the workflow |
| return | every path ends in `return` or `fail` |

### An example

The Java of a workflow, and the program it is read as:

```java
@Workflow(name = "core_constant_zero", compiled = true)
public String compiledRun(@InputParam("text") String text, @InputParam("divide") boolean divide) {
    int none = 0;
    String first = tasks.echo(text);
    int n = divide ? 5 / none : 5;
    return tasks.echo(first + " " + n);
}
```

```text
workflow core_constant_zero(text: text?, divide: bool) : text? {
  let none: int = 0
  t1 = task core_echo(text: text) : text?
  let first: text? = t1
  let n: int = (divide ? int.div(5, 0) : 5)
  t2 = task core_echo(text: text(first, " ", n)) : text?
  return t2
}
```

With `divide` false the run asks `core_echo` twice and completes. With `divide` true it asks
`core_echo` once and fails with a zero-divisor fault: `int.div(5, 0)` is a valid expression, which
has no result.

## 4. What a program means

A run starts with the input, and runs the statements in order.

1. **The input** is checked against its declared types. A value that is not of its type ends the
   run: failed, with a *mismatch*.
2. **An expression** is evaluated operand by operand in the order written, then its operation is
   applied. An operation with no result for its operands ends the run: failed, with a *fault*. The
   five faults are `null`, `zero-divisor`, `out-of-range`, `not-text` and `not-a-boolean`.
3. **A step** evaluates its input, asks, and waits for the answer. A failure ends the run: failed,
   with the step's reason. A value is checked against the step's type, as the input is.
4. **`each`** asks item by item. A failure ends the run there: the items after it are not asked.
5. **`fork` and `all`** start every branch (every item) from the variables as they were. Each runs
   to its own end. Then, if any failed, the run fails with the failure of the one written first.
   If none did, the results are joined in the order written.
6. **`return`** ends the run with its output: the record returned, or an object that holds any
   other value as `result`. **`fail`** ends it with its reason.

```text
fork {
  t1 = branch { text("a", int.div(10, zero)) }
  t2 = branch { text("b", text.length(need(name))) }
}
```

With `zero` 0 and `name` null both branches fail. The run fails with the zero-divisor fault: `t1` is
written first.

A run therefore ends in one of five ways: completed, or failed by a mismatch, a fault, a step or a
`fail`.

**The run is a function.** For a valid program, an input and an answer for each step, there is
exactly one run:

- Each statement and each expression has one case above, so what happens next is never a choice
  (rule 7).
- An operation's result is its row of the table, and a valid program applies no row outside its
  types (rule 5). The input and every answer are of their types before they are used (rule 6).
- A value is JSON, so two values that hold the same are the same (rule 4).
- Nothing is read but the input and the answers, and nothing is done but ask steps (rules 2 and 3).
- A program has no loop, and `each` and `all` end with their list (rule 8).

The answers are looked up by the step that asked, not by when they came. So the order in which the
world answered is not part of the run.

## 5. The two hosts

Java runs a native workflow and the server runs a compiled one. Both keep section 4 but for these:

| Where | Section 4 says | The server | Java |
|---|---|---|---|
| A value from outside that is not of its type | the run fails there | as section 4 | converts some values (`"7"` to `7`, a missing `int` to `0`) and goes on |
| A failure in `each` | the run ends there | as section 4 | asks for the items after it, then fails |
| A failure among things done at once | each runs to its end, and the one written first is the run's | ends the run at the first failure it sees: the steps still waiting are cancelled | as section 4 |
| The words of a fault | its kind, and where | the Java exception's name and the line | the JVM's own message |

On the server, a failure is one of these: a step answered with a failure, a `fail` reached, or a
failed computation that its branch reaches before a later step of its own. The server sees them in
the order they happen, and two steps that fail in the same moment in an order of its own. What a
branch computes after its last step is checked once the branches are joined, branch by branch in
the order written.

**What holds on both hosts**, for an input and answers that are of their types:

1. A run that completes has the same output and the same steps with the same inputs, whatever order
   the answers came in.
2. A run that fails where nothing is done at once fails for the same reason, after the same steps.
   In `each`, Java has also asked for the items after the one that failed.
3. A run that fails among things done at once fails on both. Its reason is that of one of the
   failures: the one written first in Java, the first the server sees on the server. The server
   asks no step that section 4 does not ask.

The server ends such a run early so that work nobody will use is not done. The cost is that this
one kind of run depends on when the answers came as well as on the answers.

## 6. The translation to Conductor

[compiled.md](compiled.md) has the table of what each construct becomes (a task, a SWITCH, a
FORK_JOIN, a DO_WHILE, a check that ends in a TERMINATE). The compiler translates a valid program or
refuses it. It refuses these valid programs, each with the line and the reason:

| A valid program that | Why it is not translated |
|---|---|
| passes on a `double` it computed | the server writes a whole one as `3`, where Java writes `3.0` |
| chooses a list, a map or a record with `( ? : )` | the server has no place to keep the chosen value |
| reads a list at an index known only when it runs | not done yet |
| builds a value from the item, or computes one that can fail, in the body of `each` or `all` | each item's task is given the item as it is |
| names the task of `each` with a Java lambda | the compiler reads a reference to a task method there |
| is a Java loop on constants whose body asks a step | not done yet: the steps are not written out turn by turn |
| returns nothing | not done yet |
| applies an operation to constants that has no result, other than a division | not done yet: only a division is written out for the run to fail at |

## 7. The Java binding

`language.json` lists the Java that is read as each construct, and
[docs/compiled-workflows-spec.md](../../docs/compiled-workflows-spec.md) is generated from it. A few
rows, to show the shape:

| Java | Is read as |
|---|---|
| `a / b` on two `int`s | `int.div(a, b)` |
| `s.length()` | `text.length(need(s))` |
| `x == null` | `isnull(x)` |
| `Objects.equals(a, b)` | `eq.text(a, b)`, `eq.int`, `eq.bool`, `eq.char` or `eq.enum`, by the type of `a` and `b` |
| `(String) o` | `as.text(o)` |
| `"order " + id` | `text("order ", id)` |
| `async(...)`, then `join(...)` | `fork` |
| `forEach(items, tasks::pack)`, `fanOut(items, ...)` | `each`, `all` |
| `throw new IllegalStateException(m)` | `fail IllegalStateException: m` |

The binding adds three things, none of which changes what a program means:

- **What Java computes from constants is computed when the program is made.** A local variable set
  to a constant, arithmetic on constants, an `if` on a constant, a loop that ends on constants (it
  is written out turn by turn), a lambda called where it is written. What is left is the program.
  A division of constants by zero is left in the program, and fails when the run reaches it.
- **A Java type is a type of the language only when its JSON is what it holds.** A record with
  nothing but its components, an enum whose text is its name. See "plain record" and "plain enum" in
  the specification.
- **The words of a fault.** `null` is `NullPointerException`, `zero-divisor` is
  `ArithmeticException: / by zero`, `out-of-range` is `IndexOutOfBoundsException`, and `not-text`
  and `not-a-boolean` are `ClassCastException`, each followed by where: `(Class.method:line)`.

## 8. How this note is checked

`harness/src/test/java/compiled/core` is this note as code, written from the note and not from the
compiler:

| File | Is |
|---|---|
| `Core.java` | the language of section 3, as data |
| `Ops.java` | the operations table |
| `Check.java` | the checker of "A valid program" |
| `Run.java` | section 4, and the two hosts of section 5: an interpreter that reads no clock and keeps no state |
| `JavaReader.java` | the binding of section 7: reads the Java source of a `@Workflow` method into the language, or says which rule excludes it, or that the language has no word for it |
| `CoreRows.java` | workflows, each native and compiled, that between them apply every row of the operations table and meet every case of section 4 |

Three tests hold the compiler and the hosts to it:

- **`CoreAgreementTest`.** For every workflow of the suites and of the compiler's unit tests (and of
  the fuzz rounds in `build/fuzz`): the compiler compiles it exactly when its source reads into a
  valid program that section 6 does not list. A workflow the compiler compiles and the language has
  no word for fails the test.
- **`CoreReplayTest`** (a real server). Runs the workflows of `CoreRows` and replays each recorded
  run through the interpreter as its host: given the run's input and the answers its steps got, the
  interpreter must ask the same steps with the same inputs and end the same way. It also counts the
  runs in which a host departs from section 4, which are those section 5 names.
- **`CoreCounterfactualTest`** (a real server). For each case of section 4 and each row of the
  operations table, a reading that differs there (the case not kept, the row with another result,
  the row given a result where it has none) must be told apart from this note by a compiled run of
  `CoreRows`. A row no run tells apart is a row nothing checks.

On a server that is given (`-PconductorServerUrl`), the last two also read the runs the other suites
left there (`CompiledFidelityTest`, `DeterministicExamplesServerTest`, `AdversarialTest`,
`CompiledFuzzTest`): run those first.

```shell
./gradlew :harness:test --tests 'compiled.core.*'
./gradlew :harness:serverTest --tests 'compiled.core.*'
```

The reports are in `harness/build/core-agreement` (with the program of every workflow read, in
`programs.txt`) and `harness/build/core-replay`.
