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
| a value passed on | `${ref.output...}`, `${workflow.input...}`; `a + x + b` as `"a ${x} b"` where `x` is a number, boolean or enum, which the server writes as Java does; with text in it (a template unescapes a `$${` in a value, and a `$` before `${` is an escape), in JavaScript |
| `new Record(...)`, `List.of`, `Map.of`, a fresh list or map | an object or list of values |
| `if`, `switch`, `?:`, `&&`, `||`, `switchOn` | a SWITCH (graaljs), one case per arm; arms that call nothing fold into the value |
| a value that differs where arms meet | a workflow variable holding *where* it is: `${${workflow.variables.phi_1}}` |
| a list a record, a list or a map holds, that the arms change differently | Java's where the arms meet, with every value the arms set differently: each later use is a glue task |
| `int`/`double` arithmetic, comparisons, `equals` of values of one class, `isEmpty`, `length`, `startsWith`... | JavaScript, with Java's semantics (32-bit wraparound, `/ by zero`, `equals` false across classes) |
| a field of the workflow class that the arms set differently | Java's: its next use is a glue task |
| a fresh list or map passed to Java code (a method that is not a task, a constructor of a class that is not a record) or held by a lambda (any lambda, `switchOn` arms too), but not to a log call, `String.join`, `copyOf` or a copy constructor | Java's from there: each later use is a glue task |
| a loop or a try block that calls no task | a glue task: the next call, decision, return or throw after it is Java's; every local it sets, and every field, and every fresh list or map made before it that nothing holds, is Java's from there |
| anything else (regex, parsing, streams, `String.format`, `==` on strings, long math...) | a glue task |
| `return` | the output (`outputParameters`), or `TERMINATE(COMPLETED)` from inside an arm |
| `throw` | `TERMINATE(FAILED)` with the native reason (`IllegalStateException: msg`) |

JavaScript never contains a value: every literal and path is a binding (`$.b0`), so no user text is
ever code. A small prelude (`J`) gives Java's behaviour where JavaScript's differs.

## Exactness

| Where Java and the server could differ | What the compiler does |
|---|---|
| a run's input, and results of calls the code does not own (`task(..).as(T)`, `http`, `llm..as(T)`) | a **check** task decodes the value into the Java type and encodes it again, as the native run receives it; a value Jackson refuses fails the run with Jackson's message. Results of stubs and children are the code's own types, already in that form |
| dereferencing a value that can be null (`a.b().c()`, `s.equals(..)`, unboxing, a switch on a null, `List.of(x)`) | a guard, made only on the path that dereferences (`s == null \|\| s.isEmpty()` never checks `s` when it is null); a null sends the run to glue, which throws the JDK's own NullPointerException, message and all |
| Java that may throw, even when its value is not used (a validation helper, `Integer.parseInt(s);`, `list.get(i)`) | owed by the path: its next call, decision, return or throw is made by a glue task, which runs that Java and throws where Java throws, before any later task |
| a cast (`(String) map.get(k)`) | checked: a value of another class fails as Java's ClassCastException does |
| a `double` | written into text, or passed where its type is not declared a double (an `Object`, a `Number` result): glue, for JSON does not keep Java's form (`3.0` comes back as `3`); passed to a `double` parameter, as it is |
| narrowing and truncating (`d.intValue()`, `n.byteValue()`) | glue |
| `equals` across classes (`zone.equals("EU")` on an enum, `Objects.equals(2, 2.0)`) | false where both classes are known, glue where only the running code knows them |
| a static final field | read when compiling only if it cannot change (text, numbers, enums, immutable lists and maps, records of those, task stubs); a map filled after start is read when the code runs |
| text in the definition (`${...}` in a constant, a throw message) | escaped (`$${`), so the server reads it as text |
| a value written into text | only types the server writes as Java does (strings, numbers, booleans, plain enums, lists and maps of those); a record (`Order[id=1]`), a float, a date, an enum with its own `toString`: glue |
| `==` on strings or boxed numbers, `long` arithmetic, locale-dependent text (`toUpperCase()`) | glue |
| a record with logic in its constructor or accessors, or Jackson annotations other than a name | glue |
| an exception Java throws | glue reproduces it; the workflow fails with the native reason |
| a task that fails | the server says `Task <id> failed with status...`; `WorkflowHandle` tells it as native does, `task <ref> FAILED: <reason>` (the UI keeps the server's text) |
| a native output drops null fields | the compiled output keeps them; the value the client decodes is the same |
| reference names | unique across the definition: a task called in two arms is `x` in one and `x_2` in the other, where a native run names the one it took `x`; a failure is told with the run's own numbering, as native tells it. Names a path would misread (a `.`, `workflow`, `env`) and the compiler's own cases (`throw`, `return`, `fail`) are never refs |

## Glue

A glue task runs the workflow method on a host from the top. Each call the execution already made
returns its recorded output (matched by its line, the method it invokes there, and how many times that
call was made on this path: not the bytecode index, which an agent instrumenting classes moves),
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
- A definition the server refuses does not keep the host's others from being registered: they are
  registered one by one, and the host logs which the server refused and why.
- Compiling a name and version already registered as a native workflow is refused: give the compiled
  workflow a new version (a native execution restarted later would otherwise run the compiled
  definition). Only compiled workflows pay for this check; native registration is unchanged.
- The host polls the glue type, the `@WorkerTask`s as before, and still the native code type, so native
  executions of an earlier registration finish.
- `Conductor.definitions(Class)` shows the compiled definition.

## Not compiled yet (refused, with the line)

Loops that call tasks; `forEach`, `repeatUntil`, `doWhile`; `async`, `join`, `fanOut`; try/catch or
finally around calls; a call inside a catch block or a finally block; a catch block that returns, jumps out of its
try, or throws anything but the exception it caught; a loop or a try block that can reach a fresh list a record, a list or a map holds
(it loads the list, a value that may hold it, or `this` while a field holds it); signals, updates, queries, `@Variable`, `awaitCondition`; `once`, `now`,
`random`; human and external waits (their result is an `Optional`); helpers that call tasks; lambdas kept
as data and called later, or run by Java code (`Optional.map(n -> tasks.x(n))`, `Function f = tasks::x`);
two calls of one method on one line that Java chooses between (a glue task tells calls apart by line and
method); a call made a different number of times on the paths that meet before it; a list changed after
a record, a list or a map holds it, with or without a decision before the change; a list passed to Java
code (a method, a lambda Java runs, a constructor) after a record, a list or a map holds it, or inside a
list or map passed to Java while a record or another collection also holds it; `switchOn` arms that return a list a
record holds, a different one on each arm; a call inside a lambda right after a decision only Java
makes. Of the 48 example workflows, 18 compile today (`CompileReportTest` prints the list and every
refusal).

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
- `compiled.fuzz.CompiledFuzzTest` (harness, `./gradlew :harness:compiledFuzz -PfuzzSeed=N`): random
  programs (calls, decisions of every kind, int and double arithmetic, text, nulls, enums, records, early
  returns, throws), each run native and compiled with typed inputs and with raw JSON from another
  client, compared on the outcome and on every task's input as its worker decodes it. Each seed's
  sources, compiled definitions and report are in `build/fuzz/seed-<seed>`.
- `compiled.AdversarialTest` (harness, `:harness:compiledFuzz`): 60 cases written to break the compiler
  (short-circuits, `$` in text, number forms, equality across classes, casts, names, aliasing, lambdas,
  static state, crashes); each matches native, or is refused at start.
