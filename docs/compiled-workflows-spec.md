# The compiled workflow language: specification (Beta)

<!-- Generated from conductor-client/src/main/resources/org/conductoross/conductor/sdk/internal/compiled/spec.json. Edit that file, then run: ./gradlew :conductor-client:compiledLanguageDoc -->

Version 1.

This is the specification of the language of compiled workflows. It names no programming language and no runtime. It gives the rules that make a workflow deterministic, the language those rules leave, and what a program of it means.

A **binding** says how one programming language or one runtime relates to this language:

- [The Java binding](compiled-workflows-java.md): the Java that is read as each construct.
- [The Conductor binding](compiled-workflows-conductor.md): how the server runs a program, and where it departs from section 4.

Each construct has an id: `type:`, `expr:`, `op:`, `stmt:`, `step:`, `check:` or `front:`, then its name. A binding names the constructs each of its rules is read as, by these ids, and a compiler admits only what such a rule admits. This page is generated from `spec.json`, which the compiler reads.

## 1. What deterministic means

A workflow asks the world to do things and reads the answers.

- A **step** is one request: run a task, run a child workflow, start a workflow, wait, call an HTTP API, ask a model.
- The world **answers** a step with a value, or with a failure and its reason.
- A **run** of a program on an input is the steps it asked for, each with its input, and how it ended: completed with an output, or failed with a reason.

> **Deterministic:** the run is a function of the program, the input and the answer to each step.
> Of nothing else.

"Nothing else" is: which machine ran it, when, which runtime evaluated it, how many times it was evaluated to get there, in which order the answers arrived, and how a value was spelled.

A workflow is evaluated again and again: after each answer, after a restart, on another machine, by another runtime. If a run could depend on anything but the three things above, those evaluations would not be one workflow.

## 2. The rules

A run is made by reading values, applying operations to them, choosing what comes next and asking steps. Each rule closes one place where something else could get in.

| # | Rule | Without it |
|---|---|---|
| 1 | **One program.** A run is of one program, fixed when the run starts. | A program changed while a run waits changes what its remaining steps are. |
| 2 | **Closed.** The program reads its input and the answers to its steps. | The time, a random number, a global, an environment variable, the order of a hash set: each differs between two evaluations. |
| 3 | **Effects are steps.** The only thing the program does to the world is ask a step. | A log line or a call made between steps happens once per evaluation, not once per run. |
| 4 | **Values are data.** A value is what it holds. It has no identity and never changes. A number is its value however it is written (`3` and `3.0`), and a key that is null is a key that is absent. | "Are these the same object" has a different answer on every runtime, and a list changed after it was handed on is two lists. |
| 5 | **Operations are functions.** An operation has one result for given operands, written in this specification. Where it has none, the run fails there, in a way this specification also writes. | The text of 10¹⁰ as a double is `1.0E10` on one runtime and `10000000000` on another. A division by zero is an error, an infinity or `0`. |
| 6 | **The boundary is checked.** A value from outside (the input, an answer) is checked against its declared type where it arrives. A check never changes the value. | `"7"` arrives for an `int`: one runtime converts it, another fails three steps later. |
| 7 | **Order is written.** Operands are evaluated and steps asked in the order written. Things done at once do not see each other, and their results and failures are taken in the order written. | Two operands that both fail, or two branches that both fail, give a different reason on each runtime. |
| 8 | **Work is bounded.** Between two steps the program applies a number of operations fixed by its text. Repetition is over a list, one step per item. | Whether a loop ends before a runtime's time or memory limit is not a function of the program and its input. |

Rules 2 and 6 fix what is read, 4 what a value is, 5 what an operation gives, 7 what comes next, 3 what is asked, 8 that it ends, and 1 that the program is one. Section 4 uses exactly these to show that a run is a function.

**No rule names a particular operation.** Division by zero is not a rule: it is rule 5, applied to one row of the table in section 3. Six operations of that table have no result for some operands, and all of them fail the same way.

## 3. The language

### Values and types

A value is JSON: null, a boolean, a number, text, a list or an object.

| Type | Its values | Id |
|---|---|---|
| `text` | text | `type:text` |
| `int` | a whole number from −2³¹ to 2³¹−1, however spelled (`3`, `3.0`, `3e0`) | `type:int` |
| `long` | a whole number from −2⁶³ to 2⁶³−1. It is passed on and written into text, and not computed with | `type:long` |
| `double` | an IEEE 754 binary64 number. JSON has no number for three of them, which are the texts `"NaN"`, `"Infinity"`, `"-Infinity"` | `type:double` |
| `bool` | `true` or `false` | `type:bool` |
| `char` | text of one UTF-16 unit | `type:char` |
| `enum E` | text that is one of the names of `E` | `type:enum` |
| record `R` | an object whose fields are of the types `R` declares. Other keys are let through | `type:record` |
| `list<T>` | a list of values of `T` | `type:list` |
| `map<T>` | an object whose values are of `T` | `type:map` |
| `any` | any value | `type:any` |
| `T?` | a value of `T`, or null | `type:nullable` |

### Expressions

| Expression | Value | Id |
|---|---|---|
| `42`, `"EU"`, `true`, `null` | a constant | `expr:constant` |
| `x` | a variable | `expr:variable` |
| `r.f` | the field `f` of a record | `expr:field` |
| `op(e, ...)` | an operation of the table below | `expr:operation` |
| `(c ? a : b)` | one of two: only the one chosen is evaluated | `expr:choice` |
| `R{f: e, ...}`, `[e, ...]`, `{k: e, ...}` | a record, a list, a map, made once | `expr:make` |
| `text(e, ...)` | text made of parts | `expr:text` |
| `run.id` | the id of the run, given with its input | `expr:run.id` |

"And" and "or" that skip their second operand are choices: `a && b` is `(a ? b : false)`.

### Operations

An operand is never null unless the row says so: the checker asks for `need` first.

| Operation | Operands and result | No result when |
|---|---|---|
| `isnull(v)` | any value, null too → `bool` | |
| `need(v)` | `T?` → `T` | `v` is null |
| `int.add` `int.sub` `int.mul` | `int`, `int` → `int`, kept to 32 bits (two's complement) | |
| `int.div` `int.rem` | `int`, `int` → `int`. The quotient is rounded toward zero, and the remainder has the sign of the dividend. −2³¹ divided by −1 is −2³¹ | the divisor is 0 |
| `int.neg` | `int` → `int`, kept to 32 bits | |
| `int.and` `int.or` `int.xor` | `int`, `int` → `int`, bit by bit | |
| `int.shl` `int.shr` `int.ushr` | `int`, `int` → `int`: shift left, right keeping the sign, right with zeros. The count is its low 5 bits | |
| `int.lt` `int.le` `int.gt` `int.ge` | `int`, `int` → `bool` | |
| `int.toDouble` | `int` → `double` | |
| `double.add` `double.sub` `double.mul` `double.div` `double.rem` `double.neg` | `double` → `double`, as IEEE 754 has them (`rem` truncates the quotient). A division by zero is an infinity or NaN | |
| `double.lt` `double.le` `double.gt` `double.ge` `double.eq` | `double`, `double` → `bool`, as IEEE 754 has them. NaN is equal to nothing | |
| `bool.not` `bool.and` `bool.or` `bool.xor` | `bool` → `bool` | |
| `eq.int` `eq.bool` `eq.char` `eq.text` `eq.enum` | `T?`, `T?` → `bool`. Null is equal to null alone | |
| `char.code` | `char` → `int`, its UTF-16 unit | |
| `text.isEmpty` `text.length` | `text` → `bool`, `int`. The length is in UTF-16 units | |
| `text.startsWith` `text.endsWith` `text.contains` | `text`, `text` → `bool`, unit by unit | |
| `enum.name` | `enum E` → `text`: the name | |
| `list.size` `list.isEmpty` | `list<T>` → `int`, `bool` | |
| `list.at(l, i)` | `list<T>`, `int` → `T` | `i` is not from 0 to the size − 1 |
| `map.get(m, k)` | `map<T>`, a key written in the program → `T?` | |
| `as.text(v)` `as.bool(v)` | `any` → `text?`, `bool?` | `v` is not text (not a boolean) and not null |

`text(...)` writes text, a char and an enum name as they are, an `int` and a `long` in decimal, a `bool` as `true` or `false`, and null as `null`.

What the table leaves out, it leaves out by a rule:

- **The text of a double** the program reads when it runs. Runtimes write it differently (rule 5). A double written in the program has its text fixed when the program is made.
- **Equality of two doubles other than `double.eq`.** Equality of their bits says NaN equals NaN and `0.0` is not `-0.0`, and JSON does not keep the sign of a zero (rule 4).
- **Computing with a `long`**, and its equality: not every runtime has 64-bit whole numbers, and a binary64 number is exact only to 2⁵³ (rule 5).
- **Conversions between number types** when the program runs: runtimes round, wrap or saturate (rule 5).
- **"The same object"** (rule 4), a hash of a value, the position of an enum's name among its names, and anything that reads a clock, a random number, a global or a set's order (rule 2). A program compares values, and a `switch` chooses by them.

### Statements

| Statement | Does | Id |
|---|---|---|
| `workflow W(x: T, ...) : T { ... }` | a program: its input, each part with its declared type, its output's type, and its statements | `stmt:workflow` |
| `let x: T = e`, `x = e` | gives a variable a value | `stmt:let` |
| `t = <step>` | asks a step, and names its answer | `stmt:step` |
| `if e { ... } else { ... }` | runs one of two | `stmt:if` |
| `switch e { case k, ... { ... } default { ... } }` | runs the case whose constant `e` equals. `e` is an `int`, a `char`, `text`, a `bool` or an enum | `stmt:switch` |
| `fork { a = branch { ...; e } b = branch { ...; e } }` | runs the branches at once, and gives each variable its branch's result | `stmt:fork` |
| `xs = each item in list: <task>` | asks the task for each item, in turn | `stmt:each` |
| `xs = all item in list: <task>` | asks the task for each item, at once | `stmt:all` |
| `return e` | ends the run: completed, with `e` as its output | `stmt:return` |
| `fail kind: e` | ends the run: failed, of the kind named, with the text `e` as its reason | `stmt:fail` |

There is no loop and no call. The only repetition is `each` and `all` (rule 8).

### Steps

| Step | Asks the world to | Its answer | Id |
|---|---|---|---|
| `task name(k: e, ...) : T` | have a worker run the task | the task's result | `step:task` |
| `child W(e) : T` | run workflow `W` to its end | its output | `step:child` |
| `start W(e)` | start workflow `W` | nothing | `step:start` |
| `sleep d` | wait | nothing | `step:sleep` |
| `http {method, uri, headers, body} : T` | make the HTTP request | the response's body | `step:http` |
| `llm {model, system, prompt} : T` | ask the model | its answer | `step:llm` |

How long the world tries before it answers (retries, timeouts) is the world's, and no part of the request.

### A valid program

A program is valid when all of these hold. A valid program never applies an operation outside its row.

| Check | Holds when | Id |
|---|---|---|
| variables | each is declared once, and read only where every path has given it a value | `check:variables` |
| types | each expression has one type, and a value is used only as a type that holds all its values | `check:types` |
| operations | each is a row of the table, given operands of the row's types. A value that may be null is not given to a row that has no result for null | `check:operations` |
| order | nothing is written after the run has ended, and a `switch` names a constant once | `check:order` |
| branches | a branch reads the variables around it and sets none, ends with its result, and does not return from the workflow | `check:branches` |
| return | every path ends in `return` or `fail` | `check:return` |

### An example

```text
workflow core_constant_zero(text: text?, divide: bool) : text? {
  let none: int = 0
  t1 = task core_echo(text: text) : text?
  let first: text? = t1
  let n: int = (divide ? int.div(5, none) : 5)
  t2 = task core_echo(text: text(first, " ", n)) : text?
  return t2
}
```

With `divide` false the run asks `core_echo` twice and completes. With `divide` true it asks `core_echo` once and fails with a zero-divisor fault: `int.div(5, none)` is a valid expression, which has no result.

## 4. What a program means

A run starts with the input, and runs the statements in order.

1. **The input** is checked against its declared types. A value that is not of its type ends the run: failed, with a *mismatch*.
2. **An expression** is evaluated operand by operand in the order written, then its operation is applied. An operation with no result for its operands ends the run: failed, with a *fault*. The five faults are `null`, `zero-divisor`, `out-of-range`, `not-text` and `not-a-boolean`.
3. **A step** evaluates its input, asks, and waits for the answer. A failure ends the run: failed, with the step's reason. A value is checked against the step's type, as the input is.
4. **`each`** asks item by item. A failure ends the run there: the items after it are not asked.
5. **`fork` and `all`** start every branch (every item) from the variables as they were. Each runs to its own end. Then, if any failed, the run fails with the failure of the one written first. If none did, the results are joined in the order written.
6. **`return`** ends the run with its output: the record returned, or an object that holds any other value as `result`. **`fail`** ends it with its reason.

```text
fork {
  t1 = branch { text("a", int.div(10, zero)) }
  t2 = branch { text("b", text.length(need(name))) }
}
```

With `zero` 0 and `name` null both branches fail. The run fails with the zero-divisor fault: `t1` is written first.

A run therefore ends in one of five ways: completed, or failed by a mismatch, a fault, a step or a `fail`. A failure's reason is its kind and where in the program it happened; a binding gives the words.

**The run is a function.** For a valid program, an input and an answer for each step, there is exactly one run:

- Each statement and each expression has one case above, so what happens next is never a choice (rule 7).
- An operation's result is its row of the table, and a valid program applies no row outside its types (rule 5). The input and every answer are of their types before they are used (rule 6).
- A value is JSON, so two values that hold the same are the same (rule 4).
- Nothing is read but the input and the answers, and nothing is done but ask steps (rules 2 and 3).
- A program has no loop, and `each` and `all` end with their list (rule 8).

The answers are looked up by the step that asked, not by when they came. So the order in which the world answered is not part of the run.

## 5. Conformance

- **A front end** (a programming language's binding) reads source code as programs of this language. It reads a piece of code only as the construct whose meaning is that code's meaning, and refuses code that is no valid program. Before the run it may do the following, and nothing else:

| A front end may | What | Id |
|---|---|---|
| compute before the run | what depends on constants alone (partial evaluation). An operation with no result for its constants stays in the program, to fail when the run reaches it | `front:constants` |
| write code in place | code of the program that is called, as that code where it is called: the language has no call | `front:inline` |

- **A host** (a runtime) runs a program as section 4 says. A host's binding lists every place where it does not, and a host departs nowhere else.
- **A translation** to a host may refuse a valid program it cannot express. It never runs one differently from section 4, except where the host's binding says.
