# Baton

A durable workflow engine in Java 21. It runs multi-step processes (take a payment, wait for an approval, call three services, send an email) so that a crash, a deploy or a flaky dependency in the middle does not lose the work or do it twice by accident.

It ships as one jar: the engine, an HTTP API and a web console.

![Overview: live counts, runs finished each minute, approvals waiting, recent failures](docs/overview.png)

## Why

Any process longer than one request has the same problems. The server restarts between step 3 and step 4. The payment provider returns 503. A manager has to approve before shipping, and that takes two days. An AI pipeline is rate limited halfway through embedding a document. Hand-rolled answers are a status column, a cron job and a lot of `if`s. A workflow engine makes "how far did this get, and what happens next" something the system records rather than something the code has to reconstruct.

## What it does

- **Workflows as data.** A workflow is a JSON document: steps, which steps each one needs, and optional conditions. Steps with no dependency between them run at the same time.
- **Durable runs.** Every change to a run is written to an append-only journal before it takes effect in memory. On start, the engine replays the journal and carries on: timers are re-armed, pending retries still happen, steps that were cut off run again.
- **Retries** with exponential backoff and a cap, per step. Errors that retrying cannot fix (an HTTP 4xx, for instance) fail at once.
- **Time limits** per step: `timeout_ms` on the step, or `params.timeout_ms` for how long a `wait` step waits.
- **Waiting for the outside world.** A `wait` step pauses the run until a named signal arrives, by API or from the console, for as long as it takes. A `sleep` step is a timer that survives restarts.
- **Branching.** `when` conditions such as `input.total > 400 && steps.check.output.ok == true`. A skipped step does not block the steps after it.
- **Passing data along.** `{{input.field}}` and `{{steps.ID.output.field}}` in a step's parameters are filled in when it runs.
- **Idempotent starts.** Starting a run with a key that has been used returns the first run.
- **Versions.** Saving a workflow makes a new version; runs in progress finish on the version they started with.
- **Retry from failure.** A failed run can be continued from the step that failed. Steps that completed are not run again.
- **Undo (compensation).** A step can say how to reverse itself. When a run fails for good or is cancelled, the steps that completed are undone, newest first, each undo with its own retries. The run ends as *undone*, or as *undo failed* when an undo could not finish and a person has to look. It survives a restart like everything else. See [Undoing a run](#undoing-a-run).
- **Checks before saving.** A workflow is refused, with the reason, if steps depend on each other in a circle, or a step reads the output of a step that is not certain to have finished first.
- **Console.** Live overview, searchable run list, and for each run a step graph, a timeline of every attempt, the event history, and each step's parameters and output. When a run is undone, the graph numbers the steps in the order they were undone and the page lists every undo and each of its attempts. Approve, reject, cancel, retry, undo and resume from the page. Light and dark, and usable on a phone.

![One run: step graph, a timeline of each attempt including retries, and the event history](docs/run.png)

## Quick start

Needs JDK 21 or newer and Maven.

```bash
mvn package
```

```bash
java -jar target/baton.jar serve --demo
```

Open http://127.0.0.1:7800. `--demo` adds five sample workflows and starts a run every second or two, with simulated failures, so there is something to watch. Stop the process at any moment and start it again: runs continue where they were.

```
baton serve [--port 7800] [--host 127.0.0.1] [--data ./baton-data] [--memory]
            [--key <secret>] [--workers 64] [--retain 2000] [--demo]
baton validate <file.json>
baton bench [--runs 20000]
baton --version
```

`baton validate` checks a definition against the same rules as saving it, without starting a server: it prints the reason and exits with 1 if the workflow is refused. A mistyped command or option exits with 2.

## A workflow

```json
{
  "name": "refund-request",
  "steps": [
    {"id": "lookup", "type": "http",
     "retry": {"max_attempts": 4, "backoff_ms": 500, "multiplier": 2},
     "timeout_ms": 5000,
     "params": {"url": "https://orders.internal/api/orders/{{input.order_id}}"}},

    {"id": "approval", "type": "wait", "needs": ["lookup"],
     "when": "steps.lookup.output.body.total > 200",
     "params": {"signal": "approve", "timeout_ms": 172800000}},

    {"id": "refund", "type": "http", "needs": ["approval"],
     "when": "steps.approval.status == 'SKIPPED' || steps.approval.output.approved == true",
     "retry": {"max_attempts": 5, "backoff_ms": 1000},
     "params": {"method": "POST", "url": "https://payments.internal/refunds",
                "body": {"order": "{{input.order_id}}", "amount": "{{steps.lookup.output.body.total}}"}}}
  ]
}
```

| Step type | What it does |
|---|---|
| `http` | Calls a URL. 2xx succeeds; 408, 429 and 5xx are retried; other statuses fail at once. Sends an `Idempotency-Key` header that is the same for every attempt of that step. |
| `wait` | Pauses until a named signal arrives. The signal's payload becomes the step's output. Optional `params.timeout_ms`, after which the step fails. |
| `sleep` | Pauses for `duration_ms`. |
| `transform` | Builds a value from the run's data. |
| `simulate` | Waits, then succeeds or fails at a set rate. For demos and tests. |

## Undoing a run

Some work cannot be left half done. If the card was charged and then no courier could be booked, the charge has to be refunded and the stock released. Give a step an `undo` and the engine does this itself; this is often called compensation, or the saga pattern.

```json
{
  "name": "order-checkout",
  "steps": [
    {"id": "reserve-stock", "type": "http",
     "params": {"method": "POST", "url": "https://stock.internal/reservations", "body": {"order": "{{input.order_id}}"}},
     "undo": {"type": "http",
              "params": {"method": "DELETE", "url": "https://stock.internal/reservations/{{steps.reserve-stock.output.body.id}}"}}},

    {"id": "charge-card", "type": "http", "needs": ["reserve-stock"],
     "params": {"method": "POST", "url": "https://payments.internal/charges", "body": {"amount": "{{input.total}}"}},
     "undo": {"type": "http", "retry": {"max_attempts": 5, "backoff_ms": 1000},
              "params": {"method": "POST", "url": "https://payments.internal/refunds",
                         "body": {"charge": "{{steps.charge-card.output.body.id}}"}}}},

    {"id": "book-courier", "type": "http", "needs": ["charge-card"],
     "params": {"method": "POST", "url": "https://courier.example/bookings", "body": {"order": "{{input.order_id}}"}}}
  ]
}
```

If `book-courier` fails after its retries, the engine refunds the charge, then releases the stock, and the run ends as `COMPENSATED`.

An `undo` is written like a step: a `type`, `params`, and optionally `retry` and `timeout_ms`. Its parameters can read the run's input, the output of its own step, and the output of the steps that step needs.

**What happens, exactly**

- **When.** A run is undone when a step fails for good (its retries are used up, or the error is one retrying cannot fix) and when a run is cancelled. Steps that are running at the moment of the failure are allowed to finish first, as before.
- **What.** Only steps that completed and have an `undo`. A step that failed, was skipped, never started, or was interrupted by a cancel is not undone, because as far as the engine knows it did nothing.
- **Order.** One at a time, in the reverse of the order the steps completed. The order is written to the journal before the first undo starts.
- **Retries.** Each undo has its own `retry` and `timeout_ms`, and the same rules as a step.
- **How it ends.** `COMPENSATED` when every undo completed. `COMPENSATION_FAILED` when an undo failed for good: the engine stops there and leaves the remaining steps in place rather than undoing an earlier step past a later one that is still standing. The run records which undo failed, why, and which steps were not undone.
- **A run with nothing to undo** fails or is cancelled exactly as it always did, and ends as `FAILED` or `CANCELLED`.

**Retry and undo together**

| The run is | `retry` | `compensate` | `cancel` |
|---|---|---|---|
| `FAILED` | carries on from the failed step | undoes its completed steps | refused |
| `CANCELLED` | refused | undoes its completed steps | refused |
| `COMPENSATING` | refused | refused | stops the undoing where it is; the run becomes `COMPENSATION_FAILED` |
| `COMPENSATION_FAILED` | carries on undoing from the undo that failed; undos that completed are not run again | refused | refused |
| `COMPENSATED` | refused: its steps have been undone, so there is nothing to continue from. Start a new run | refused | refused |

A run started with a key keeps that key after it is undone, so a new run needs a new key.

**Leaving the choice to a person.** By default a workflow undoes automatically. With `"compensation": "manual"` at the top of the workflow, a run that fails stops as `FAILED` with its steps in place. Someone can then fix the cause and retry it from the failure, or decide it is lost and ask for it to be undone (`POST /api/runs/{id}/compensate`, or *Undo completed steps* in the console). Cancelling follows the same setting, and either way can be told what to do: `{"undo": true}` or `{"undo": false}` in the body of the cancel.

**What is refused when saving.** An `undo` on a `sleep` or `wait` step, which change nothing; an undo that is itself a `sleep` or `wait`; an undo with `needs`, `when` or an `undo` of its own; an undo that reads the output of a step not certain to have finished before its own; and `compensation` set on a workflow where no step has an `undo`.

**Undos run at least once**, like steps. If the process dies after an undo did its work but before that reached the disk, it runs again on restart, so make undos safe to repeat. The `http` type sends an undo its own `Idempotency-Key`, different from the step's and the same on every attempt.

![A run that failed and was undone: the graph numbers the steps in the order they were undone, and each undo's attempts are listed](docs/undo.png)

`--demo` includes this as `order-checkout`: about a quarter of its runs cannot get a courier and are undone, some after a refund that needs a few attempts, and a few get stuck on the refund until someone resumes them.

## Your own step types

Your own step types are Java lambdas, registered when the engine is created:

```java
var engine = new Engine(Path.of("data"), 64, 2000, Map.of(
    "send-email", ctx -> mailer.send(ctx.params().get("to").asText(), ctx.idempotencyKey())));
```

A type registered this way can be used as an `undo` as well as a step; `ctx.undo()` says which of the two a call is.

## API

```bash
curl localhost:7800/api/workflows -d @refund-request.json
curl localhost:7800/api/workflows/refund-request/runs -d '{"input": {"order_id": "A1042"}, "key": "refund-A1042"}'
curl localhost:7800/api/runs/RUN_ID
curl localhost:7800/api/runs/RUN_ID/signal -d '{"name": "approve", "payload": {"approved": true}}'
curl localhost:7800/api/runs/RUN_ID/cancel -d '{"undo": false}'
curl -X POST localhost:7800/api/runs/RUN_ID/compensate
```

| Method and path | Purpose |
|---|---|
| `GET` `POST /api/workflows` | List; save a new version |
| `POST /api/workflows/validate` | Check a definition without saving |
| `GET /api/workflows/{name}` | Latest version |
| `POST /api/workflows/{name}/runs` | Start a run: `input`, optional `key`. 201, or 200 if the key was already used |
| `GET /api/runs?status=&workflow=&q=&limit=` | List runs. `status` is `running`, `waiting`, `completed`, `failed`, `cancelled`, `compensating`, `compensated` or `compensation_failed`, or several separated by commas |
| `GET /api/runs/{id}` | Steps, attempts, outputs and event history. For a run that was undone, `compensation` (why, the order, how many are done, what failed) and an `undo_state` on each step with every attempt |
| `POST /api/runs/{id}/signal` | `name`, `payload` |
| `POST /api/runs/{id}/cancel` | Stop a run. Its completed steps are undone if the workflow undoes automatically; `{"undo": true}` or `{"undo": false}` overrides that. On a run that is undoing, stops the undoing |
| `POST /api/runs/{id}/retry` | Continue a failed run from the failure, or a run whose undoing failed from the undo that failed |
| `POST /api/runs/{id}/compensate` | Undo the completed steps of a failed or cancelled run that still has them |
| `GET /api/stats` | Counts, durations, waiting runs, failing steps |
| `GET /api/events` | Server-sent stream that says when something changed |
| `GET /api/meta` | Version, whether a key is needed, whether sample data is on. Never needs the key |

Errors are `{"error": "..."}` with 400, 401, 404, 409, 413 or 500. With `--key`, every call except `/api/meta` needs `Authorization: Bearer <key>`.

## What "durable" means here

Each run is a list of events: `run_started`, `step_started`, `step_failed`, `step_completed`, `signal`, `run_finished` and a few more. Undoing has its own: `compensation_started` (with the order), `undo_started`, `undo_failed`, `undo_completed` and `compensation_resumed`. One function applies an event to the run in memory, and it is the only code that changes state. Live operation and recovery both go through it, so a restarted engine is in exactly the state the journal describes.

The journal is a file of records, each `[length][crc32][payload]`. A record cut short or damaged by a crash fails its check on the next start; it and anything after it are dropped. Only one process may open a data folder.

**Steps run at least once.** The journal is flushed to disk every 20 ms, and before any API call that changes something returns. If the process dies after a step did its work but before that result reached the disk, the step runs again on restart. Write steps so that repeating them is safe; the `http` step's idempotency key is there for that. An attempt that was cut off by a stop does not count against the step's retry limit.

The same holds while a run is being undone. A restart in the middle carries on with the undo it had reached: undos whose result is in the journal are not run again, the one that was cut off is, and the ones not yet started still happen, in the order first recorded.

Finished runs beyond `--retain` are forgotten, oldest first, and the journal is rewritten without them once they make up more than half of it.

## Measured

`baton bench` on an Apple M4: 20,000 runs of a three-step workflow, eight events per run.

| | Runs a second | Events a second |
|---|---:|---:|
| In memory | 27,900 | 222,900 |
| Journal on disk | 22,000 | 176,200 |

The journal took 930 bytes per run. The steps here do no real work, so this is the engine's own overhead; real workflows are limited by what their steps call.

## Tests

```bash
mvn test
```

73 tests: the condition language and placeholders, every validation rule, journal recovery from torn and corrupted tails, ordering, parallel steps, retries and backoff timing, time limits, branching, signals (including ones that arrive early), cancellation, idempotent starts, versions, the concurrency limit, the HTTP API end to end, and the command line's messages for mistyped options. Restart behaviour is tested by closing an engine mid-run and opening a new one on the same folder: sleeping, waiting, retrying and interrupted steps all resume, and completed steps are shown not to run a second time.

Undoing is tested the same way: the order, retries, an undo that fails for good and is resumed, cancelling with and without undo, manual workflows, and stopping the undoing by hand. For restarts, one test stops the engine while an undo is running and checks that the finished undo is not repeated. Another records a whole undone run and then opens an engine on every prefix of its journal, as if the process had died after each event in turn, and checks that each one ends undone with every undo run exactly as many times as it still needed.

## Layout

```
src/main/java/dev/baton/
  Engine.java     runs, events, scheduling, recovery, views
  Journal.java    checksummed append-only log
  Defs.java       reading and validating workflow definitions
  Expr.java       the condition language
  Template.java   {{placeholders}}
  Steps.java      step types
  Api.java        HTTP API and console files
  Demo.java       sample workflows and runs
  Main.java       command line
src/main/resources/ui/   the console (plain HTML, CSS and JavaScript)
```

## Limits

- One process on one machine. There is no clustering, so the machine is a single point of failure and the ceiling on throughput.
- Everything the engine remembers is held in memory; `--retain` bounds it.
- All state changes take one lock. That keeps the event order simple to reason about and is the reason for the throughput ceiling above.
- Workflows are fixed graphs: no loops, and no fan-out over a list whose length is only known at run time.
- Undos run one at a time, and a run that completed cannot be undone afterwards. A step that was in the middle of running when its run was cancelled is not undone, even if it had already had an effect.
- An `http` step can call any address the server can reach, including internal ones. Only let trusted people save workflows.
- The key is one shared secret sent in clear text; put TLS in front for anything beyond a private network.

## Licence

MIT. Depends on [Jackson](https://github.com/FasterXML/jackson) (Apache 2.0) for JSON.
