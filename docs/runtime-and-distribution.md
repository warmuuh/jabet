# Runtime and distribution

This doc covers how `JabetRuntime` executes runs, what it means that a pod *owns* a run, how
leases, wake-ups and takeovers work, where async work runs, and how pods talk to each other.
External events (`signal`, HITL) build on this and are described in
[event-handling.md](event-handling.md).

## Mental model

- A **tree** is an immutable blueprint. Every pod builds the same tree and registers it under the
  same name.
- A **run** is data: `TreeState` (node memory and event inbox) and the blackboard, stored as a row
  in the `RunStore`.
- Exactly **one pod ticks a run at a time**: its **owner**, identified by the lease on the run row.
  On the owner, the run lives in memory with its own virtual thread.
- **Tasks are data too**: `TaskRequest(runId, treeName, nodeId, input)`. They can run on any pod
  that knows the tree, not only on the owner.
- Pods **never talk to each other directly**. All coordination goes through the shared store
  (Postgres): rows for state, `LISTEN/NOTIFY` for "something changed, look again".

```mermaid
flowchart TB
  subgraph PodA["Pod A"]
    RA["JabetRuntime<br />run threads, recovery thread"]
    WA["PostgresTaskExecutor<br />workers, heartbeat, listener"]
  end
  subgraph PodB["Pod B"]
    RB["JabetRuntime<br />run threads, recovery thread"]
    WB["PostgresTaskExecutor<br />workers, heartbeat, listener"]
  end
  subgraph DB["Postgres"]
    R[("jabet_run<br /><i>state, blackboard, version, lease</i>")]
    T[("jabet_task<br /><i>input, status, result, claim</i>")]
    E[("jabet_run_event")]
    N{{"NOTIFY channels<br />jabet_task_new / _done / _cancel<br />jabet_run_event / _released / _finished"}}
  end
  RA <--> R
  RB <--> R
  RA <--> E
  RB <--> E
  WA <--> T
  WB <--> T
  N -.-> WA
  N -.-> WB
  N -.-> RA
  N -.-> RB
```

## The run loop on the owning pod

`JabetRuntime.start(treeName, blackboard)` creates a fresh `TreeState`, inserts the run with
version 0 and a lease for this pod (`RunStore.create`), and starts a virtual thread
`jabet-run-<id>` that runs `Run.loop()`:

```
loop:
  fetchEvents()         → move pending store events into the inbox; a cancel request sets cancel requested
  cancel requested?     → tree.cancel, save CANCELLED (deletes the request), stop
  handover requested?   → save ACTIVE, release lease, stop
  result = tree.onTick(blackboard, treeState)
  terminal?             → save SUCCEEDED/FAILED (ends the lease), stop
  persist(ACTIVE)       → save if changed or the lease needs renewal
  unload due?           → park in the store, stop (see Unloading waiting runs)
  awaitNextTick(wakeUpRequest, unloadAt)
```

Only this thread touches the run's `TreeState` and blackboard (`TreeState` is not thread-safe).
Everything from outside goes through the run's **mailbox**, a `LinkedBlockingQueue`. Without
persistence, `signal` adds an entry that puts the event into the inbox on the run's thread; a local
`cancel`, `handOver()` and notifications add empty entries that only wake the thread. With
persistence, `signal` and `cancel` go through the store (see [Event handling](event-handling.md)),
whose notification wakes the owner. `JabetRun` handles hold no reference to this loop, only the run
id, so they work wherever the run is loaded.

### Wake-ups

`awaitNextTick` blocks on the mailbox at most

```
min( idleInterval,               // default 1 s, for leaves that poll by returning RUNNING
     leaseDuration / 3,          // with persistence: keep renewing the lease
     requestedWakeUp - now,      // e.g. a Timeout deadline (TreeState.requestWakeUpAt)
     unloadAt - now )            // with unloadAfter: when the run may be unloaded
```

and then applies **all** mailbox entries before the next tick. Ten notifications that arrive close
together therefore cause one tick, not ten. A run wakes up for these reasons:

| Source | Mechanism |
|---|---|
| A task of the run finished (on any pod), unless it is fire-and-forget (`skipNotify`) | `TaskCompletionListener` → `run.wakeUp()` |
| An event was signalled (from any pod) | `RunEventListener` → `run.eventsArrived()` |
| A semaphore slot was handed to the run (from any pod) | the store appends `RunStore.PERMIT_GRANTED`, which wakes the run like an event; without persistence the runtime wakes it directly |
| Without persistence: `signal` / `cancel`; on close: `handOver` | mailbox entry |
| A node's deadline (`Timeout`, `Retry` backoff, end of a `Cooldown` or `Delay`) | `requestWakeUpAt` shortens the wait |
| Nothing happened | idle interval / lease renewal timeout |

A wake-up is only a hint and carries no information. The run always re-ticks the **whole tree**,
and the nodes find out from their own memory what changed. An `asyncAction`, for example, polls its
`TaskId` on every tick. This is why a lost notification is never fatal: the next idle tick polls the
task and finds it finished. Events behave the same way: an idle wake-up also rechecks the store for
pending events, but at most every `notificationRecheck` (default 30 s), since lost notifications
are rare and the query would otherwise run on every idle tick.

### What a waiting run costs

A run that waits (e.g. 4 h for a human) stays loaded on its owner. It holds a virtual thread,
which is cheap, and keeps ticking at the idle interval. The copy in memory is only a working copy:
the wait itself is saved state (a `once` cache, a stateless `awaitEvent`, a `Timeout` with an
absolute deadline). If the pod dies, another pod takes the run over and keeps waiting. An answer
that arrives in between waits in the store (see [Takeover and recovery](#takeover-and-recovery)).
With Postgres, every idle tick runs roughly these queries:

- one `poll` query per pending async task,
- one `pendingEvents` query every `notificationRecheck` (30 s by default),
- one `save` every `leaseDuration / 3` (10 s by default) for the lease renewal; between renewals
  `persist` compares the encoded state with the last saved one and skips unchanged writes.

A run waiting for a human (no pending task) therefore costs little more than its lease renewals,
but it still holds its thread, state and blackboard on its pod, until it is
[unloaded](#unloading-waiting-runs).

### Unloading waiting runs

With persistence, a run that got no wake-up for `unloadAfter` (`Builder.unloadAfter`, default 3 × `leaseDuration` = 90 s; `keepRunsLoaded()`
turns it off) is unloaded: saved, *parked* in the store and dropped from memory. It is loaded
again, by any pod, when something happens to it. Hot runs (e.g. a quick sequence of LLM calls)
keep waking up and stay loaded, so they don't pay for a reload on every task.

A run stays loaded while

- a leaf polls: an `actionWithResult` returned `RUNNING` in the last tick
  (`TreeState.requestPolling`), so only idle ticks tell when it is done;
- its next deadline (`requestWakeUpAt`) is less than `unloadAfter` away;
- a wake-up is already waiting in its mailbox.

Every other `RUNNING` comes from a node that waits for something with a notification or a deadline
(task, event, timer), so nothing is missed while the run is unloaded. Conditions are not
re-evaluated periodically, though: a reactive guard that reads external state instead of the
blackboard only notices changes when the run wakes up.

`RunStore.park(runId, owner, wakeAt, waitingTasks)` releases the lease **without** the
`leaseReleased` notification (it isn't up for takeover) and records the next deadline (`wake_at`)
and the tasks the run waits for. Parked runs are neither takeover candidates nor counted as unowned;
`tryAcquire` unparks them. `JabetRun` handles keep working: `signal` and `cancel` append to the
store, whose notification makes the parking pod load the run again (or the sweep, see below), and
`awaitResult` reads the store.

Loading it again:

| Wake-up | Who loads the run |
|---|---|
| Task finished / event signalled | the pod that parked it (it keeps the run id in `parkedRuns`); the notification reaches every pod, the others ignore it, so there is no race |
| Deadline (`wake_at`) | the pod that parked it, through a local timer (`DelayQueue`) |
| Lost notification, or the parking pod is gone | the recovery loop of every pod (`reloadParkedRuns`, every `leaseDuration / 2`): `findParkedRuns` returns parked runs that are due (`wake_at` passed, pending events) or wait for tasks; `TaskExecutor.finishedTasks` tells which of those tasks are done; `tryAcquire` decides between pods |

Reloading is a takeover without cancelling orphaned tasks (the run was saved right before parking).
The parking pod registers the run in `parkedRuns` *before* parking and looks at the mailbox *after*
detaching, so a notification that arrives during unloading is either in the mailbox or finds the
parked run. Deadlines are compared with the store's time by the sweep and with the runtime's clock
by the local timer; a sweep that loads a run slightly early just finds the deadline not yet due and
keeps the run loaded until then.

Metrics: `jabet.runs.unloaded`, `jabet.runs.reloaded` (tag `reason`: `task`, `event`, `deadline`,
`sweep`); `jabet.runs.active` counts loaded runs only.

## Ownership and leases

"Pod A owns run X" means: the row of X in `jabet_run` has `lease_owner = 'A'` and `lease_until` in
the future, and pod A has X in its local `runs` map with a loop thread running.

The lease is the **only** coordination between owners. Nothing locks the run in the database
while it ticks. Instead, every write is conditional:

```sql
update jabet_run set state = ?, blackboard = ?, version = version + 1, lease_until = ? ...
 where run_id = ? and version = ? and lease_owner = ?
```

- **Version check (optimistic locking):** the save only succeeds against the version this pod has
  last written. A pod that resumes from an older state can't overwrite newer state.
- **Owner check:** a pod whose lease was taken over can't write anymore.
- **Renewal:** every save moves `lease_until` to `now + leaseDuration` (default 30 s). The loop
  saves at least every `leaseDuration / 3` even if nothing changed, so a healthy owner always has
  two renewals in reserve before its lease expires.
- **End:** a terminal status (`SUCCEEDED`, `FAILED`, `CANCELLED`) clears the lease. The run is
  never ticked or taken over again, and `signal` rejects events for it.

If a save fails with `RunConflictException`, another pod has taken the run over in the meantime. The
local run stops **without cancelling the tasks of its last saved state**: they belong to the run, not
the pod, and the new owner polls them. Tasks that the failed tick submitted are cancelled, as the new
owner doesn't know them. `awaitResult` and the run's handles are unaffected: they follow the run to
its new owner.

### Store outages

Any other exception from `RunStore.save` (e.g. the database is briefly unreachable during a
failover) is treated as transient. The run keeps its state in memory and retries the save with a
growing delay (50 ms, doubling, at most `leaseDuration / 6`), without cancelling anything. If the
store comes back in time, the run goes on as if nothing happened. If the next try would come after
the lease has expired, another pod may already own the run: the run then stops like on a conflict
(`RunConflictException`), keeps the tasks of its saved state running and cancels only those of the
unsaved tick. The next owner continues from the last saved state once the store is back.

A failing `pendingEvents` read only delays the events to a later tick. Errors of the tree itself and
of the codec (which won't go away by retrying) still fail the run: its tasks are cancelled, the
error is recorded as the run's `Failure` (node id null) and the run is saved as `FAILED` if the
store allows.

### Clocks

Leases are measured by the store: the runtime only passes the lease *duration*, and the store
computes expiry with its own time (`now()` in Postgres, the `Clock` given to `InMemoryRunStore`).
Like task claims, leases therefore don't depend on pod clocks, and a skewed pod can't take a run
over early. The runtime's `Clock` is still used for local timing: when to renew a lease (every third
of its duration), node deadlines, retention and event expiry.

## Takeover and recovery

With persistence, every runtime starts a `jabet-recovery-<owner>` virtual thread that calls
`recoverRuns()` every `leaseDuration / 2`:

1. `findTakeoverCandidates(trees, 100)`: active runs with no owner or an expired lease, of the
   tree versions this pod has registered (`TreeRef`: same name, version *and* fingerprint). Runs of
   other trees, of other versions, or of another structure of a version, are filtered in the store, so they can't fill the batch; pods with
   different trees can share one database, e.g. during a rolling deployment.
2. Skip runs that are already local.
3. `tryAcquire`: an atomic conditional update of the lease. If two pods race, exactly one wins.
4. Reload the row (after acquiring, so the state is the latest), decode state and blackboard, and
   start a local loop with the stored version.

The resumed run continues from the **last saved state**:

- **Async tasks** are found again via the `TaskId` in node memory. Postgres task rows outlive their
  pod, so the new owner polls them like the old one did. If the old owner was still running a task
  when it died, its claim expires and another worker runs the task again (see below).
- **Events** that arrived while nobody owned the run are fetched on start, because a new loop
  always checks the store once.
- **Deadlines** survive: `Timeout` stores an absolute deadline in its memory, so a 4 h timeout
  doesn't restart on the new pod.

| Situation | What happens | Typical latency |
|---|---|---|
| Graceful shutdown (`runtime.close()`) | Each run saves, **releases** its lease and stops; tasks keep running. The release is announced (`jabet_run_released`), and other pods with automatic recovery take the run over right away; the recovery round is the fallback. | about a notification round trip; ≤ `leaseDuration / 2` (15 s) if it is lost |
| Pod crash / network partition | The lease expires, then the next recovery round of another pod takes the run over. | ≤ `leaseDuration` + `leaseDuration / 2` (45 s) |
| Owner stalls (long GC pause) but comes back | Another pod may take the run over. The stalled owner's next save fails with a conflict and it stops. | n/a |
| Run thread interrupted (with persistence) | The run stops locally like on a conflict: no `tree.cancel`, the saved state, its tasks and its slots stay as they are, only the tasks of the unsaved tick are cancelled (`jabet.runs.lost{reason=interrupted}`). The lease isn't released (no store call on an interrupted thread), so the run is taken over once it expired. Without persistence an interrupted run is cancelled. | ≤ `leaseDuration` + `leaseDuration / 2` (45 s) |
| Store unavailable longer than the lease | The owner retries its save until the lease would expire, then stops locally without cancelling the saved tasks; another pod takes over once the store is back. | ≤ `leaseDuration` + `leaseDuration / 2` after the store is back |

A released lease is announced to all pods (`RunEventListener.leaseReleased`). Every pod with
automatic recovery tries to acquire the run, and one wins. A crashed pod releases nothing, so its
runs are only found by the recovery poll once their lease expired.

### Pod registry and orphaned work

Every runtime with persistence sends a heartbeat to the store (`RunStore.heartbeat(owner, trees,
podTimeout)`): its owner name and the tree versions it has registered, with the store's time. It
sends one at start, after each `register(...)` and every `leaseDuration / 3` on its
`jabet-heartbeat-<owner>` thread, also with `recoverAutomatically(false)`; `close()` removes the
entry. A heartbeat replaces the pod's earlier entry and deletes entries of other pods not seen within
`podTimeout` (default 3 lease durations, `Builder.podTimeout`, starter `jabet.pod-timeout`), so the
registry cleans itself up; pods that restart get a new owner name and their old entries expire.
`runtime.livePods()` lists the pods seen within the timeout. In Postgres the registry lives in
`jabet_pod` and `jabet_pod_tree`.

The cluster refresh (`refreshClusterMetrics()`, opt-in) uses it to find *orphaned* work: active runs
and pending tasks whose `TreeRef` no live pod has registered, see [metrics](metrics.md#cluster-gauges).
The registry isn't used for takeover: leases already decide that.

### What can happen twice

The owner saves only *after* a tick, so a tick's effects are lost if the pod dies before the save.
The new owner repeats that tick from the last saved state. The same holds for a stalled owner that
ticks once more before its save fails. As a result:

- **Synchronous leaves** (`action`, `condition`) may run again. Keep side effects in async tasks
  and guard them with `once`. Both survive only if their state was saved.
- **Tasks** submitted in a lost tick are submitted again under a new `TaskId`. Nobody would poll
  the old ones, so they are cancelled. A stalled owner cancels the tasks of a tick whose save failed.
  After a crash, the new owner calls `TaskExecutor.cancelOrphanedTasks(runId, keep)` when it takes
  the run over, where `keep` are the tasks its nodes wait for in the loaded state
  (`TaskNode.pendingTask`). An orphan may already have started or finished, so task work must still
  be **idempotent** (at-least-once, as with claim expiry).
  Fire-and-forget tasks are never in `keep` (no node waits for them), so one that is still open at
  a takeover is cancelled too; that's accepted for best-effort side effects.
- **Events** are not affected: they are deleted in the same transaction as the save (see
  [event-handling.md](event-handling.md)).

## Where async work happens

An async node (`asyncAction`, `choose`, and the agentic fragments built on them) has three parts
that run in different places:

| Part | Runs on | Sees |
|---|---|---|
| input function `bb -> input` | owner, run thread, during the tick | blackboard |
| work `input -> result` | **any worker pod** that registered the tree | only `input` and `TaskContext` |
| apply `(bb, result) -> ...` | owner, run thread, during a later tick | blackboard and result |

The node stores only the `TaskId` in its memory. On each tick it polls the executor: while the
task is `Pending` it returns `RUNNING`, and once the task has finished it applies the result and
clears its memory. `Unknown` (e.g. the task of an in-memory executor whose JVM is gone) and
`Failed` both turn into `FAILURE` and record a `Failure` in the `TreeState`: `Failed` carries the
kind (`ERROR`, `TRANSIENT`, `CANCELLED`) and exception type from the worker pod (the Postgres
executor stores them in `error_kind` / `error_type`), `Unknown` becomes kind `LOST`. The failure is
saved with the run's state, so `awaitResult` on any pod can report it.

### Finding the work on another pod

A worker on pod B gets only data: tree name and fingerprint, node id and the encoded input. To find the function,
it asks the `TaskWorkResolver` that the runtime attaches to the executor. The runtime indexes all
nodes of each registered tree by `NodeId` and returns `TaskNode.execute` of the node with that id.
The work therefore runs as pod B's copy of the same lambda, with pod B's services (its LLM client,
tool clients, `HumanChannel`). This is why all pods must build the same trees under the same names:
the node id is derived from the tree's structure, and a different structure would resolve a
different node. The resolver therefore only resolves tasks whose `TreeRef` (name, version and
`JabetTrees.fingerprint`) equals that of a registered tree version. A pod can register several
versions of a tree; each has its own node index, so a version-1 task runs version 1's lambda.

The executor runs the work inside `TaskContext.callWithin(request, ...)`, a `ScopedValue`, so the
work can read its `runId` (`Human.*` uses it to tell the channel where the answer must go).

### `InMemoryTaskExecutor`

Each task runs on its own virtual thread in the JVM that submitted it. `FutureTask.done()` calls the
completion listeners after the result is set, so a woken run sees the terminal status. `cancel`
interrupts the thread. Task state lives only in memory: after a takeover the new owner polls
`Unknown` and the node fails. Use it for single-pod setups and tests, not for runs that should
survive a crash with their tasks.

### `PostgresTaskExecutor`

Each pod runs a fixed set of virtual threads: `concurrency` workers (default 4), one heartbeat
and one `LISTEN` connection.

```mermaid
stateDiagram-v2
  [*] --> PENDING: submit<br />(insert + NOTIFY jabet_task_new)
  PENDING --> RUNNING: claim<br />(FOR UPDATE SKIP LOCKED)
  RUNNING --> RUNNING: heartbeat extends claimed_until
  RUNNING --> RUNNING: claim expired → reclaimed<br />by another worker (attempts + 1)
  RUNNING --> FAILED: claim expired after maxAttempts<br />(given up, NOTIFY jabet_task_done)
  RUNNING --> SUCCEEDED: finish<br />(NOTIFY jabet_task_done)
  RUNNING --> FAILED: work threw / no work function
  PENDING --> CANCELLED: cancel<br />(NOTIFY jabet_task_cancel)
  RUNNING --> CANCELLED: cancel → worker thread interrupted
```

- **Submit** inserts a `PENDING` row and notifies `jabet_task_new` in the same transaction. The
  owner doesn't run the task itself; any worker, including one of its own, may claim it.
- **Claim:** a worker atomically takes the oldest open task of a tree it knows
  (`(tree_name, tree_version, tree_fingerprint)` in `resolver.trees()`), using `FOR UPDATE SKIP LOCKED` so that workers don't
  block each other. Tasks that are `PENDING`, or `RUNNING` with an expired `claimed_until`, are
  claimable.
- **Heartbeat:** every `claimDuration / 3` the pod extends the claims of all tasks it is running.
  If the pod dies, the claims expire after `claimDuration` (30 s) and other workers run the tasks
  again.
- **Poison tasks:** every claim increments `attempts`. A task whose claim expires after
  `maxAttempts` claims (default 5) is not claimed again: the next worker looking for work sets it
  to `FAILED` ("gave up after N attempts", kind `ERROR`) and notifies `jabet_task_done`, so the
  waiting node fails and the tree can handle it. Without this, work that kills its worker (OOM)
  would go from pod to pod forever.
- **Finish** writes the result only `where worker = me and status = 'RUNNING'`. A worker whose task
  was reclaimed or cancelled meanwhile can't overwrite the result, and its late result is dropped.
  On success it notifies `jabet_task_done` with `"<runId> <taskId>"`, except for tasks with
  `skip_notify` (submitted by `fireAndForget`, `TaskRequest.skipNotify()`): nobody waits for them,
  so neither finishing nor giving up on them wakes the run.
- **Cancel** (called by the owner when a node is cancelled or preempted) sets `CANCELLED` and
  notifies `jabet_task_cancel`. The pod that runs the task interrupts the worker thread. Cancelling
  doesn't notify completion listeners, because the node that cancelled has already forgotten the
  task.
- **Rows are kept** after completion, so a new owner can still read the result of a task that
  finished during the handover. Every pod's recovery loop purges about once a minute (measured
  with database time): with `JabetRuntime.Builder.runRetention(...)` it deletes finished runs (with
  their leftover events) older than it and then all tasks of these runs, which are history but no
  longer needed for correctness; with `taskRetention(...)` it also deletes finished tasks of any run
  once they are older than it, which bounds the table for long-running runs but must stay above the
  longest time a pod may be down (an unread result would be lost). `retention(...)` sets both. Tasks
  of a run whose deletion failed halfway are only removed by a task retention.
- **Idle workers** wait on a semaphore that `jabet_task_new` notifications release. They also poll
  every `pollInterval` (1 s) in case a notification was missed. After a reconnect of the listener,
  and when a resolver attaches, all workers wake once to catch up.

## Semaphores

A `semaphore` node keeps its slots in the `RunStore` (`acquirePermit` / `releasePermit`), reached
through a transient handle the runtime puts on every loaded run's `TreeState`
(`TreeState.usePermits`; nodes never see the store itself). The holder is `(runId, nodeId)`.

- **Acquire** is atomic per `(name, key)`: Postgres locks the key's counter row in `jabet_permit`
  (an upsert that also stores the current limit), so two pods can't both take the last slot. A
  holder that asks again gets `Granted` again, a waiter its position; that is how the node checks
  its grant, and how a new owner after a takeover finds the slots of the run.
- **Handoff:** a release gives the slot to the oldest waiter of the key in the same transaction
  (`jabet_permit_waiter`, FIFO by `waiter_id`) and appends the internal event
  `RunStore.PERMIT_GRANTED` to that run. Like `CANCEL_REQUEST` it is a fixed marker, not
  codec-encoded; `fetchEvents` keeps it out of the inbox and the next save deletes it. So the grant
  reaches the waiter like any event: the `jabet_run_event` notification wakes it on its pod, a
  parked run is reloaded by the pod that parked it, and `findParkedRuns` (pending events = due) is
  the fallback. A waiting node neither polls nor requests a wake-up (except for its
  `acquireTimeout`), so waiting runs are unloaded like runs waiting for a human.
- **Strict FIFO** means a fresh run never takes a slot while others wait, and an orphaned run at the
  head of the queue holds its promoted slot until a pod takes it over.
- **Release on every path:** the node releases when its body finished and in `cancel`; a terminal
  `save` (`SUCCEEDED`, `FAILED`, `CANCELLED`) releases everything the run still holds or waits for
  in the same transaction (keys locked in `(name, key)` order), and `deleteFinishedRuns` too. Slots
  of runs that are no longer active are also cleaned up whenever their key is acquired or released.
- **Check after a load:** a saved state can claim a slot the store no longer gives the run (it was
  freed after the save, e.g. the body finished and released, then the pod crashed before the
  terminal save). So on its first tick after each load the node acquires the slots it holds once
  more (idempotent; a transient set on `TreeState` makes it once per load). If one is lost, the
  limit wins: the node cancels the body, frees the later slots (sorted order stays intact), waits
  for the lost slot with a new acquire timeout and starts the body from scratch once it has all
  slots again (`jabet.permit.lost`).
- **Store errors** are transient: an acquire or release that fails keeps the node `RUNNING` and
  retries after a second (`requestWakeUpAt`). A release that fails in `cancel` can't be retried; the
  slot is freed when the run ends.
- Unused counter rows are deleted, so unbounded keys (one per repository) don't pile up.

## Notifications between pods

All cross-pod communication is "write a row, then `NOTIFY` in the same transaction". Postgres
delivers a notification only after the commit, so a listener never sees a notification before the
row. Each notification is only a hint. The receiver reads the authoritative state from the table,
and a periodic poll covers lost notifications.

| Channel | Sent by | Payload | Who reacts | Fallback if lost |
|---|---|---|---|---|
| `jabet_task_new` | `submit` | task id | idle workers on all pods try to claim | workers poll every `pollInterval` |
| `jabet_task_done` | `finish` | `runId taskId` | the run's owner wakes up (others ignore it) | the owner's idle tick polls the task |
| `jabet_task_cancel` | `cancel` | task id | the pod running the task interrupts it | none: the task finishes, and its result is discarded |
| `jabet_run_event` | `appendEvent`, a semaphore handoff | run id | the run's owner fetches events | idle wake-up rechecks the store |
| `jabet_run_released` | `release` | run id | pods with automatic recovery try to take the run over | the recovery poll |
| `jabet_run_finished` | `save` with a terminal status | run id | pods waiting in `awaitResult` read the run's status and blackboard | `awaitResult` polls every `notificationRecheck` |

Takeovers after a crash are found by polling (`recoverRuns`). `runtime.awaitResult(runId)` (and
`JabetRun.awaitResult()`) works on any pod.

A full round trip in which pod A owns the run and pod B runs its task:

```mermaid
sequenceDiagram
  autonumber
  participant A as Pod A<br />run loop (owner)
  participant DB as Postgres
  participant B as Pod B<br />worker

  A->>A: tick: asyncAction input fn → RUNNING
  A->>DB: insert jabet_task PENDING + NOTIFY task_new
  A->>DB: save run (memory has taskId), renew lease
  DB-->>B: NOTIFY task_new
  B->>DB: claim (SKIP LOCKED) → RUNNING, claimed_until
  B->>B: resolve tree/nodeId → execute(input)<br />inside TaskContext
  loop every claimDuration/3
    B->>DB: heartbeat claimed_until
  end
  A->>DB: idle ticks: poll task (Pending), renew lease every lease/3
  B->>DB: finish SUCCEEDED + result + NOTIFY task_done
  DB-->>A: NOTIFY task_done(runId, taskId) → wakeUp
  A->>DB: poll → Succeeded(result)
  A->>A: apply result to blackboard, continue tick
  A->>DB: save run
```

## Threads per pod

| Thread (virtual) | Count | Purpose |
|---|---|---|
| `jabet-run-<runId>` | one per owned run | tick loop |
| `jabet-recovery-<owner>` | 1 (with persistence) | takeover polling every lease/2 |
| `jabet-heartbeat-<owner>` | 1 (with persistence) | pod registry heartbeat every lease/3 |
| `jabet-pg-run-events` | 1 | `LISTEN jabet_run_event`, `jabet_run_released`, `jabet_run_finished` |
| `jabet-pg-listener-<worker>` | 1 | `LISTEN` on the three task channels |
| `jabet-pg-heartbeat-<worker>` | 1 | extends the claims of running tasks |
| `jabet-pg-worker-<worker>-<n>` | `concurrency` | claim and run tasks |

## Without persistence

`JabetRuntime(services)` without `.persistence(...)` keeps the same loop, but nothing is saved,
there are no leases and no recovery thread, and `signal` delivers through the mailbox. Semaphore
slots live in the runtime (`InMemoryPermits`), so they only limit the runs of this runtime; a
release wakes the next waiter directly, and a run's end frees its slots. If the JVM
dies, its runs are gone. Use this mode for tests, demos and single-process apps.

## Sharp edges

- **Same tree versions on all pods.** Node ids derive from structure. Runs and tasks carry the
  tree's name, version and fingerprint, so a pod that doesn't have exactly that tree version doesn't
  take them: it neither resumes the runs nor claims their tasks. A changed tree therefore needs a new
  version, with the old one kept registered until `countActiveRuns()` shows no runs of it.
  Forgetting the version bump is detected (fingerprint mismatch): such runs wait for a pod with the
  tree they started with, and once no pod has it anymore, they are stranded (visible in
  `countActiveRuns()` and as orphaned work in the cluster gauges). The fingerprint can't see into lambdas: a changed lambda in the same
  structure and version still runs for old runs.
- **Pod clock skew** doesn't affect leases or task claims (both use database time), but it does
  affect node deadlines (`timeout`, `cooldown`, `delay`) when a run moves to a pod with another clock.
- **Lost ticks are repeated.** Side effects outside tasks can run twice, and tasks can run more
  than once (resubmits of a lost tick before its orphan was cancelled, expired claims). Make task
  work idempotent.
- **Handover latency:** a graceful shutdown is announced, so another pod takes over at once. After a
  crash it takes up to `leaseDuration + leaseDuration / 2`, as the lease has to expire first.
- **`InMemoryTaskExecutor` with persistence** survives restarts of the run, but not of its tasks:
  after a takeover, pending tasks are `Unknown` and their nodes fail.
- **Waiting runs aren't free unless unloaded.** A loaded run ticks every idle interval (polling its
  tasks) and renews its lease until it is unloaded (`unloadAfter`, 90 s by default).
