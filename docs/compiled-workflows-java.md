# The compiled workflow language: the Java binding (Beta)

<!-- Generated from conductor-client/src/main/resources/org/conductoross/conductor/sdk/internal/compiled/language.json. Edit that file, then run: ./gradlew :conductor-client:compiledLanguageDoc -->

Binding version 1, of the specification version 1. The guide to compiled workflows is [Compiled workflows](compiled-workflows.md).

The language itself is defined without Java in [the specification](compiled-workflows-spec.md). This page is its Java binding: the Java a compiled workflow (`@Workflow(compiled = true)`, Beta) may contain, and what each is. The compiler reads it from `language.json`, the file this page is generated from, and accepts nothing else: an instruction, a call, a type or a step that no rule below admits is refused when the host starts, with the line it is on. Each rule is read as the constructs of the specification it names (**Is read as**), by their ids there; the compiler reads the specification too, and a rule is in force only for constructs it has.

The compiler reads a workflow method from its class file, so each rule names what it admits as the class file has it: JVM instructions, the methods that are called, the classes that are made. Each rule also shows the Java that produces it, what it becomes on the server, the conditions it is admitted under, and how it fails when the workflow runs.

A rule admits a construct; its conditions narrow it. A construct that meets a rule but not its conditions is refused too. Nothing is run as Java to make up for a missing rule.

What Java computes from constants alone (a local variable set to a constant, arithmetic on constants, an `if` on a constant, a loop that ends on constants, a lambda called where it is written) is computed when the workflow is compiled, and what is left is the program. A division of constants by zero is left in the program, and fails when the run reaches it. Beside the limits of [the Conductor binding](compiled-workflows-conductor.md), the Java binding does not translate: a loop on constants whose body calls a step; the task of `forEach` given as a lambda, not a reference to a task method; and an operation on constants other than a division that has no result.

## Terms

- **constant**: A value the compiler knows when it compiles: a literal, an enum constant, or the result of a rule applied to constants only. The compiler computes with constants itself, as the JVM would.
- **run-time value**: A value known only when the workflow runs: the workflow's input, the result of a step, or the result of a rule applied to at least one run-time value. It lives on the server; the compiler writes where it is read from.
- **plain record**: A record that holds exactly what it is given: the compiler-made constructor and accessors, no other method named like a getter, and no Jackson annotation on it, its components or what it implements.
- **plain enum**: An enum whose text is its name: no `toString` of its own, on the enum or on a constant, and no Jackson annotation.
- **task method**: A method annotated `@WorkerTask`, called through a task stub: the object `Conductor.tasks(...)` returns, held in a field of the workflow object.
- **step**: A call that becomes a task of the workflow's definition: a task method, or one of the SDK calls of the Steps section.
- **site**: The class, method and line of the code a rule was applied to, written `Class.method:line`. Refusals and run-time failures name it.

## 1. The workflow

### `program.method`

- **You write:** `@Workflow(name = "...", compiled = true)` on a method
- **Is read as:** `stmt:workflow`, `check:variables`, `check:types`, `check:operations`, `check:order`, `check:branches`, `check:return`
- **On the server:** One workflow definition, registered when the host starts. Its `metadata.compiled` holds this specification's version and a hash of the code.
- **Admitted when:**
  - the class has no signal, update or query handler and no `@Variable` field
  - the method contains no `try` block (`try`, `catch`, `finally`, try-with-resources)
  - every instruction of the method, and of each lambda it gives to a step, is admitted by a rule of this specification
  - a step is called from the method itself or from such a lambda, not from another method of the class

## 2. Value types

The types a value that comes from outside the workflow may be declared with: the workflow's input, a step's result, and each part of them. The server checks every such value against its declared type where it arrives and fails the workflow there when it does not fit: `<where>: expected <type>, got <kind> (<site>)`.

### `type.text`

- **You write:** `String`
- **Is read as:** `type:text`
- **On the server:** A JSON string.
- **Types:** `java.lang.String`

### `type.number`

- **You write:** `int`, `long`, `double` and their boxes
- **Is read as:** `type:int`, `type:long`, `type:double`, `type:nullable`
- **On the server:** A JSON number: whole and in range for `int` and `long`.
- **Types:** `int`, `long`, `double`, `java.lang.Integer`, `java.lang.Long`, `java.lang.Double`

### `type.boolean`

- **You write:** `boolean`, `Boolean`
- **Is read as:** `type:bool`, `type:nullable`
- **On the server:** A JSON boolean.
- **Types:** `boolean`, `java.lang.Boolean`

### `type.char`

- **You write:** `char`, `Character`
- **Is read as:** `type:char`, `type:nullable`
- **On the server:** A JSON string of one character.
- **Types:** `char`, `java.lang.Character`

### `type.enum`

- **You write:** an enum
- **Is read as:** `type:enum`
- **On the server:** A JSON string that is the name of one of its constants.
- **Admitted when:**
  - the enum is a plain enum

### `type.record`

- **You write:** a record
- **Is read as:** `type:record`
- **On the server:** A JSON object with the record's components.
- **Admitted when:**
  - the record is a plain record
  - each component has a value type

### `type.list`

- **You write:** `List<T>`
- **Is read as:** `type:list`
- **On the server:** A JSON array whose elements are checked as `T`.
- **Types:** `java.util.List`

### `type.map`

- **You write:** `Map<String, T>`
- **Is read as:** `type:map`
- **On the server:** A JSON object whose values are checked as `T`.
- **Admitted when:**
  - the keys are `String`
- **Types:** `java.util.Map`

### `type.any`

- **You write:** `Object`, a type variable, a wildcard
- **Is read as:** `type:any`
- **On the server:** Any JSON value, not checked.
- **Admitted when:**
  - the value is passed along to a step, returned, compared with `null`, or cast by `cast.checked`; any other rule that reads it is refused
- **Types:** `java.lang.Object`

## 3. Literals and local variables

### `value.literal`

- **You write:** a literal: `42`, `7L`, `1.5`, `"text"`, `'c'`, `true`, `null`, `Order.class`
- **Is read as:** `expr:constant`
- **On the server:** A constant.
- **Instructions:** `ACONST_NULL`, `ICONST_M1`, `ICONST_0`, `ICONST_1`, `ICONST_2`, `ICONST_3`, `ICONST_4`, `ICONST_5`, `LCONST_0`, `LCONST_1`, `DCONST_0`, `DCONST_1`, `BIPUSH`, `SIPUSH`, `LDC`
- **Constants:** `String`, `int`, `long`, `double`, `class`

### `value.local`

- **You write:** a parameter or a local variable, read and assigned; `i++`, `i += 2`
- **Is read as:** `expr:variable`, `stmt:let`
- **On the server:** Nothing of its own: the compiler follows the value to where it is used.
- **Instructions:** `ILOAD`, `LLOAD`, `DLOAD`, `ALOAD`, `ISTORE`, `LSTORE`, `DSTORE`, `ASTORE`, `IINC`

### `value.stack`

- **You write:** nothing of its own: javac writes these for `new`, for a result that is not used, and for `a = b = c`
- **Is read as:** `expr:variable`
- **On the server:** Nothing.
- **Instructions:** `POP`, `POP2`, `DUP`, `DUP2`

## 4. Numbers

### `number.int`

- **You write:** `+ - * / %`, unary `-`, `& | ^ << >> >>>` on `int`; `& | ^` on `boolean`
- **Is read as:** `op:int.add`, `op:int.sub`, `op:int.mul`, `op:int.div`, `op:int.rem`, `op:int.neg`, `op:int.and`, `op:int.or`, `op:int.xor`, `op:int.shl`, `op:int.shr`, `op:int.ushr`, `op:char.code`, `op:bool.and`, `op:bool.or`, `op:bool.xor`
- **On the server:** JavaScript that gives Java's result: 32-bit, wrapping on overflow, `/` and `%` rounding toward zero.
- **Fails:** `/` or `%` by zero fails the workflow: `ArithmeticException: / by zero (<site>)`.
- **Instructions:** `IADD`, `ISUB`, `IMUL`, `IDIV`, `IREM`, `INEG`, `IAND`, `IOR`, `IXOR`, `ISHL`, `ISHR`, `IUSHR`

### `number.double`

- **You write:** `+ - * / %`, unary `-` on `double`; an `int` used as a `double`; `< <= > >= == !=` on `double`
- **Is read as:** `op:double.add`, `op:double.sub`, `op:double.mul`, `op:double.div`, `op:double.rem`, `op:double.neg`, `op:int.toDouble`, `op:double.lt`, `op:double.le`, `op:double.gt`, `op:double.ge`, `op:double.eq`
- **On the server:** JavaScript numbers, which are Java's doubles.
- **Admitted when:**
  - a `double` computed from run-time values is only compared: it is not given to a step, returned, or written into text
- **Instructions:** `DADD`, `DSUB`, `DMUL`, `DDIV`, `DREM`, `DNEG`, `I2D`, `DCMPL`, `DCMPG`

### `number.constant`

- **You write:** `+ - * / %`, unary `-` and comparisons on `long`; the casts `(long)`, `(int)`, `(char)`, `(double)` between `int`, `long`, `char` and `double`
- **Is read as:** `type:long`, `front:constants`
- **On the server:** A constant: the compiler computes it.
- **Admitted when:**
  - every operand is a constant
- **Instructions:** `LADD`, `LSUB`, `LMUL`, `LDIV`, `LREM`, `LNEG`, `LCMP`, `I2L`, `L2I`, `I2C`, `L2D`, `D2I`, `D2L`

## 5. Decisions, loops and ends

### `flow.branch`

- **You write:** `if`/`else`, `?:`, `&&`, `||`, `!`; `switch` on an `int`, a `String` or an enum; `== != < <= > >=` on `int`; `==` and `!=` with `null` and between enum constants; `for`, `while`, `do`
- **Is read as:** `stmt:if`, `stmt:switch`, `expr:choice`, `op:bool.not`, `op:int.lt`, `op:int.le`, `op:int.gt`, `op:int.ge`, `op:eq.int`, `op:eq.bool`, `op:eq.char`, `op:eq.enum`, `op:isnull`, `front:constants`
- **On the server:** A decision on constants is taken by the compiler. A decision on run-time values that only chooses a value is computed in JavaScript, in an `INLINE` task. One whose arms call steps, return or throw is a `SWITCH` whose JavaScript gives the arm, with the code of each arm in its case.
- **Admitted when:**
  - a loop decides on constants only, its end and every decision inside it: each turn is decided when the workflow is compiled, and the loop's body is written once per turn
  - a loop's body calls no step and no lambda that calls one (`forEach` and `fanOut` are the loops over steps)
  - the values of a `switch` are an `int`, a `char`, a `String` or a plain enum
  - a value that `?:`, `&&` or `||` chooses, with no step in its arms, is text, a number, a boolean, a `char` or a plain enum. A list or a map is not chosen that way (assign it in the arms of an `if`), nor built in the same expression from a value chosen that way (give that value a variable of its own first)
- **Instructions:** `IFEQ`, `IFNE`, `IFLT`, `IFGE`, `IFGT`, `IFLE`, `IF_ICMPEQ`, `IF_ICMPNE`, `IF_ICMPLT`, `IF_ICMPGE`, `IF_ICMPGT`, `IF_ICMPLE`, `IF_ACMPEQ`, `IF_ACMPNE`, `IFNULL`, `IFNONNULL`, `GOTO`, `TABLESWITCH`, `LOOKUPSWITCH`

### `flow.return`

- **You write:** `return value`
- **Is read as:** `stmt:return`
- **On the server:** The workflow's output. A `return` inside a decision is a `TERMINATE` with status `COMPLETED` and that output.
- **Admitted when:**
  - the workflow method returns a value: it is not `void`
  - the value returned has a form on the server: a constant, a run-time value, or a record, list or map of them
- **Instructions:** `IRETURN`, `LRETURN`, `DRETURN`, `ARETURN`

### `flow.throw`

- **You write:** `throw new IllegalStateException("why")`, with one of the exception classes below
- **Is read as:** `stmt:fail`
- **On the server:** A `TERMINATE` with status `FAILED`. The reason is `<class name>: <message>`, as a native run gives it; for `WorkflowFailedException` it is the message alone.
- **Admitted when:**
  - the exception is made with `new` by the workflow method, with a message that is text: a constant, a run-time value, or text built by the Text rules
- **Instructions:** `ATHROW`
- **Constructors:** `new IllegalStateException(String)`, `new IllegalArgumentException(String)`, `new RuntimeException(String)`, `new UnsupportedOperationException(String)`, `new WorkflowFailedException(String)`, `new MatchException(String, Throwable)`

## 6. Fields, casts and objects

An instruction that names a class, a field, a method or a call site is admitted only when a rule admits what it names.

### `member.instruction`

- **You write:** a call, `new`, a field read, a cast, a lambda, `+` on text
- **Is read as:** `expr:operation`, `expr:field`, `expr:make`, `expr:text`
- **On the server:** What the rule for the named class, field, method or call site says.
- **Admitted when:**
  - a rule of this specification admits what the instruction names
- **Instructions:** `INVOKEVIRTUAL`, `INVOKESTATIC`, `INVOKEINTERFACE`, `INVOKESPECIAL`, `INVOKEDYNAMIC`, `NEW`, `GETFIELD`, `GETSTATIC`, `CHECKCAST`, `ANEWARRAY`, `AASTORE`, `IALOAD`

### `field.stub`

- **You write:** `tasks`, a field of the workflow object that holds a task stub
- **Is read as:** `step:task`
- **On the server:** Nothing: it names the tasks that are called.
- **Admitted when:**
  - the field holds a task stub; no other field of the workflow object, and no field of another object, is read
  - no field is assigned

### `field.enum`

- **You write:** `Tier.GOLD`, an enum constant
- **Is read as:** `expr:constant`, `type:enum`
- **On the server:** A constant: its name.

### `field.switch-table`

- **You write:** nothing of its own: the table javac makes for a `switch` on an enum
- **Is read as:** `stmt:switch`
- **On the server:** A constant.

### `cast.known`

- **You write:** a cast javac writes around a generic call, or one to the type the value already has
- **Is read as:** `check:types`
- **On the server:** Nothing.
- **Admitted when:**
  - the value is a constant, or its declared type already is the type cast to

### `cast.checked`

- **You write:** `(String) value`, `(Boolean) value`
- **Is read as:** `op:as.text`, `op:as.bool`
- **On the server:** A check on the server that the value is a string, or a boolean.
- **Admitted when:**
  - the cast is to `String` or `Boolean`
- **Fails:** A value of another kind fails the workflow: `ClassCastException: not a String (<site>)`.

### `new.record`

- **You write:** `new Receipt(order.id(), total)`
- **Is read as:** `expr:make`, `type:record`
- **On the server:** A JSON object with the record's components. A component that is null is left out, as the SDK writes a record.
- **Admitted when:**
  - the record is a plain record
  - each argument has a form on the server

## 7. Calls

A call is admitted when it is a task method, an accessor of a plain record, a method of a plain enum named below, a lambda or a branch the code made, one of the JDK methods listed here, or a step of the next section. A call of any other method, the workflow class's own methods included, is refused.

### `call.task`

- **You write:** `tasks.charge(order)`
- **Is read as:** `step:task`, `stmt:step`
- **On the server:** A `SIMPLE` task named as the `@WorkerTask`, its input the arguments by parameter name, its options those of `@Task`. The result is read from the task's output.
- **Admitted when:**
  - the method is a task method
  - each argument has a form on the server
- **Fails:** A task that fails, after its retries, fails the workflow with the task's reason.

### `call.record`

- **You write:** `order.id()`
- **Is read as:** `expr:field`
- **On the server:** The component, read where the record is on the server.
- **Admitted when:**
  - the record is a plain record
- **Fails:** Reading a component of a record that is null fails the workflow: `NullPointerException: <where> is null (<site>)`.

### `call.enum.constant`

- **You write:** `Tier.GOLD.name()`, `.toString()`, `.ordinal()`
- **Is read as:** `front:constants`
- **On the server:** A constant.
- **Admitted when:**
  - the enum is a plain enum

### `call.enum.value`

- **You write:** `tier.name()`, `.toString()` on a run-time value; `.ordinal()` only as javac writes it for a `switch` on an enum
- **Is read as:** `op:enum.name`, `stmt:switch`
- **On the server:** The value itself for `name()` and `toString()`. A `switch` on the enum is a `switch` on the value itself.
- **Admitted when:**
  - the enum is a plain enum
  - `ordinal`: its result is read only as the key of a `switch`, directly or through the table javac makes for one (`field.switch-table`)
- **Fails:** On null: `NullPointerException` with the site.

### `call.enum.equals`

- **You write:** `tier.equals(Tier.GOLD)`
- **Is read as:** `op:eq.enum`
- **On the server:** `===` on the names; `false` for a value that is not of this enum.
- **Admitted when:**
  - the enum is a plain enum
  - the class of the argument is known when the workflow is compiled
- **Fails:** On a null receiver: `NullPointerException` with the site.

### `call.lambda`

- **You write:** `body.get()` on a lambda the workflow method made
- **Is read as:** `front:inline`
- **On the server:** The lambda's code, compiled where it is called.
- **Admitted when:**
  - the lambda was made by the workflow method

### `call.branch`

- **You write:** `branch.resultNow()` on a branch `async` started
- **Is read as:** `stmt:fork`
- **On the server:** The value the branch's code ended with.
- **Admitted when:**
  - `join` has waited for the branch

### `call.text`

- **You write:** `s.isEmpty()`, `s.length()`, `s.equals(t)`, `s.startsWith(t)`, `s.endsWith(t)`, `s.contains(t)`, `String.valueOf(x)`
- **Is read as:** `op:text.isEmpty`, `op:text.length`, `op:eq.text`, `op:text.startsWith`, `op:text.endsWith`, `op:text.contains`, `expr:text`
- **On the server:** JavaScript with Java's result: `length` counts UTF-16 units.
- **Admitted when:**
  - `equals`: the class of the argument is known when the workflow is compiled; text is equal only to text
  - `String.valueOf(Object)`: the value is one that may be written into text (see `text.concat`)
- **Fails:** On a null receiver or a null argument where Java throws: `NullPointerException` with the site.
- **Methods, on run-time values and on constants:** `String.isEmpty()`, `String.length()`, `String.equals(Object)`, `String.startsWith(String)`, `String.endsWith(String)`, `String.contains(CharSequence)`, `String.valueOf(int)`, `String.valueOf(boolean)`, `String.valueOf(char)`, `String.valueOf(Object)`

### `call.text.switch`

- **You write:** nothing of its own: `s.hashCode()` as javac writes it for a `switch` on a `String`
- **Is read as:** `stmt:switch`
- **On the server:** A `switch` on the text itself: the hash only finds the case sooner, and each case compares the text with its constant.
- **Admitted when:**
  - the hash is read only as the key of a switch, and every case of that switch begins by comparing the same text with `equals` to a constant of that hash
- **Fails:** On null: `NullPointerException` with the site.

### `call.box`

- **You write:** nothing of its own: javac writes these where a primitive is used as its box, or a box as its primitive
- **Is read as:** `type:nullable`, `op:need`
- **On the server:** The same value.
- **Fails:** Unboxing null: `NullPointerException` with the site.
- **Methods, on run-time values and on constants:** `Integer.valueOf(int)`, `Integer.intValue()`, `Long.valueOf(long)`, `Long.longValue()`, `Double.valueOf(double)`, `Double.doubleValue()`, `Boolean.valueOf(boolean)`, `Boolean.booleanValue()`, `Character.valueOf(char)`, `Character.charValue()`

### `call.list`

- **You write:** `List.of(a, b)`, `list.size()`, `list.isEmpty()`, `list.get(0)`
- **Is read as:** `expr:make`, `op:list.size`, `op:list.isEmpty`, `op:list.at`, `op:need`
- **On the server:** A JSON array for `List.of`; the array's length; the element at the index.
- **Admitted when:**
  - `get`: the index is a constant, 0 or more
  - `List.of`: the fixed-argument forms, not the one that takes an array
- **Fails:** On a null list: `NullPointerException`. An index past the end: `IndexOutOfBoundsException: index <i>, size <n>`. `List.of` with a null element: `NullPointerException`. Each with the site.
- **Methods, on run-time values and on constants:** `List.of(*)`, `List.size()`, `List.isEmpty()`, `List.get(int)`

### `call.map`

- **You write:** `Map.of("key", value)`, `map.get("key")`
- **Is read as:** `expr:make`, `op:map.get`, `op:need`
- **On the server:** A JSON object for `Map.of`; the value at the key, null when the map has no such key.
- **Admitted when:**
  - the keys are `String` constants, each once
  - `Map.of`: the fixed-argument forms
- **Fails:** On a null map, or `Map.of` with a null value: `NullPointerException` with the site.
- **Methods, on run-time values and on constants:** `Map.of(*)`, `Map.get(Object)`

### `call.objects`

- **You write:** `Objects.equals(a, b)`, `Objects.requireNonNull(x)`, `Objects.requireNonNull(x, "message")`
- **Is read as:** `op:eq.int`, `op:eq.bool`, `op:eq.char`, `op:eq.text`, `op:eq.enum`, `op:need`
- **On the server:** JavaScript with Java's result for `equals`; a check that the value is not null for `requireNonNull`.
- **Admitted when:**
  - `equals`: both values are text, `int`s, booleans, `char`s or plain enums (or the boxes of these), each of a class known when the workflow is compiled
  - `requireNonNull`: the message is a `String` constant
- **Fails:** `requireNonNull` on null: `NullPointerException`, with the message when one is given, and the site.
- **Methods, on run-time values and on constants:** `Objects.equals(Object, Object)`, `Objects.requireNonNull(Object)`, `Objects.requireNonNull(Object, String)`

### `call.constant`

- **You write:** `Duration.ofSeconds(30)`, `Set.of("a", "b").contains("a")`, `String.join(",", List.of("a", "b"))`, `"abc".hashCode()`
- **Is read as:** `front:constants`
- **On the server:** A constant: the compiler calls the JDK's method. Each gives the same result on every JVM.
- **Admitted when:**
  - the receiver and every argument are constants
  - the result does not depend on the order a `Set` or a `Map` iterates in
- **Methods, on constants only:** `Duration.ofMillis(long)`, `Duration.ofSeconds(long)`, `Duration.ofMinutes(long)`, `Duration.ofHours(long)`, `Duration.ofDays(long)`, `Set.of(*)`, `Set.contains(Object)`, `String.join(CharSequence, Iterable)`, `String.hashCode()`

## 8. Text and lambdas

### `text.concat`

- **You write:** `"order " + order.id() + " x" + count`
- **Is read as:** `expr:text`
- **On the server:** Text with the values in their places, written as Java writes them; a part that is null is written as `null`. Text with a run-time value in it is a template the server fills in, or is built in JavaScript in an `INLINE` task where a template would not write it as Java does.
- **Admitted when:**
  - each part is text, an `int`, a `long`, a `boolean`, a `char` or a plain enum
  - a `double`, a list, a map, a record and a value of type `Object` are not written into text: the server does not write them as Java does
- **Call sites:** `StringConcatFactory.makeConcatWithConstants`

### `lambda`

- **You write:** `() -> tasks.audit(order)`, `tasks::pack`, `Billing::charge`
- **Is read as:** `front:inline`
- **On the server:** Nothing of its own: the step it is given to says what its code becomes.
- **Admitted when:**
  - it is a case of `switchOn`, a branch of `async`, the body of `fanOut`, the task of `forEach`, or the workflow method that `child` or `startWorkflow` names
  - it is not given to any other method, and not called by code that is not the workflow method's
- **Call sites:** `LambdaMetafactory.metafactory`, `LambdaMetafactory.altMetafactory`

## 9. Steps

The SDK calls that become tasks. A builder's methods run when the workflow is compiled; the call that ends the builder becomes the task.

### `step.task`

- **You write:** `task("name").input("key", value).as(Result.class)`
- **Is read as:** `step:task`, `stmt:step`
- **On the server:** A `SIMPLE` task with that name; a `DYNAMIC` task when the name is built from run-time values.
- **Fails:** A task that fails, after its retries, fails the workflow with the task's reason.
- **SDK methods:** `Conductor.task(String)`, `TaskCall.input(String, Object)`, `TaskCall.ref(String)`, `TaskCall.as(Class)`, `TaskCall.asMap()`

### `step.http`

- **You write:** `http("ref").get(url).header("k", "v").as(Reply.class)`
- **Is read as:** `step:http`, `stmt:step`
- **On the server:** An `HTTP` task. The result is the response's body.
- **Fails:** A response that is not a success, after the retries, fails the workflow.
- **SDK methods:** `Conductor.http(String)`, `HttpCall.get(String)`, `HttpCall.post(String)`, `HttpCall.header(String, String)`, `HttpCall.body(Object)`, `HttpCall.retries(int, Duration)`, `HttpCall.as(Class)`, `HttpCall.asJson()`

### `step.llm`

- **You write:** `llm("ref").model("provider:model").system(text).prompt(text).as(Reply.class)`
- **Is read as:** `step:llm`, `stmt:step`
- **On the server:** An `LLM_CHAT_COMPLETE` task.
- **SDK methods:** `Conductor.llm(String)`, `LlmCall.model(String)`, `LlmCall.system(String)`, `LlmCall.prompt(String)`, `LlmCall.retries(int, Duration)`, `LlmCall.as(Class)`

### `step.child`

- **You write:** `child(Billing::charge, order)`
- **Is read as:** `step:child`, `stmt:step`
- **On the server:** A `SUB_WORKFLOW` task that runs the named workflow and gives its output.
- **Admitted when:**
  - the workflow is named by a method reference to its workflow method, with one argument
- **Fails:** A child that fails fails the workflow.
- **SDK methods:** `Conductor.child(Functions.Fn1, Object)`

### `step.start`

- **You write:** `startWorkflow(Audit::record, entry)`, `startWorkflow("name", 1, Map.of(...))`
- **Is read as:** `step:start`
- **On the server:** A `START_WORKFLOW` task: the workflow is started and not waited for.
- **SDK methods:** `Conductor.startWorkflow(Functions.Fn1, Object)`, `Conductor.startWorkflow(String, int, Map)`

### `step.sleep`

- **You write:** `sleep(Duration.ofMinutes(5))`
- **Is read as:** `step:sleep`
- **On the server:** A `WAIT` task with that duration.
- **Admitted when:**
  - the duration is a constant
- **SDK methods:** `Conductor.sleep(Duration)`

### `step.switch`

- **You write:** `switchOn("route", order.tier()).when(Tier.GOLD, () -> ...).otherwise(() -> ...).get()`
- **Is read as:** `stmt:switch`
- **On the server:** A `SWITCH` task on the value, with a case per `when` and the default case for `otherwise`.
- **Admitted when:**
  - each case is a lambda or a method reference written there
  - the value is text, an `int`, a `boolean`, a `char` or a plain enum
- **SDK methods:** `Conductor.switchOn(String, Object)`, `Conductor.SwitchStart.when(Object, Functions.CaseBody)`, `Conductor.Switch.when(Object, Functions.CaseBody)`, `Conductor.Switch.otherwise(Functions.CaseBody)`, `Conductor.Switch.get()`

### `step.fork`

- **You write:** `var a = async(() -> tasks.x(o)); var b = async(() -> tasks.y(o)); join(a, b); a.resultNow()`
- **Is read as:** `stmt:fork`, `check:branches`
- **On the server:** A `FORK_JOIN` with a lane per branch, then a `JOIN` on the last task of each lane.
- **Admitted when:**
  - `join` names exactly the branches `async` started since the last `join`, and nothing else happens between the first `async` and its `join`
  - a branch is read with `resultNow()` after `join`, and is not passed on
  - a branch does not always end the workflow
- **Fails:** A task that fails in a branch ends the workflow at once, with that task's reason; a native run waits for the other branches first.
- **SDK methods:** `Conductor.async(Supplier)`, `Conductor.join(Future[])`

### `step.fanout`

- **You write:** `fanOut(order.skus(), sku -> tasks.reserve(sku))`
- **Is read as:** `stmt:all`
- **On the server:** A `FORK_JOIN_DYNAMIC` with one task per item, then a `JOIN`. The result is the list of the tasks' results, in the items' order.
- **Admitted when:**
  - the body is a lambda or a method reference written there
  - the body is one call of a task method, given the item as it is, and returns that call's result
- **Fails:** On a null list: `NullPointerException` with the site. A task that fails ends the workflow at once; a native run waits for the other items first.
- **SDK methods:** `Conductor.fanOut(List, Function)`, `Conductor.fanOut(String, List, Function)`

### `step.foreach`

- **You write:** `forEach(order.skus(), tasks::pack)`
- **Is read as:** `stmt:each`
- **On the server:** A `DO_WHILE` that runs the task once per item, in turn. The result is the list of the task's results, in the items' order.
- **Admitted when:**
  - the task is a method reference to a task method with one parameter
- **Fails:** On a null list: `NullPointerException` with the site. A task that fails ends the workflow at once; a native run finishes the loop first.
- **SDK methods:** `Conductor.forEach(List, Functions.TaskOf)`, `Conductor.forEach(String, List, Functions.TaskOf)`

### `step.workflow-id`

- **You write:** `workflowId()`
- **Is read as:** `expr:run.id`
- **On the server:** The id of the running workflow.
- **SDK methods:** `Conductor.workflowId()`

