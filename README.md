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
- **Time limits** per step: `timeout_ms` on the step, or `params.timeout_ms` for how long a `wait` step waits. And for a whole run: `timeout_ms` on the workflow. A run still going when its time is up is failed, its steps in progress are interrupted and what it did is undone like that of any failed run. The time counts from the start, also while the engine is stopped or paused, and begins again when the run is retried. An `http` step with no `timeout_ms` waits 30 seconds for an answer; with one, it waits that long.
- **Waiting for the outside world.** A `wait` step pauses the run until a named signal arrives, by API or from the console, for as long as it takes. A `sleep` step is a timer that survives restarts.
- **Branching.** `when` conditions such as `input.total > 400 && steps.check.output.ok == true`. A skipped step does not block the steps after it.
- **Repeating a step.** A `repeat` runs a step again until a condition on what it returned is true, such as polling a URL until an export is ready, and at most as often as it says. See [Repeating a step](#repeating-a-step).
- **One step for each item of a list.** A `map` step takes a list an earlier step made, of any length, does one thing with each item, several at once, and returns the outputs in the order of the list. After a crash only the items that had not finished are run. See [Going through a list](#going-through-a-list).
- **Passing data along.** `{{input.field}}` and `{{steps.ID.output.field}}` in a step's parameters are filled in when it runs. A parameter that is one placeholder and nothing else takes the value as it is: a number stays a number, and a value that is not there is `null`. Inside longer text, such as `"/orders/{{input.order_id}}"`, a value that is not there fails the step at once, without retries, and the error names the placeholder; it is never written out as `/orders/null`.
- **Secrets.** `{{secret.NAME}}` in the parameters of an `http` step, or of one of your own, is filled in from the server's environment variable `BATON_SECRET_NAME` at the moment of the call. The journal, the API and the console keep the placeholder, also where an answer or an error repeats the value. A step that asks for one that is not set fails and names it.
- **A fence around `http` steps.** They can call public addresses and nothing inside: not this machine, a private network or a cloud provider's metadata address, unless the server was started with it on a list. A workflow that tries is refused when it is saved, and again when it runs. See [Where http steps may call](#where-http-steps-may-call).
- **Idempotent starts.** Starting a run with a key that has been used returns the first run.
- **Versions.** Saving a workflow makes a new version; runs in progress finish on the version they started with. Every version stays readable, in the console and by API, and an old one can be saved again to bring it back.
- **Retry from failure.** A failed run can be continued from the step that failed. Steps that completed are not run again.
- **Undo (compensation).** A step can say how to reverse itself. When a run fails for good or is cancelled, the steps that completed are undone, newest first, each undo with its own retries. So is a step that was cut off while it ran, since it may have taken effect. The run ends as *undone*, or as *undo failed* when an undo could not finish and a person has to look. It survives a restart like everything else. See [Undoing a run](#undoing-a-run).
- **Checks before saving.** A workflow is refused, with the reason, if steps depend on each other in a circle, a step reads the output of a step that is not certain to have finished first, a step, its `params` or the workflow itself has a field the engine would ignore, such as `retries` for `retry` or, on a `wait`, `timeout` for `timeout_ms` (the message names the field that was probably meant), or a parameter holds something written like a placeholder that is not one, such as `{{input.items[0]}}` for `{{input.items.0}}`.
- **Console.** Live overview, searchable run list, and for each run a step graph, a timeline of every attempt, the event history, and each step's parameters and output. When a run is undone, the graph numbers the steps in the order they were undone and the page lists every undo and each of its attempts. Approve, reject, cancel, retry, undo and resume from the page. Light and dark, and usable on a phone.
- **A standby.** A second server can follow the journal of the first, and be promoted by an operator when the first is gone. The runs carry on from where they were. See [A standby](#a-standby).
- **Admin.** Pause and resume the whole engine or one workflow, change how many steps may run at once (overall and per workflow) without a restart, delete old finished runs, compact the journal, retry every failed run or cancel every waiting run of a workflow, and create and revoke API keys that may read, operate or administer. Everything set here survives a restart, and every action is kept in an audit trail. See [Admin](#admin).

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
            [--key <secret>] [--workers 64] [--retain 2000] [--drain 5] [--demo]
            [--allow-http <where>] [--follow <url> [--follow-key <secret>]]
baton validate [--allow-http <where>] <file.json>...
baton bench [--runs 20000]
baton --version
```

`baton validate` checks a definition against the same rules as saving it, without starting a server: it prints the reason and exits with 1 if the workflow is refused. Give it the same `--allow-http` as the server. Given several files it checks them all, and `-` reads a definition from a pipe. A mistyped command or option exits with 2.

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

The two hosts here are internal, so the server has to be started with `--allow-http '*.internal'`; see [Where http steps may call](#where-http-steps-may-call).

A step's `when` is a condition. Without one the step always runs; when it is false the step is `SKIPPED`, and the steps after it still run.

| In a condition | What it means |
|---|---|
| `input.total`, `input.items.0.sku` | A value from the run's input. Lists are counted from 0. |
| `steps.ID.output.field`, `steps.ID.status` | What a step this one depends on returned, and how it ended: `'COMPLETED'` or `'SKIPPED'` |
| `run.id`, `run.workflow` | The run's id, and the name of its workflow |
| `42`, `-1.5`, `'text'`, `"text"`, `true`, `false`, `null` | Values written out. Text has no escapes: use one kind of quote around the other. |
| `==` `!=` `>` `>=` `<` `<=` | Numbers are compared as numbers and text letter by letter. Between two different kinds, such as `5 > '4'`, only `!=` is true. |
| `&&` `\|\|` `!` `( )` | And, or, not. `&&` binds tighter than `\|\|`. |

A value that is not there is `null`. On its own, a value counts as false when it is `null`, `false`, `0`, or an empty text, list or object.

| Step type | What it does |
|---|---|
| `http` | Calls a URL. 2xx succeeds; 408, 429 and 5xx are retried, no sooner than a `Retry-After` in the answer asks (up to an hour); other statuses fail at once. The error of a refused call includes the start of what the server answered. Sends an `Idempotency-Key` header that is the same for every attempt of that step (a step that is [repeated](#repeating-a-step) has one for each time). A header in `params.headers` that cannot be sent, because its value came out empty or with a line break in it, fails the step rather than being left out. A user name and password in the URL (`https://user:password@host/`) are sent as basic authentication. Up to five redirects are followed, though not from https down to http, and an `Authorization` or `Cookie` header is not passed on to another server. |
| `wait` | Pauses until a named signal arrives. The signal's payload becomes the step's output. Optional `params.timeout_ms`, after which the step fails. |
| `sleep` | Pauses for `duration_ms`. |
| `map` | Runs one step for each item of a list and returns the outputs as a list. See [Going through a list](#going-through-a-list). |
| `transform` | Builds a value from the run's data. |
| `simulate` | Waits, then succeeds or fails at a set rate. For demos and tests. |

A `retry` has these fields, all of them optional:

| Field | What it sets | Left out |
|---|---|---|
| `max_attempts` | How many times the step is tried in all, 1 to 50 | 3 |
| `backoff_ms` | How long to wait after the first failure, up to an hour | 1000 |
| `multiplier` | What each wait is multiplied by to give the next, 1 to 10 | 2 |
| `max_backoff_ms` | The longest wait, up to a day | 60000, or `backoff_ms` if that is longer |

A step with no `retry` is tried once.

### Repeating a step

Some work is started in one call and finished later: an export, a transcription, a deploy. A `repeat` calls until it is done:

```json
{"id": "poll", "type": "http", "needs": ["begin"],
 "retry": {"max_attempts": 3, "backoff_ms": 1000},
 "params": {"url": "https://exports.example/jobs/{{steps.begin.output.body.id}}"},
 "repeat": {"until": "steps.poll.output.body.state == 'ready'", "max_times": 60, "delay_ms": 5000}}
```

| Field | What it sets | Left out |
|---|---|---|
| `until` | The condition that ends it, written like a `when`. It is looked at each time the step has succeeded, and has to read what the step returned, as `steps.ID.output` with the step's own id | refused |
| `max_times` | How many times the step may run in all, 1 to 1000 | refused: there are no loops without an end |
| `delay_ms` | How long to wait after one time before the next, up to a day | 1000 |

- **When the condition is true** the step is completed, and its output is what it returned that time.
- **When it has run `max_times`** and the condition is still false, the step fails, and with it the run. Its last output is kept to look at. Retrying the run gives the step its full number again.
- **A time that fails** is tried again as `retry` says. Those tries do not count towards `max_times`, and each time has its own. When they are used up the step fails.
- **Each time is in the journal**, with what was returned, so a restart carries on with the count and the wait where they were. Each time has an `Idempotency-Key` of its own; the tries of one time share it.
- `timeout_ms` on the step is for one try, `when` is looked at once, before the first time, and the workflow's `timeout_ms` covers the whole run as ever.

Everything returned is kept with the run until the run is forgotten, so poll something that answers briefly. `sleep` and `wait` steps, and undos, cannot be repeated.

### Going through a list

How many pages a document has, or how many lines an order, is only known when the run gets there. A `map` step does one thing for each:

```json
{"id": "embed", "type": "map", "needs": ["split"],
 "params": {"over": "{{steps.split.output.body.pages}}", "max_at_once": 4},
 "each": {"type": "http", "timeout_ms": 20000,
          "retry": {"max_attempts": 4, "backoff_ms": 1000},
          "params": {"method": "POST", "url": "https://embeddings.example/v1/embed",
                     "body": {"page": "{{index}}", "text": "{{item.text}}"}}}}
```

| Field | What it sets | Left out |
|---|---|---|
| `params.over` | The list: one placeholder, or a list written out. At most 1,000 items | refused |
| `params.max_at_once` | How many items may be in progress at once, 1 to 1000. One that is waiting to be tried again counts. The limits of the engine and the workflow hold as well | 10 |
| `each` | What to do with an item: a `type` and `params`, and optionally `retry`, `timeout_ms` and `undo`, as for a step | refused |

- **What an item can read.** `{{item}}` is the item, `{{item.field}}` a part of it, and `{{index}}` its place in the list, from 0. The run's input and the steps the `map` step needs are there as ever.
- **What comes back** is a list with what was returned for each item, in the order of the list and not the order they finished in: `{{steps.embed.output}}`, or `{{steps.embed.output.0}}` for the first. An empty list gives an empty list. Each item may return up to 256 KB.
- **Each item is recorded by itself**, as `embed/0`, `embed/1` and so on. After a restart the items whose result is in the journal are not run again, those that were cut off are, and the rest still follow. Each has its own retries and its own `Idempotency-Key`.
- **When an item fails for good**, no more are started, those running finish, and the step fails with the item's number and error. Retrying the run carries on with that item and the ones not done.
- **Undo** goes in `each`, and is run for every item that was done, newest first. In it, `{{steps.embed.output}}` is what was returned for its own item.

If what came out is not a list, or is too long, the step fails and says so. `each` is one step: it cannot be a `wait`, a `sleep` or another `map`. To do two things with every item, follow one `map` with another over its output.

### Where http steps may call

An `http` step, or an `http` undo, can call any public address. Addresses on this machine (`127.0.0.1`), in a private network (`10.0.0.0/8`, `192.168.0.0/16`, `fc00::/7` and the like), link-local ones (`169.254.169.254`, where cloud providers keep a machine's credentials), multicast and reserved ones are refused. Whoever starts the server opens the ones its workflows need:

```bash
java -jar target/baton.jar serve --allow-http '*.internal,10.20.0.0/16,127.0.0.1:9000'
```

| On the list | What it opens |
|---|---|
| `orders.internal` | That name, whatever address it has |
| `*.internal` | Every name under it, but not `internal` itself |
| `10.0.0.5`, `::1` | That address, also when it is reached by a name |
| `10.20.0.0/16` | Every address in the range |
| `orders.internal:8080`, `[::1]:8080` | Only that port |

What counts is the address a name leads to, not the name, and every address a name has must be open. The check is made three times:

- **When a workflow is saved**, if the host is written out. A host that is filled in from the run's data, or a name that leads nowhere yet, is left for the next check.
- **When the step runs**, each time it is tried. A refused call fails the step at once, without retries, and nothing is sent. Workflows saved before an address was closed are caught here.
- **At every redirect**, before it is followed.

A name cannot be pointed somewhere else between the check and the call: over http the call goes to the address that was checked, and over https a server that has no certificate for the name is sent nothing. `--demo` opens the server's own port on `127.0.0.1`, which one of the samples calls.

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
- **What.** Steps that have an `undo` and completed, or were [cut off](#a-step-that-was-cut-off) while they ran. A step that failed, was skipped, or never started is not undone, because as far as the engine knows it did nothing.
- **Order.** One at a time: first the steps that were cut off, the latest to start first, and then the completed ones in the reverse of the order they completed. The order is written to the journal before the first undo starts.
- **Retries.** Each undo has its own `retry` and `timeout_ms`, and the same rules as a step.
- **How it ends.** `COMPENSATED` when every undo completed. `COMPENSATION_FAILED` when an undo failed for good: the engine stops there and leaves the remaining steps in place rather than undoing an earlier step past a later one that is still standing. The run records which undo failed, why, and which steps were not undone.
- **A run with nothing to undo** fails or is cancelled exactly as it always did, and ends as `FAILED` or `CANCELLED`.

### A step that was cut off

Cancelling a run interrupts the steps that are running, and so does a run's own time limit. The card may have been charged although no answer came back. Nobody knows, so the engine assumes that it was, and runs the step's undo first. The same goes for a step with an attempt that was cut off when the engine stopped, and that has not succeeded since. A step still waiting for a place under a limit has not begun, and is left alone.

The reason is written to the journal with the order of the undos, under `cut_off`, and shown in the run's history and beside the step:

```json
{"t": "compensation_started", "reason": "CANCELLED", "steps": ["charge-card", "reserve-stock"],
 "cut_off": {"charge-card": "it was running when the run was cancelled, so whether it took effect is not known"}}
```

- **The step has to have stopped first.** Otherwise it could take effect after its undo. The undo waits until the interrupted step has ended, for at most 30 seconds.
- **The undo has to work without the step's output,** because there is none. An undo that reads it, as the two above do, is not run for a step that was cut off, since it would be sent with something missing. The other steps are still undone, `cut_off` says what was left, and the console lists it as something to check by hand. To have it undone, name the work by something known beforehand. An `http` step sends `RUN_ID/STEP_ID` as its `Idempotency-Key`, so if the service can refund by that key:

```json
"undo": {"type": "http",
         "params": {"method": "POST", "url": "https://payments.internal/refunds",
                    "body": {"idempotency_key": "{{run.id}}/charge-card"}}}
```

- **The undo may find nothing to undo,** if the step was cut off before it did anything. It should answer that with success: a `404` from an `http` undo is a failure, and stops the undoing.

### Retrying, cancelling and undoing by hand

**Retry and undo together**

| The run is | `retry` | `compensate` | `cancel` |
|---|---|---|---|
| `FAILED` | carries on from the failed step | undoes what it did | refused |
| `CANCELLED` | refused | undoes what it did | refused |
| `COMPENSATING` | refused | refused | stops the undoing where it is; the run becomes `COMPENSATION_FAILED` |
| `COMPENSATION_FAILED` | carries on undoing from the undo that failed; undos that completed are not run again | refused | refused |
| `COMPENSATED` | refused: its steps have been undone, so there is nothing to continue from. Start a new run | refused | refused |

A run started with a key keeps that key after it is undone, so a new run needs a new key.

**Leaving the choice to a person.** By default a workflow undoes automatically. With `"compensation": "manual"` at the top of the workflow, a run that fails stops as `FAILED` with its steps in place. Someone can then fix the cause and retry it from the failure, or decide it is lost and ask for it to be undone (`POST /api/runs/{id}/compensate`, or *Undo completed steps* in the console). Cancelling follows the same setting, and either way can be told what to do: `{"undo": true}` or `{"undo": false}` in the body of the cancel.

**What is refused when saving.** An `undo` on a `sleep` or `wait` step, which change nothing, or on a `map` step itself rather than in its `each`; an undo that is itself a `sleep` or `wait`; an undo with `needs`, `when` or an `undo` of its own; an undo that reads the output of a step not certain to have finished before its own; and `compensation` set on a workflow where no step has an `undo`.

**Undos run at least once**, like steps. If the process dies after an undo did its work but before that reached the disk, it runs again on restart, so make undos safe to repeat. The `http` type sends an undo its own `Idempotency-Key`, different from the step's and the same on every attempt.

![A run that failed and was undone: the graph numbers the steps in the order they were undone, and each undo's attempts are listed](docs/undo.png)

`--demo` includes this as `order-checkout`: about a quarter of its runs cannot get a courier and are undone, some after a refund that needs a few attempts, and a few get stuck on the refund until someone resumes them.

## Admin

The console's Admin page, and the `/api/admin` calls behind it, change how a running engine behaves. Nothing here needs a restart, and everything here survives one.

**Pausing**

- **The engine.** While it is paused nothing new starts: no step, no retry, no undo, and none of the steps waiting for a place under a limit. Steps that are already running finish and their results are recorded. Signals are still accepted, timers still run out, and new runs are still accepted; they wait. Resuming starts everything that became ready in the meantime. An engine stopped while paused is still paused when it starts again, and the steps that were cut off by the stop wait for the resume too.
- **One workflow.** New runs of a paused workflow are refused with `409` and a message that says it is paused. Runs of it that had already started carry on, and so do other workflows. A start that repeats a key already used still returns its run.

**Limits**

`--workers` is the number of steps that may run at the same moment when the engine starts. The Admin page can change that number, and give any workflow a smaller number of its own, while the engine runs. Raising a limit lets waiting steps in at once. Lowering one stops nothing: the steps already running finish, and the rest wait until the number running has dropped below it. The page shows, for the engine and for each workflow, how many steps are running and how many are waiting for a place.

**Journal and storage**

The page shows the size of the journal, how many events it holds, and the oldest record. *Compact now* rewrites the journal without the events of runs that have been forgotten, which otherwise happens by itself once they are more than half the file. *Retention* deletes finished runs older than a number of days: it first shows how many runs that is, and deletes exactly those when confirmed, not the ones that finished while the number was on the screen. Runs in progress are never deleted.

**Bulk actions**

For one workflow: retry every failed run from the step that failed, or cancel every run that is waiting for a signal. Each shows how many runs it would touch and asks before doing anything.

**Access keys**

A key is made on the Admin page with a name saying who or what it is for, and a role saying what it may do. It is shown once. The engine keeps only its SHA-256, in memory and in the journal, and checks a request against every key in constant time. As soon as one key exists, every call that reads or changes anything needs one (`Authorization: Bearer <key>`), and the console asks for one; the console that made the first key signs in with it. Revoking a key takes effect on the next call, and an event stream opened with it ends. When the last key is revoked the API is open again. A key given with `--key` at start-up, or in the `BATON_KEY` environment variable, which unlike an option does not show in the machine's list of processes, keeps working beside these, which is also the way back in if every key has been lost.

| Role | May do |
|---|---|
| `read` | See workflows, runs with their inputs and outputs, the figures, metrics and the event stream |
| `operate` | That, and start, signal, cancel, retry and undo runs |
| `admin` | That, and save, check and delete workflows, and everything on the Admin page and under `/api/admin` |

Saving a workflow takes an admin key because a workflow can send any of the server's secrets to any public address, and call the internal ones that were opened. A call that needs more than its key's role is refused with `403`, which names the role it needs, and nothing is done. The console shows what its key may do and leaves out the rest. The start-up key is an admin one, and so is every key made before there were roles. So that nobody is locked out, the first key has to be an admin one, and the last admin key cannot be revoked while others are left, unless the server was started with a key.

**Status and audit trail**

Status shows the version, how long the engine has been up, the Java version, the machine, how many steps are running out of how many may, memory, and what the last start found in the journal: how many runs it resumed and how many steps it had to restart. The audit trail lists every action taken on this page or through `/api/admin`, and every workflow deleted, newest first, with the time and the name of the key that made it. The newest 2,000 are kept.

**How it stays set.** A pause, a limit, a key and a deletion are events in the same journal as everything else, written before they take effect and applied by the same code when the journal is read again. When the journal is compacted, the settings are written once as they stand and the actions that led to them are kept as the audit trail.

## A standby

A standby is a second server with a data folder of its own, which copies the journal of the first, the primary, as it is written. It is started with the primary's address:

```bash
java -jar target/baton.jar serve --host 10.0.0.6 --data ./standby-data --follow http://10.0.0.5:7800
```

If the primary asks for a key, the standby needs one **with the role `admin`**, in `BATON_FOLLOW_KEY` or `--follow-key`. A `read` or `operate` key is refused: the journal holds the input and output of every run, the audit trail and the fingerprints of the access keys, and a standby can have the primary step down. Put TLS in front of the primary if the line between the two is not private.

While it follows, a standby has the same workflows, runs, settings and access keys, and its console and API can be used to look at them. It starts nothing, and refuses every change with `503` and the primary's address. `/api/health` answers `503` with the status `standby`, so a load balancer sends the traffic to the primary only. A standby that was stopped, or lost the line, goes on from the last record it has. One that starts empty, or so far behind that the primary has rewritten its journal since, gets a full copy. A primary has one standby at a time.

Start it with the same `--retain`, `--allow-http`, `--workers` and `BATON_SECRET_` variables as the primary, and with the same step types if you have your own: those are not in the journal, and count from the moment it is promoted.

### Promoting the standby

**This is done by a person, never automatically.** Two servers on a broken line cannot tell whether the other one is down or only out of reach, and if both worked, every step would be done twice.

```bash
curl -X POST 10.0.0.6:7800/api/admin/promote                              # the primary can still be reached
curl 10.0.0.6:7800/api/admin/promote -d '{"other_stopped": true}'         # it cannot
```

Or use *Promote* on the standby's Admin page. It takes an `admin` key.

- **If the primary answers,** it starts nothing more, gives the steps it is running five seconds to finish, and steps down. The standby fetches what it still lacks and takes over. Nothing is lost, so this is also how to move Baton to another machine.
- **If it does not answer,** the promotion is refused, unless the request says `other_stopped`. **Before you send that, make sure that the old primary is stopped and will stay so, or that it is cut off from every service its steps call.** Nothing in Baton can check this for you. While a primary that is only out of reach goes on working, its steps are done by both servers.

The new primary then picks up every run as an engine does after a restart. Waiting runs wait on, timers and retries are armed, and steps whose result is in its journal are not run again. A step that was running is run again with the `Idempotency-Key` it had before. Send clients to the new address yourself: Baton does not move one.

### What can be lost

The primary confirms a change when it is on its own disk. It does not wait for the standby, which is sent a record only after that. So if the primary is lost for good, **whatever it had confirmed and not yet sent is missing** from the standby: normally the last moments, and everything since the line broke if the standby was not connected. The Admin page of both servers and `baton_standby_behind_events` in the metrics say how far behind it is. What that means for a run:

- A run that was started in that window is not there. Starting it again with its key starts it once on the new primary, even if the old one had begun it.
- A signal is not there either, and the run waits for it again.
- A step that finished in that window is run again, with the same `Idempotency-Key`.

An orderly stop of the primary (Ctrl-C or TERM) finishes its running steps within `--drain` and then gives a connected standby up to two seconds to fetch the last records. It says so if the standby did not get them all.

### When the old primary comes back

It cannot take up its work, and it cannot put its journal in the place of the newer one:

- **It waits before it does anything.** That it has a standby is in its own journal, on disk before the standby gets its first record. An engine that finds this when it starts is *held*: it starts no step and no timer and refuses changes until its standby calls it to follow, which a standby that was promoted never does. An ordinary restart of the primary goes through this too, and takes about as long as the standby needs to call again.
- **It is told.** The new primary goes on calling the address it used to follow until it has an answer. The old one then notes in `standing.json`, beside its journal, that it was superseded, and stays so across restarts. This also stops an old primary that had never gone down and was only out of reach, steps in progress included, as soon as the line is back. Keep `--follow` in the new primary's start command until then: once promoted it no longer follows that address, and only uses it for this.
- **Journals have an order.** Each promotion begins a new *era*, a number and a random id, recorded in the journal. A server never takes records from one whose era is older, nor from a primary that lacks records it has itself, as after restoring an old disk.

If primary and standby are both down and only the old primary can be started, it stays held, because it cannot know. Promote it with `other_stopped` if the standby was not promoted. If the standby is gone for good while the primary runs, let go of it on the Admin page or with `DELETE /api/admin/standby`, or the primary will wait for it at its next start.

To make the old primary the new standby, start it with `--follow` and the new primary's address. Records that only it had are not merged. If there are any, its journal is kept as `journal.log.superseded-<time>` and a full copy takes its place.

Promote only one of the two. If both are promoted by hand while they cannot reach each other, neither era is newer and neither server gives way: the one that was the standby says so on its Admin page, and you have to stop one.

## Your own step types

Your own step types are Java lambdas, registered when the engine is created:

```java
var engine = new Engine(Path.of("data"), 64, 2000, Map.of(
    "send-email", ctx -> mailer.send(ctx.params().get("to").asText(), ctx.idempotencyKey())));
```

Throwing any exception fails the attempt, which is tried again if the step has a `retry`; `Steps.Fatal` says that trying again cannot help, and `Steps.Later` how long to leave it first.

To let `http` steps call internal addresses, add `Reach.allowing("10.0.0.0/8", "orders.internal")` as a last argument. The fence is around `http` steps only; your own types call what you write them to. Create the engine before the program first uses Java's own `HttpClient`, or start Java with `-Djdk.httpclient.allowRestrictedHeaders=host`: without that, a step that calls a name over plain http fails and says so.

A type registered this way can be used as an `undo` as well as a step; `ctx.undo()` says which of the two a call is. On a step that is [repeated](#repeating-a-step), `ctx.time()` says which time it is, and in a [`map`](#going-through-a-list) step `ctx.stepId()` is the step's id and the item's number, as in `embed/3`. A type written as a class rather than a lambda can also check its parameters when a workflow is saved (`validate`) and name the ones it reads (`reads`), so that a misspelt one is refused as it is for the built-in types.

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
| `GET /api/workflows/{name}?version=` | The newest version, or the one asked for |
| `DELETE /api/workflows/{name}` | Delete a workflow with all its versions. 409 while runs of it are in progress. Its finished runs are kept, and can still be read, retried and undone; saving a workflow of that name again carries on numbering its versions while any of those runs is remembered |
| `POST /api/workflows/{name}/runs` | Start a run: `input`, optional `key`. 201, or 200 if the key was already used |
| `GET /api/runs?status=&workflow=&q=&limit=&offset=` | List runs, newest first; `limit` is up to 500, and `offset` passes over that many to read further back. `q` finds text in a run's id, key, input or error. `status` is `running`, `waiting`, `completed`, `failed`, `cancelled`, `compensating`, `compensated` or `compensation_failed`, or several separated by commas |
| `GET /api/runs/{id}` | Steps, attempts, outputs and event history. For a run that was undone, `compensation` (why, the order, how many are done, what failed) and an `undo_state` on each step with every attempt. A step that was cut off as its run ended has `cut_off`, which says why |
| `POST /api/runs/{id}/signal` | `name`, `payload`. A signal that arrives before its step is kept for it, and a second of the same name before then is refused with 409; a name that no `wait` step of the run uses is refused with 400 and the names it does wait for, and one whose step has already had its signal, or was skipped, with 409 |
| `POST /api/runs/{id}/cancel` | Stop a run. What it did is undone if the workflow undoes automatically; `{"undo": true}` or `{"undo": false}` overrides that. On a run that is undoing, stops the undoing |
| `POST /api/runs/{id}/retry` | Continue a failed run from the failure, or a run whose undoing failed from the undo that failed |
| `POST /api/runs/{id}/compensate` | Undo the steps of a failed or cancelled run that completed or were cut off, and still stand |
| `GET /api/stats` | Counts, durations, failing steps, and the 20 steps that have waited longest for a signal; `waiting_count` is how many there are |
| `GET /api/metrics` | The same numbers as text for Prometheus to scrape: runs by status and by workflow, steps running and waiting for a place, the limit, retries, durations, journal size, whether the engine is paused, whether the journal can be written, whether this is the primary and how far behind its standby is. Run counts are of the runs the engine remembers, so they are gauges |
| `GET /api/events` | Server-sent stream that says when something changed |
| `GET /api/health` | For a load balancer or a monitor: 200 while the engine can do its work, 503 with the reason while it cannot write its journal, is shutting down or is not the [primary](#a-standby). A paused engine is well. Never needs the key |
| `GET /api/me` | The name and role of the key that makes the call |
| `GET /api/meta` | Version, whether a key is needed, whether sample data is on. Never needs the key |

Errors are `{"error": "..."}` with 400, 401, 403, 404, 405 (with an `Allow` header naming the methods the path takes), 409, 413 or 500, or 503 for a change that arrives while the engine is shutting down or cannot write its journal, or at a server that is not the [primary](#a-standby). With `--key`, or once an access key has been created, every call except `/api/meta` and `/api/health` needs `Authorization: Bearer <key>`. A `read` key may make the `GET` calls above, an `operate` key also those that start a run or act on one, and the rest take an `admin` key; see [Access keys](#admin).

The calls behind the Admin page:

```bash
curl -X POST localhost:7800/api/admin/engine/pause
curl localhost:7800/api/admin/limits -d '{"workflow": "order-checkout", "max_steps": 4}'
curl 'localhost:7800/api/admin/retention?days=30'
curl localhost:7800/api/admin/keys -d '{"name": "deploy pipeline", "role": "operate"}'
```

| Method and path | Purpose |
|---|---|
| `GET /api/admin` | Everything the Admin page shows: pause state, limits and what is in use, storage, keys, status, the newest 100 audit entries |
| `POST /api/admin/engine/pause` `…/resume` | Pause or resume the whole engine. 409 if it is already in that state |
| `POST /api/admin/workflows/{name}/pause` `…/resume` | Refuse new runs of one workflow, or accept them again |
| `GET` `POST /api/admin/limits` | Limits and current use. `{"max_steps": 32}` sets the limit for all workflows, `{"workflow": "name", "max_steps": 4}` for one. `null` removes a workflow's limit, or goes back to the start-up value |
| `POST /api/admin/compact` | Rewrite the journal now. Answers with its size before and after |
| `GET /api/admin/retention?days=N` | How many finished runs are older than N days, and the moment (`before`) the count was taken. 0 means every finished run |
| `POST /api/admin/retention` | `{"days": N}` deletes them. Add the `before` from the count to delete exactly what was counted |
| `GET /api/admin/bulk?action=&workflow=` | How many runs `retry_failed` or `cancel_waiting` would act on |
| `POST /api/admin/bulk` | `{"action": "retry_failed", "workflow": "name"}`, or `cancel_waiting`. Answers with how many runs it acted on |
| `GET` `POST /api/admin/keys` | List keys (name, role, first characters, when and by whom; never the key). `{"name": "...", "role": "read"}` creates one and answers with the key, once. `role` is `read`, `operate` or `admin`; left out, it is `admin` |
| `DELETE /api/admin/keys/{id}` | Revoke a key |
| `POST /api/admin/promote` | Make this server the primary. 409 if the other one could not be asked to step down; `{"other_stopped": true}` says that it is stopped. See [A standby](#a-standby) |
| `DELETE /api/admin/standby` | Let go of a standby that is gone for good, which makes room for another |
| `GET /api/admin/journal` `…/copy`, `POST /api/admin/step-down` | What a standby calls on its primary |
| `GET /api/admin/audit?limit=` | The audit trail, newest first, up to 2,000 entries |

## What "durable" means here

Each run is a list of events: `run_started`, `step_started`, `step_failed`, `step_completed`, `step_repeated`, `map_started`, `signal`, `run_finished` and a few more. Undoing has its own: `compensation_started` (with the order, and why a step that did not complete is in it), `undo_started`, `undo_failed`, `undo_completed` and `compensation_resumed`. One function applies an event to the run in memory, and it is the only code that changes state. Live operation and recovery both go through it, so a restarted engine is in exactly the state the journal describes.

The journal is a file of records, each `[length][crc32][payload]`. A record cut short by a crash fails its check on the next start and is dropped. A record that is complete but damaged ends the journal there as well, and since good records may follow it, everything from it on is first copied to `journal.log.damaged-<time>` beside the journal, and the start-up message and the Admin page say so. Only one process may open a data folder. A new journal can be read only by the user the engine runs as, since it holds the inputs, outputs and headers of every run; to let others read it, change its permissions, which a rewrite keeps.

**Steps run at least once.** The journal is flushed to disk every 20 ms, and before any API call that changes something returns. If the process dies after a step did its work but before that result reached the disk, the step runs again on restart. Write steps so that repeating them is safe; the `http` step's idempotency key is there for that. An attempt that was cut off by a stop does not count against the step's retry limit. An orderly stop (Ctrl-C, or the TERM signal a service manager sends) starts nothing new and first gives the steps that are running `--drain` seconds to finish and be recorded, so an ordinary deploy repeats only what takes longer than that.

The same holds while a run is being undone. A restart in the middle carries on with the undo it had reached: undos whose result is in the journal are not run again, the one that was cut off is, and the ones not yet started still happen, in the order first recorded.

**When the journal cannot be written**, because the disk is full for instance, nothing changes: a change asked for through the API is answered with 503 and the reason, and no run moves on. A step that finishes meanwhile keeps its result and offers it again every half second, so it is not done a second time. The engine carries on by itself, without a restart, once there is room; until then `/api/stats` has the reason under `storage.journal_error` and `/api/metrics` has `baton_journal_failing 1`.

Finished runs beyond `--retain` are forgotten, oldest first, and the journal is rewritten without them once they make up more than half of it.

What an administrator sets is durable in the same way. Each action is one `admin` event, written before it takes effect. Deleting old runs is one too, so the runs stay deleted even if the process stops before the journal has been rewritten without them.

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

258 tests: the condition language and placeholders, every validation rule, what is refused in a request and why, secrets that must not reach the journal, ordering, parallel steps, retries and backoff timing (and a server's `Retry-After`), time limits for steps and for whole runs, branching, signals (including ones that arrive early, too late or under the wrong name), cancellation, idempotent starts, versions, the concurrency limit, the HTTP API end to end, and the command line's messages for mistyped options. Restart behaviour is tested by closing an engine mid-run and opening a new one on the same folder: sleeping, waiting, retrying and interrupted steps all resume, and completed steps are shown not to run a second time.

The journal is tested against what goes wrong with files. Torn and corrupted tails are cut off or set aside. A stand-in for a disk that fills up writes half of a record and then fails, and the tests check that a step which finished meanwhile is recorded once there is room and not done again, that a cancel which could not be recorded interrupts nothing, that a rewrite of the journal which fails leaves the old one in use, and that everything reads back whole afterwards.

Repeating is tested against a server that is not ready at first: the step stops at the answer it waits for and at its maximum, and an engine opened on every prefix of the journal of such a run still ends with exactly as many times as allowed.

The standby is tested with two servers on 127.0.0.1, each with its own port and data folder. While following, both show the same runs, field for field, and the standby runs no step and refuses every call that changes something. Then the primary goes away: in the middle of a step, a wait, a sleep, a retry and the writing of a record, and once as a process that is killed. The standby is promoted and every run is finished, with the calls that reached the outside counted by idempotency key. One test cuts the line after every record of a run in turn. Others start the old primary again after the promotion, with and without a line to the new one, keep it running through the promotion, put it back to an older copy of its disk, and show what becomes of records that it had confirmed and not sent.

Going through a list is tested with lists of different lengths in the same workflow, items that finish out of order, fail, are undone or are interrupted, and, as above, an engine opened on every prefix of the journal, which has to run exactly the items with no result in it.

Where `http` steps may call is tested with names that are made up for the test and servers it starts itself: addresses of every closed kind, written in every form, are refused on saving and on running, a redirect into the network is not followed, and a call arrives at the address that was checked without the name being looked up again.

What the server refuses is tested as well as what it does: calls without a key, or with a revoked one; every route with a key of each role; changes sent by a page on another site and requests addressed to a name that is not the server's; bodies over the limit, unknown fields, and wrong methods.

Undoing is tested the same way: the order, retries, an undo that fails for good and is resumed, cancelling with and without undo, manual workflows, and stopping the undoing by hand. For restarts, one test stops the engine while an undo is running and checks that the finished undo is not repeated. Another records a whole undone run and then opens an engine on every prefix of its journal, as if the process had died after each event in turn, and checks that each one ends undone with every undo run exactly as many times as it still needed.

A step that was cut off is tested by cancelling a run while the step hangs after its effect: it is undone first, the journal on disk says why, and its undo does not start while the step is still at work, even one that ignores being interrupted. So are the cases that differ: a step still waiting for a place, one that failed, one cut off by a stop, a run out of time, items of a list, and an undo that needs the missing output. An engine opened on every prefix of such a run's journal still ends with the step undone.

Every Admin control has tests, and each is checked across a restart by closing the engine and opening a new one on the same folder: a paused engine is still paused and starts nothing, not even the step the stop cut off, until it is resumed; a paused workflow still refuses runs; limits still hold; keys still work and revoked ones still do not; deleted runs do not come back; and the audit trail is intact, also after the journal has been compacted. Limits are tested under load, with runs started from several threads at once and the number of steps running at the same moment recorded, overall and per workflow, before and after each change. The key tests read the journal file and check that no key is in it.

## Layout

```
src/main/java/dev/baton/
  Engine.java     runs, events, scheduling, recovery, administration, views
  Journal.java    checksummed append-only log
  Standby.java    following a primary, and taking its place
  Mark.java       the note beside a journal that is not a primary's
  Slots.java      limits on steps running at once
  Defs.java       reading and validating workflow definitions
  Expr.java       the condition language
  Template.java   {{placeholders}}
  Steps.java      step types
  Reach.java      where http steps may call
  Api.java        HTTP API and console files
  Demo.java       sample workflows and runs
  Main.java       command line
src/main/resources/ui/   the console (plain HTML, CSS and JavaScript)
```

## Limits

- One server does all the work, so one machine is the ceiling on throughput. A [standby](#a-standby) can take its place, but a person has to promote it, and what the primary had not sent by then is missing. There is one standby at a time, and no election.
- The console and the API of a standby are for looking only. Changes sent to it are refused, not passed on.
- Everything the engine remembers is held in memory; `--retain` bounds it.
- All state changes take one lock. That keeps the event order simple to reason about and is the reason for the throughput ceiling above.
- A step's output can be at most 256 KB, and its parameters, once their placeholders are filled in, 1 MB; neither may be nested more than 500 levels deep, and nor may a run's input. A step over one of these limits fails without being retried, and says which.
- Workflows are fixed graphs. One step can be [repeated](#repeating-a-step), and one step can be run [for each item of a list](#going-through-a-list), but not a group of steps together.
- Undos run one at a time, and a run that completed cannot be undone afterwards. A step that was [cut off](#a-step-that-was-cut-off) is undone only if its undo does not read what the step returns. A step that failed or ran into its own `timeout_ms` is taken to have done nothing, and is not undone.
- `http` steps are kept from internal addresses, not from public ones: there is no list of the only places they may call. Only let trusted people save workflows, since one can send any `BATON_SECRET_` value to any public address. If Java is told to use a proxy, where a call ends up is also up to the proxy.
- Keys are sent in clear text; put TLS in front for anything beyond a private network. A key's [role](#admin) holds for every workflow: there is no key for only some of them, and a `read` key sees the inputs and outputs of every run.
- Until a key exists (or `--key` is given), anyone who can reach the port can use the API, and can create the first key. The server listens on 127.0.0.1 unless told otherwise, and warns at start-up when `--host` makes it reachable from other machines with no key. While it is open like this, a change sent by a web page from another site is refused with `403`, so a page open in the same browser cannot drive the engine; the console itself, and clients such as curl, are not affected. For the same reason an open server answers only when it is addressed by an IP address, as `localhost`, or by the name given with `--host`: a page that points its own domain at 127.0.0.1 after it has loaded (DNS rebinding) is refused with `403`. To reach a server by another name, give it a key; with a key any name is accepted.
- Pausing a workflow refuses new runs of it; it does not hold back the runs already started. Pausing the engine does.

## Licence

MIT. Depends on [Jackson](https://github.com/FasterXML/jackson) (Apache 2.0) for JSON.
