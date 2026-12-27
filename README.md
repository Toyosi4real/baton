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
- **Checks before saving.** A workflow is refused, with the reason, if steps depend on each other in a circle, or a step reads the output of a step that is not certain to have finished first.
- **Console.** Live overview, searchable run list, and for each run a step graph, a timeline of every attempt, the event history, and each step's parameters and output. Approve, reject, cancel and retry from the page. Light and dark, and usable on a phone.

![One run: step graph, a timeline of each attempt including retries, and the event history](docs/run.png)

## Quick start

Needs JDK 21 or newer and Maven.

```bash
mvn package
```

```bash
java -jar target/baton.jar serve --demo
```

Open http://127.0.0.1:7800. `--demo` adds four sample workflows and starts a run every second or two, with simulated failures, so there is something to watch. Stop the process at any moment and start it again: runs continue where they were.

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

Your own step types are Java lambdas, registered when the engine is created:

```java
var engine = new Engine(Path.of("data"), 64, 2000, Map.of(
    "send-email", ctx -> mailer.send(ctx.params().get("to").asText(), ctx.idempotencyKey())));
```

## API

```bash
curl localhost:7800/api/workflows -d @refund-request.json
curl localhost:7800/api/workflows/refund-request/runs -d '{"input": {"order_id": "A1042"}, "key": "refund-A1042"}'
curl localhost:7800/api/runs/RUN_ID
curl localhost:7800/api/runs/RUN_ID/signal -d '{"name": "approve", "payload": {"approved": true}}'
```

| Method and path | Purpose |
|---|---|
| `GET` `POST /api/workflows` | List; save a new version |
| `POST /api/workflows/validate` | Check a definition without saving |
| `GET /api/workflows/{name}` | Latest version |
| `POST /api/workflows/{name}/runs` | Start a run: `input`, optional `key`. 201, or 200 if the key was already used |
| `GET /api/runs?status=&workflow=&q=&limit=` | List runs |
| `GET /api/runs/{id}` | Steps, attempts, outputs and event history |
| `POST /api/runs/{id}/signal` | `name`, `payload` |
| `POST /api/runs/{id}/cancel` · `/retry` | Stop a run; continue a failed one |
| `GET /api/stats` | Counts, durations, waiting runs, failing steps |
| `GET /api/events` | Server-sent stream that says when something changed |
| `GET /api/meta` | Version, whether a key is needed, whether sample data is on. Never needs the key |

Errors are `{"error": "..."}` with 400, 401, 404, 409, 413 or 500. With `--key`, every call except `/api/meta` needs `Authorization: Bearer <key>`.

## What "durable" means here

Each run is a list of events: `run_started`, `step_started`, `step_failed`, `step_completed`, `signal`, `run_finished` and a few more. One function applies an event to the run in memory, and it is the only code that changes state. Live operation and recovery both go through it, so a restarted engine is in exactly the state the journal describes.

The journal is a file of records, each `[length][crc32][payload]`. A record cut short or damaged by a crash fails its check on the next start; it and anything after it are dropped. Only one process may open a data folder.

**Steps run at least once.** The journal is flushed to disk every 20 ms, and before any API call that changes something returns. If the process dies after a step did its work but before that result reached the disk, the step runs again on restart. Write steps so that repeating them is safe; the `http` step's idempotency key is there for that. An attempt that was cut off by a stop does not count against the step's retry limit.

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

54 tests: the condition language and placeholders, every validation rule, journal recovery from torn and corrupted tails, ordering, parallel steps, retries and backoff timing, time limits, branching, signals (including ones that arrive early), cancellation, idempotent starts, versions, the concurrency limit, the HTTP API end to end, and the command line's messages for mistyped options. Restart behaviour is tested by closing an engine mid-run and opening a new one on the same folder: sleeping, waiting, retrying and interrupted steps all resume, and completed steps are shown not to run a second time.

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
- An `http` step can call any address the server can reach, including internal ones. Only let trusted people save workflows.
- The key is one shared secret sent in clear text; put TLS in front for anything beyond a private network.

## Licence

MIT. Depends on [Jackson](https://github.com/FasterXML/jackson) (Apache 2.0) for JSON.
