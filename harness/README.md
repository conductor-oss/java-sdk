# Java SDK Harness

Two harnesses: the worker harness, and the [native workflow harness](#native-workflow-harness).

The worker harness is a self-feeding worker harness that runs indefinitely. On startup it registers five simulated tasks (`java_worker_0` through `java_worker_4`) and the `java_simulated_tasks_workflow`, then runs two background services:

- **WorkflowGovernor** -- starts a configurable number of `java_simulated_tasks_workflow` instances per second (default 2), indefinitely.
- **SimulatedTaskWorkers** -- five task handlers, each with a codename and a default sleep duration. Each worker supports configurable delay types, failure simulation, and output generation via task input parameters. The workflow chains them in sequence: quickpulse (1s) → whisperlink (2s) → shadowfetch (3s) → ironforge (4s) → deepcrawl (5s).

All resource names use a `java_` prefix so multiple SDK harnesses (C#, Python, Go, etc.) can coexist on the same cluster.

## Native workflow harness

Besides the worker harness below, this module checks the SDK's native workflows (`@Workflow`
methods). Its packages:

| Package | What it checks |
|---|---|
| `conformance` | 160 cases, every SDK call shape in nested positions, each with its expected result and drawing |
| `branches` | 126 cases, every if, switch, loop and lane shape, drawn with the markers in `Branches.java` |
| `primitives` | one workflow per construct (task calls, decisions, loops, parallel, sub workflows, timers, messages, errors, side effects, system tasks) |
| `loops`, `switches`, `failures`, `retrythrow` | loop shapes, `switchOn` edge cases, exceptions from workflow code, a retry after the code threw |
| `hold` | a bad deploy holds an execution without failing it, and the rollback continues it |
| `humanwait` | a condition ends a human task's wait, and the code then calls a task |
| `operator` | retry, rerun from a task and restart of native executions; `@Schedule` |
| `agents` | AGENT tasks against the stub A2A agents: polled, called back, asking for input, failing |
| `kitchensink` | the kitchensink workflow, 49 checks, on its odd, even and failing paths; a replay test against a recorded execution |
| `examples` | every example of `native-examples` against a real server (`ExamplesServerTest`), with what its in-memory test expects |
| `durability` | the durability bench, chaos runs, failover, latency ([DURABILITY-BENCH.md](DURABILITY-BENCH.md)); `independent/` and `mutants/` check the bench itself |
| `cluster` | chaos on a cluster: three servers behind a load balancer, three worker processes, servers and workers killed while six workflows run ([below](#cluster-chaos)) |
| `drawing` | the host and replay check for the conductor spec's `check_drawing.py` |

Each correctness suite runs in memory with `./gradlew :harness:test`, and against a real server
with `./gradlew :harness:serverTest`: every `*ServerTest` against a Conductor server started on this
machine, about two minutes in all. The server is a jar of the conductor repository's
`design/native-workflows` branch, run with `java -jar` (JDK 25) with its state in SQLite: by
default the jar in the conductor checkout next to this repository, built with
`cd ../../conductor && ./gradlew :conductor-server:bootJar`. Beside it
`native-examples/stubs/ai_stub.py` runs as a Python process for the AI and HTTP steps, each on a
free port. Conformance (158 workflows to register) and the kitchensink get a server of their own,
so that no suite waits on another's load; the rest share one. The processes stop when the run
ends; their databases stay in `build/server-state`, to look at what an execution did, until the
next run clears them.

| Property | |
|---|---|
| `-PconductorServerJar=<path>` | the server jar |
| `-PserverJava=<path>` | the `java` that runs it (or `$CONDUCTOR_SERVER_JAVA`), when no JDK 25 is in the usual places |
| `-PvectorDbUrl=jdbc:postgresql://...` | a pgvector database as the server's vector database `docs`, with `-PvectorDbUser` and `-PvectorDbPassword`; without one the RAG example's test is skipped |
| `-PconductorServerUrl=<url>` | a running server instead, with its AI stub at `-PaiStubUrl` (as the server reaches it) |
| `-PdockerServer` | the server, the stub and pgvector in Docker instead, from an image built from the jar ([`server/Dockerfile`](server/Dockerfile)) |
| `-PconductorServerImage=<image>` | in Docker, an image to use as it is |
| `-Pdocker=<path>` | the `docker` executable, when the Gradle daemon cannot find it |

The servers' log is written to `build/conductor-server.log`, the stubs' to `build/ai-stub.log`. The kitchensink runs against any
server with `CONDUCTOR_SERVER_URL=... ./gradlew :harness:kitchensink`; the bench and chaos scripts
here (`bench.sh`, `chaos.sh`, `workflow-chaos.sh`, `failover.sh`, `latency.sh`) after
`./gradlew :harness:installDist`.

### Cluster chaos

`./gradlew :harness:clusterTest` starts a cluster on this machine and kills parts of it while
native workflows run: about two minutes.

```
the test, 3 worker processes  ->  load balancer  ->  3 Conductor servers  ->  Postgres
```

Every part is a process of its own: three servers from the same jar as `serverTest` (JDK 25), on
one Postgres made for the run with `initdb` in `build/cluster/<time>/` (database, queues, index and
locks), a round-robin TCP balancer that skips servers that are down, and three workers
(`cluster.ClusterWorker`) that reach the servers only through the balancer. A kill is SIGKILL. No
Docker; Postgres binaries (`initdb`, `postgres`, `pg_isready`) must be installed. Nothing uses
port 8080: every port is a free one.

The workflows are the six of `ClusterWorkflows`, small ones, run with the 23 inputs of `Cases`:

| Workflow | What it has |
|---|---|
| `cc_route` | an early return, a `switch` with an `if` inside a case and a timer in the default arm, an `&&` after it |
| `cc_batch` | a `for` with `continue` and `break`, an `if`/`else` and a timer in the pass, then a `while` that polls |
| `cc_fork` | three lanes (one with two tasks, one with a timer and a long task), a join, a fan-out with an `if` per item, a lane started after the join |
| `cc_approval` | a signal handler, a long task, a timer, a wait for the signal that can time out |
| `cc_effects` | `once`, `random()` and `now()`: values made once and used by later tasks and an `if` |
| `cc_shipping` | sub-workflows: a child in a lane, a child inside an `if` inside a loop |

Four tests run in order on the one cluster (`ClusterChaosTest`):

| Test | Faults | What must hold |
|---|---|---|
| `everyWorkflowCompletesWithoutFaults` | none | every execution completes with its answer |
| `everyWorkflowCompletesWhileServersAreKilled` | each server killed in turn while three rounds run, two down at once for a while | the same |
| `everyWorkflowMovesToAnotherWorkerWhenItsWorkerIsKilled` | the busiest worker, then a second, then (once replacements run) the one that carried everything | the same, and tasks and executions that a killed worker held were finished by another worker |
| `everyWorkflowCompletesWhileServersAndWorkersAreKilledAtRandom` | servers and workers at random for 30 seconds, from a seed, while rounds keep starting | the same |

"Completes with its answer" is checked for each execution from its record, read with plain HTTP:
its status is COMPLETED; its result equals what the same code gives in memory, where nothing is
killed; the tasks its workers completed are exactly that run's tasks by reference name, each
completed once (a kill may run a task again, never complete one twice or run a task of an arm the
code did not take); the same for each sub-workflow; and for `cc_effects`, every effect noted in
the ledger carried the one token the execution made.

`ClusterWorkflowsTest` runs with `./gradlew :harness:test`, without a cluster: some answers
against values worked out by hand, that the cases run every task, and the same cases on the
in-memory server with three hosts killed and cut off at random.

| Property | |
|---|---|
| `-PclusterSeed=<n>` | the seed of the random faults (default 7); the log prints it |
| `-PclusterDump` | keep every execution's record in `build/cluster/<time>/`, not only those that failed |
| `-PclusterSoak=<n>` | also run the server kills n times over on one cluster: to look for a kill that lands inside a single write |
| `-PpostgresBin=<dir>` | the directory of `initdb` and `postgres`, when they are not on the `PATH` or where Homebrew and apt put them |
| `-PconductorServerJar=<path>`, `-PserverJava=<path>` | as for `serverTest` |

`build/cluster/<time>/` holds each server's and worker's log, one file per start
(`server-1-start-2.log`, `worker-w0-g3.log`), the ledger of effects, and for a failed execution
its record, those of its sub-workflows and the queue rows (`queues-<round>.txt`). The test starts
the servers with two settings a deployment would leave alone, both to keep the run short:
`conductor.app.lockLeaseTime=10s` (a killed server's workflow locks end after ten seconds, not a
minute) and `conductor.postgres.unackScheduleInterval=2s` (a queue message a killed server had
taken comes back after its one-minute lease, not up to a minute later still). The workers set
`continuationTimeout` to five seconds and the tasks a response timeout of five seconds.

## Local Run

```bash
# From the repository root
CONDUCTOR_SERVER_URL=https://your-cluster.example.com/api \
CONDUCTOR_AUTH_KEY=your-key \
CONDUCTOR_AUTH_SECRET=your-secret \
./gradlew :harness:run
```

## Docker

### Build

From the repository root:

```bash
docker build -f harness/Dockerfile -t java-sdk-harness .
```

### Run

```bash
docker run -d \
  -e CONDUCTOR_SERVER_URL=https://your-cluster.example.com/api \
  -e CONDUCTOR_AUTH_KEY=$CONDUCTOR_AUTH_KEY \
  -e CONDUCTOR_AUTH_SECRET=$CONDUCTOR_AUTH_SECRET \
  -e HARNESS_WORKFLOWS_PER_SEC=4 \
  java-sdk-harness
```

### Multiplatform Build and Push

Build for both `linux/amd64` and `linux/arm64` and push to GHCR:

```bash
docker buildx build \
  --platform linux/amd64,linux/arm64 \
  -f harness/Dockerfile \
  -t ghcr.io/conductor-oss/java-sdk/harness-worker:latest \
  --push .
```

After pushing a new image with the same tag, restart the K8s deployment to pull it:

```bash
kubectl rollout restart deployment/java-sdk-harness-worker -n $NS
kubectl rollout status deployment/java-sdk-harness-worker -n $NS
```

## Environment Variables

| Variable | Required | Default | Description |
|---|---|---|---|
| `CONDUCTOR_SERVER_URL` | yes | -- | Conductor API base URL |
| `CONDUCTOR_AUTH_KEY` | no | -- | Orkes auth key |
| `CONDUCTOR_AUTH_SECRET` | no | -- | Orkes auth secret |
| `HARNESS_WORKFLOWS_PER_SEC` | no | 2 | Workflows to start per second |
| `HARNESS_BATCH_SIZE` | no | 20 | Thread count per worker (controls polling concurrency) |
| `HARNESS_POLL_INTERVAL_MS` | no | 100 | Milliseconds between poll cycles |

## Kubernetes

See [manifests/README.md](manifests/README.md) for deployment instructions.
