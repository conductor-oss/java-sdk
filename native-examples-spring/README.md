# Native workflows in a Spring Boot service

The starter (`conductor-client-spring`) does the wiring. The application has no Conductor setup
code:

| File | What it shows |
|---|---|
| `OrderWorkflow.java` | The workflow and its tasks in one `@Component`, with an injected dependency. `process` calls the tasks directly: `charge(...)` schedules the task and runs once, on a worker, however often the workflow is replayed. The starter polls the `@WorkerTask` methods and registers their task definitions from the annotation attributes (`retryCount = 5` on `charge`). The `if` that ships an order of 100 or more insured is plain Java; because its arms call tasks, the execution shows it as a SWITCH named `if_amount`, with both arms and the one taken. Its state, `stage` and `address`, is in `@Variable` fields. |
| `OrderController.java` | Gets `OrderWorkflow` injected and calls it. What is injected is a stub: `orders.process(order)` starts an execution and waits for its result, and `conductor.start(() -> orders.process(order))` returns its handle at once. `PUT /orders/<id>/address` changes a variable of a running order. |
| `application.properties` | The server URL, the port of this service, and how long a call of a stub waits. |

Where a class with a `@Workflow` method is injected, it is always as a stub, also when it has no
`@Component` (the starter finds it under the application's package) and in a service that hosts no
workflows. An injected stub cannot run the class's tasks or other methods: they throw. A workflow
can also keep its tasks in another bean and take that as a constructor parameter.

Run it against a server (`CONDUCTOR_SERVER_URL`, default `http://localhost:8080/api`):

```shell
./gradlew :native-examples-spring:run
curl -s -X POST localhost:8095/orders -H 'Content-Type: application/json' -d '{"item":"book","quantity":2,"address":"1 Main St"}'
curl -s -X POST localhost:8095/orders -H 'Content-Type: application/json' -d '{"item":"book","quantity":10,"address":"1 Main St"}'
curl -s localhost:8095/orders/<workflow-id>
curl -s -X POST localhost:8095/orders/wait -H 'Content-Type: application/json' -d '{"item":"pen","quantity":4,"address":"1 Main St"}'
```

## State in variables

| In `OrderWorkflow` | What it does | Called with |
|---|---|---|
| `@Variable private String address;` | State that is saved with the execution, shown as its variables in the UI, and restored wherever it continues. A field without `@Variable` is not saved. | |
| `address = order.address();` | The workflow changes its state by assigning the field. | |
| `awaitCondition(() -> address != null, ...)` | Waits for the state to change, for a day at most. Nothing is held while it waits. | |
| `@Update changeAddress(...)` | A caller changes the state and gets a reply. When it throws, the variables stay as they were and the caller gets the reason. | `handle.update(OrderWorkflow::changeAddress, address)` |
| `@Query state()` | A caller reads the state. | `handle.query(OrderWorkflow::state)` |

An order without an address waits for one, after its items are reserved:

```shell
curl -s -X POST localhost:8095/orders -H 'Content-Type: application/json' -d '{"item":"book","quantity":2}'
curl -s localhost:8095/orders/<workflow-id>    # "state":{"stage":"waiting for an address","address":null}
curl -s -X PUT localhost:8095/orders/<workflow-id>/address -H 'Content-Type: application/json' -d '{"address":"2 Side St"}'
curl -s localhost:8095/orders/<workflow-id>    # COMPLETED, shipped to 2 Side St
```

To find orders by their state:

```shell
curl -s 'localhost:8095/orders/<workflow-id>/stage'
curl -s -G localhost:8095/orders/search -d status=RUNNING --data-urlencode 'stage=waiting for an address'
```

The Conductor server finds the orders of a status. It does not index variables, so
`OrderController.search` reads the stage itself, in the 200 newest orders that match the rest.

Updates need the Conductor server started with `conductor.workflow-message-queue.enabled=true`.
Without it the endpoint answers 404, and an order without an address waits until its day is over.

## Managing orders

```shell
curl -s -X POST localhost:8095/orders/<workflow-id>/pause
curl -s -X POST localhost:8095/orders/<workflow-id>/resume
curl -s -X POST 'localhost:8095/orders/<workflow-id>/terminate?reason=cancelled'
curl -s -X POST localhost:8095/orders/<workflow-id>/retry                            # failed: on from the failed task
curl -s -X POST localhost:8095/orders/<workflow-id>/restart                          # ended: again from the start
curl -s -X POST 'localhost:8095/orders/<workflow-id>/rerun?from=spring_order_charge' # ended: again from one task
```

Each is one call of the order's `WorkflowHandle`. One the order's status does not allow is answered
with 409. A restart or a rerun runs tasks again, the charge too.

## Settings

The service starts even when the Conductor server is down: the definitions are registered in the
background, retried with backoff until the server answers, with an error logged for each failed
attempt.

Settings under `conductor.workflows`: `enabled` (set `false` in a service that only starts
workflows), `call-timeout` (how long a call of an injected workflow waits, `30s` for instance; the
execution goes on after it; without it a call waits as long as the execution runs), `worker-id`,
`dev-mode` and `discover-tasks` (set `false` to leave the `@WorkerTask`
methods of workflow classes that are not beans to another process). Per workflow, as `conductor.worker.<task>.*` is per task:
`conductor.workflow.<name>.threadCount`, `pollingInterval`, `pollTimeout`, `paused` and
`continuationTimeout`, or `conductor.workflow.all.*` for every workflow.
