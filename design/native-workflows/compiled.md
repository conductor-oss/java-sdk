# Compiled workflows

A `@Workflow(compiled = true)` method is compiled, when its host starts, into a regular workflow
definition that the server runs on its own. Its calls are tasks, its decisions SWITCHes, and the
Java the server cannot compute exactly runs in **glue** tasks on a host with this code. There is no
replay and no continuation: the graph is fixed when it is registered, every execution of it runs that
graph, and code changed later does not change an execution already running.

The compiled run ends as the native run of the same code ends: the same result, the same status, the
same failure reason. That is the rule every decision below follows; where the server could differ from
Java, the compiler checks, or hands the work to Java.

## Why not run the method at registration

Running the method once follows one path, and a stand-in value in Java cannot tell when it is
inspected: `s.equals("ok")`, `x > 30` and a record's `boolean` all read the value directly, so a
traced graph would be wrong without a sign. The compiler instead:

1. **reads every path from the bytecode**, as the drawing of native workflows does (`CodeReader`), with
   its own control flow (`Flow`: post-dominators, loops, try blocks);
2. **runs at registration only what is constant**: static finals, pure JDK calls on constants, and the
   SDK's own builders, which carry run-time values as markers and end in the command they would send;
3. **writes every decision as server steps**, or, where only Java can make it, as a glue task.

## What a method becomes

| Code | Definition |
|---|---|
| a call (task stub, `task(..)`, `llm`, `http`, `child`, `sleep`, `event`, `startWorkflow`, `mcp`, `index`, `search`) | its task, not optional: a task that fails fails the workflow, as uncaught code does |
| a value passed on | `${ref.output...}`, `${workflow.input...}`; `a + x + b` as `"a ${x} b"` where the server writes `x` as Java does |
| `new Record(...)`, `List.of`, `Map.of`, a fresh list or map | an object or list of values |
| `if`, `switch`, `?:`, `&&`, `||`, `switchOn` | a SWITCH (graaljs), one case per arm; arms that call nothing fold into the value |
| a value that differs where arms meet | a workflow variable holding *where* it is: `${${workflow.variables.phi_1}}` |
| `int`/`double` arithmetic, comparisons, `equals`, `isEmpty`, `length`, `startsWith`... | JavaScript, with Java's semantics (32-bit wraparound, `/ by zero`) |
| anything else (regex, parsing, streams, `String.format`, `==` on strings, long math...) | a glue task |
| `return` | the output (`outputParameters`), or `TERMINATE(COMPLETED)` from inside an arm |
| `throw` | `TERMINATE(FAILED)` with the native reason (`IllegalStateException: msg`) |

JavaScript never contains a value: every literal and path is a binding (`$.b0`), so no user text is
ever code. A small prelude (`J`) gives Java's behaviour where JavaScript's differs.

## Exactness

| Where Java and the server could differ | What the compiler does |
|---|---|
| a run's input, and results of calls the code does not own (`task(..).as(T)`, `http`, `llm..as(T)`) | a **check** task decodes the value into the Java type and encodes it again, as the native run receives it; a value Jackson refuses fails the run with Jackson's message. Results of stubs and children are the code's own types, already in that form |
| dereferencing a value that can be null (`a.b().c()`, `s.equals(..)`, unboxing, a switch on a null) | a guard; a null sends the run to glue, which throws the JDK's own NullPointerException, message and all |
| a value written into text | only types the server writes as Java does (strings, numbers, booleans, plain enums, lists and maps of those); a record (`Order[id=1]`), a float, a date, an enum with its own `toString`: glue |
| `==` on strings or boxed numbers, `long` arithmetic, locale-dependent text (`toUpperCase()`) | glue |
| a record with logic in its constructor or accessors, or Jackson annotations other than a name | glue |
| an exception Java throws | glue reproduces it; the workflow fails with the native reason |
| a task that fails | the server says `Task <id> failed with status...`; `WorkflowHandle` tells it as native does, `task <ref> FAILED: <reason>` (the UI keeps the server's text) |
| a native output drops null fields | the compiled output keeps them; the value the client decodes is the same |
| reference names | unique across the definition: a task called in two arms is `x` in one and `x_2` in the other, where a native run names the one it took `x` |

## Glue

A glue task runs the workflow method on a host from the top. Each call the execution already made
returns its recorded output (matched by its line and how many times that line called on this path),
and the first call it has not made stops the run: the task answers with which call (`path`) and its
input, computed by the real Java, and a SWITCH on `path` runs that call. A run that returns or throws
answers with the output or the error.

- **Re-running is the cost**: each glue task runs the Java before it again (never the calls). The Java
  must be deterministic, as for native workflows; a raw clock or random read is refused.
- **Divergence is caught**: a re-run that takes another way than the graph (a call the graph did not
  run, or one it ran that Java skipped) fails the glue task with `compiled decision disagreed with Java
  at <line>`, a run-time check of the compiler too.
- **Effects** (logging, a static field set) run only inside glue re-runs, zero or more times: the same
  weak guarantee a native replay gives. The compiler lists them at start.
- **Deploys**: the glue task type is `<name>.v<version>.glue.<hash>`, the hash of the code. A run waits
  for a host with its code, as a task waits for its worker; a new build serves only new runs.

## Hosting

- `@Workflow(compiled = true)`, or `conductor.workflow.<name|all>.compiled=true`. Off by default.
- The host compiles when it starts; a method that cannot be compiled fails the start with every line
  and why, before anything is registered or polled.
- Compiling a name and version already registered as a native workflow is refused: give the compiled
  workflow a new version (a native execution restarted later would otherwise run the compiled
  definition). Only compiled workflows pay for this check; native registration is unchanged.
- The host polls the glue type, the `@WorkerTask`s as before, and still the native code type, so native
  executions of an earlier registration finish.
- `Conductor.definitions(Class)` shows the compiled definition.

## Not compiled yet (refused, with the line)

Loops that call tasks; `forEach`, `repeatUntil`, `doWhile`; `async`, `join`, `fanOut`; try/catch or
finally around calls; signals, updates, queries, `@Variable`, `awaitCondition`; `once`, `now`,
`random`; human and external waits (their result is an `Optional`); helpers that call tasks; lambdas kept
as data and called later. Of the 32 example workflows, 8 compile today (`CompileReportTest` prints
the list and every refusal).

Next, in order of what the examples need: loops (DO_WHILE, with loop state held as paths like the
variables above), try/catch (an optional task and a SWITCH on its status), `async`/`fanOut` (FORK), and
glue that runs only its own region instead of the method from the top.

## Verification

- `CompilerTest` (conductor-client): the definitions written, the decision arms, unique references, the
  refusal report.
- `CompiledFidelityTest` (harness, a real server): each fixture runs native and compiled with the same
  inputs and must end identically. It covers decisions of every shape (enum, string with colliding hash
  codes, fall-through, `&&` with calls, ternaries, `switchOn`), early returns, nulls (the JDK's messages),
  values from outside (`"true"`, `1.9` into an int, `"1"` refused as a boolean, an unknown enum, an
  object where a string goes), records that normalize, `@JsonAlias`, int overflow and division by zero,
  `==` on strings, a computed task name, `${...}` and unicode in text, input from another client, and a
  failing task.
- `CompileReportTest` (native-examples): every example compiles or says why not, and none crashes the
  compiler.
