# The compiled workflow language: the Conductor binding (Beta)

[The specification](compiled-workflows-spec.md) defines the language and what a program means. This
page says how a Conductor server runs a program: what the translation does not express, and where a
run on the server departs from section 4 of the specification. [The Java
binding](compiled-workflows-java.md) says which Java is read as each construct.

## What a program becomes

Each step is a task of the definition, and what the program computes between steps is a script the
server evaluates. A decision is a `SWITCH`, `each` a `DO_WHILE`, `fork` a `FORK_JOIN` and a `JOIN`,
`all` a `FORK_JOIN_DYNAMIC`. An operation that can fail is checked on the path that reaches it,
before the next step; a check that fails ends the run with a `TERMINATE` and the failure's reason.
[How a method is compiled](../design/native-workflows/compiled.md) has the definition each construct
becomes.

## What is not translated

A valid program the translation cannot express is refused, with the place in the program and the
reason. These are:

| A valid program that | Why it is not translated |
|---|---|
| passes on a `double` it computed | the server writes a whole one as `3`, where the program's text has `3.0` |
| chooses a list, a map or a record with `( ? : )` | the server has no place to keep the chosen value |
| reads a list at an index known only when it runs | not done yet |
| builds a value from the item, or computes one that can fail, in the body of `each` or `all` | each item's task is given the item as it is |
| returns nothing | not done yet |

A front end can add limits of its own, which its binding lists.

## Where a run departs from the specification

| Where | The specification | The server |
|---|---|---|
| A failure among things done at once | each runs to its end, and the failure of the one written first is the run's | ends the run at the first failure it sees, and cancels the steps still waiting |
| The words of a failure | its kind, and where | the words the front end wrote when it compiled the program (for Java, the exception's name and the line) |

On the server, a failure among things done at once is one of these: a step answered with a failure,
a `fail` reached, or a failed computation that its branch reaches before a later step of its own.
The server sees them in the order they happen, and two steps that fail in the same moment in an
order of its own. What a branch computes after its last step is checked once the branches are
joined, branch by branch in the order written.

So a run with more than one failure at once fails on the server, with the reason of one of them,
and the server asks no step the specification does not ask. Which reason depends on when the
answers came as well as on the answers. The server ends such a run early so that work nobody will
use is not done.

Everywhere else a run on the server is the run of section 4: the same steps with the same inputs,
and the same output or the same failure.

## Beside a native Java run

The same Java method can also run as a native workflow, which the server replays as Java. A native
run departs from the specification elsewhere:

| Where | The specification | A native Java run |
|---|---|---|
| A value from outside that is not of its type | the run fails there | converts some values (`"7"` to `7`, a missing `int` to `0`) and goes on |
| A failure in `each` | the run ends there | asks for the items after it, then fails |
| The words of a fault | its kind, and where | the JVM's own message |

For an input and answers that are of their types, a native run and a compiled run of one method:

1. complete with the same output and the same steps with the same inputs, whatever order the answers
   came in;
2. fail for the same reason after the same steps, where nothing is done at once (in `each`, the
   native run has also asked for the items after the one that failed);
3. both fail where things done at once fail, each with the reason of one of the failures: the one
   written first in Java, the first the server sees on the server.

[Compiled workflows](compiled-workflows.md#differences-from-a-native-run) says the same for a user.
