# AGENTS.md

Instructions for coding agents working in this repository.

## Native workflows: the specs are the authority

Native (code) workflows are specified before they are built. Never deviate from the specs, and
consult them before every change to how a native workflow runs, is recorded or is drawn.

The specs:

- `conductor/specs/native-workflows/`: the execution model (`01-execution-model.md`), the protocol
  and its lowering table, what each SDK call emits (`02-protocol.md`), the server and UI changes
  (`03-server-changes.md`), the engine state (`07-engine-state.md`).
- `conductor/specs/native-workflows/spec/`: the TLA+ model (`NativeProtocol.tla`, the `MC_N*`
  models) and its promises (`AsIfRunOnce`, `JoinWaitsForLanes`, `SequenceOrder`, ...), and the
  checkers: `check.py` (model checking), `check_runs.py` and `check_paths.py` (real executions
  against the promises and the paths rules, such as P4: each lane's entries stay in one fork
  branch), `check_drawing.py` (plain ifs, switches and loops are code: the run is the calls, in
  order), `kitchensink_spec.py`.
- `java-sdk/design/native-workflows/`: the SDK design, its "Plain Java is code" rule, and
  `determinism.md`.

How to work:

1. Before changing behaviour, find the rule in the specs that covers it, and implement exactly that.
2. When nothing covers it, or the behaviour wanted contradicts a rule, stop: propose the change to
   the spec first, and code it only once the spec says it. Never invent a shape (a task layout, a
   join form, a loop lowering) to make a diagram or a list look right.
3. What the specs do not allow is refused with a clear error, not accepted by a fallback.
4. Prove each change with the checkers, not only with screenshots: `check_paths.py` and
   `check_runs.py` on the executions it produced, `check.py` for protocol changes and
   `check_drawing.py` for drawing changes. Report what they print.
