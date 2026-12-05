# Event handling

How external input such as a human's approval, a chat message or a webhook gets into a running
behavior tree, and why it arrives exactly once even when runs move between pods.

## The problem

A behavior tree only *pulls*: on every tick each node looks at the blackboard and its own memory
and returns `SUCCESS`, `FAILURE` or `RUNNING`. External input, on the other hand, is *pushed*, at
any time and from any process. A Slack callback that carries "approved" can land on a pod that
doesn't own the run, while the run is moving to another pod, or before the tree has even asked
the question. jabet needs to:

- accept the input on any pod,
- wake the run without polling,
- survive restarts and handovers without losing or duplicating the input,
- keep the tree stateless. Nodes hold no queues, and all state is in `TreeState` and the
  `RunStore`.

The answer is **events as data**: an event is a value that is stored with the run. The run's owner
moves it into the run's inbox, and a leaf node takes it from there.

## Building blocks

| Piece | Where | Role |
|---|---|---|
| `JabetRuntime.signal(runId, event)` | `runtime/` | The only entry point for external input. Works on any pod. |
| `RunStore.appendEvent` / `pendingEvents` / `save(..., consumedEventIds)` | `spi/` | Durable per-run event queue that belongs to the run row. |
| `RunEventListener` | `spi/` | Tells every pod "run X has new events". |
| `TreeState` inbox (`addEvent`, `takeEvent`) | `core/` | Events that the run has received but no node has taken yet. Serialized with the state. |
| `JabetAwaitEvent` (`awaitEvent`, `awaitEventWithResult`) | `core/` | Blocking leaf: `RUNNING` until a matching event is in the inbox. |
| `JabetPollEvent` (`pollEvent`) | `core/` | Non-blocking leaf for guards: drains all events of one type and never returns `RUNNING`. |
| `JabetCodec.encodeValue` / `decodeValue` | `spi/` | Events cross process boundaries, so they must be encodable. |

Events pass through three places on their way to a node:

```mermaid
flowchart LR
  S["signal(runId, event)<br /><i>any pod</i>"] --> Q["RunStore event queue<br /><i>jabet_run_event</i>"]
  Q -->|"fetchEvents()<br /><i>owner pod</i>"| I["TreeState inbox<br /><i>persisted with the state</i>"]
  I -->|"takeEvent()<br /><i>during a tick</i>"| N["awaitEvent / pollEvent"]
  N --> BB["Blackboard"]
```

## Lifecycle of an event (with persistence)

### 1. Signal: on any pod

`JabetRuntime.signal` encodes the event with the codec and calls `RunStore.appendEvent`. That call
does not need the run's owner and takes no lease, so any pod (or a webhook handler that only shares
the database) can deliver events.

- `appendEvent` only accepts events for **active** runs. For unknown or finished runs, `signal`
  returns `false`, so the integration can tell the user "this question is no longer open".
- `PostgresRunStore` inserts into `jabet_run_event` with `insert ... select ... where status =
  'ACTIVE'` and calls `pg_notify('jabet_run_event', runId)` **in the same transaction**. Postgres
  delivers the notification only after the commit, so a listener can never see a notification
  before the row is visible.
- `InMemoryRunStore` adds the event under its lock and calls the listeners after releasing it.

### 2. Notify: all pods, but only the owner reacts

Every runtime registers one `RunEventListener` with the store. When an event is appended, the
listener runs on every pod and looks the run up in its local `runs` map. Pods that don't own the
run ignore the notification. On the owner, `Run.eventsArrived()` sets `eventsPending = true` and
puts a wake-up into the run's mailbox, which makes the run's virtual thread return from
`mailbox.poll(...)` at once.

`PostgresRunStore` implements notifications with a dedicated `LISTEN` connection on a virtual
thread. `addEventListener` blocks until `LISTEN` is active, because otherwise an event signalled
right after the runtime starts could go unnoticed.

### 3. Fetch: owner moves events into the inbox

At the start of each loop iteration, before the tick, the run calls `fetchEvents()`:

```java
eventsPending = false;               // cleared *before* reading
for (StoredEvent e : store.pendingEvents(runId)) {
  if (unsavedEventIds.add(e.id())) { // each stored event only once
    treeState.addEvent(codec.decodeValue(e.event()));
  }
}
```

- The flag is cleared before reading. If an event is appended while the run reads, the
  notification sets the flag again and the next iteration fetches again. No event is skipped.
- The ids of the events read so far are collected in `unsavedEventIds`, and the next save deletes
  these rows.
- `eventsPending` starts as `true`, so a run that is started, resumed after a takeover or handed
  over always checks the store once. This is how events signalled **while no pod owned the run**
  get in: their notification reached nobody, but the row is still there.

### 4. Tick: a node takes the event

`TreeState.takeEvent(type, predicate)` removes and returns the **oldest** inbox event of the
given type that matches. The two leaves use it differently:

- **`awaitEvent`**: stays `RUNNING` until a match is there, then calls `apply(bb, event)` on the
  ticking thread (blackboard writes are safe here) and returns its result. If `apply` returns
  `RUNNING` or `null`, or throws, the node returns `FAILURE`. Events that arrived *before* the node
  was first ticked also count, so a quick answer is never lost.
- **`pollEvent`**: takes *every* event of the type, calls `apply` for each, and succeeds if one
  of them returned `SUCCESS`. Use it in guards of reactive composites, which must not block.

Neither node has memory (`EmptyNodeMemory`), and `cancel` / `reset` are no-ops. In particular,
**cancelling a waiting `awaitEvent` (e.g. by a `timeout`) leaves the inbox untouched.**

### 5. Save: state and event deletion in one transaction

After the tick, `persist` calls `RunStore.save(..., consumedEventIds = unsavedEventIds)`. The
store does the following in **one transaction**:

1. updates the run row (state, blackboard, version, lease), but only if version and owner match,
2. deletes the event rows with these ids.

This is what makes processing exactly-once. At every point in time an event is in one of two
places: in the store's queue, or in the saved `TreeState`, either still in its inbox or already
applied to the blackboard. Never in both, never in neither:

| Crash point | Result |
|---|---|
| after `appendEvent`, before fetch | Row is still there; the next owner fetches it on start (`eventsPending = true`). |
| after fetch/tick, before save | The tick's effects are lost with the in-memory state, the row is still there, and the new owner fetches and applies it again from the last saved state. |
| save fails with `RunConflictException` | Another pod owns the run. Nothing was deleted, and the new owner processes the event. |
| after save | The event is in the saved state (inbox or blackboard) and the row is gone. |

`persist` normally skips the write if neither state nor blackboard changed. A non-empty
`unsavedEventIds` forces the save, so fetched events never stay in both places.

Note what "consumed" means here: the store deletes an event once it has been **moved into the
inbox**, not when a node has taken it. Events that no node takes yet sit in the persisted inbox and
move with the state.

### Lost notifications

`LISTEN/NOTIFY` is not durable: events that are signalled while the listener connection
reconnects produce no notification. The runtime covers this case. When `awaitNextTick` times out
without a mailbox entry and the last check is at least `notificationRecheck` (default 30 s) ago,
it sets `eventsPending = true`, so the next iteration reads the store anyway. A lost notification
therefore only **delays** an event, by up to that interval. For an
[unloaded](runtime-and-distribution.md#unloading-waiting-runs) run, the recovery loop of every pod
finds parked runs with pending events (`findParkedRuns`, every `leaseDuration / 2`).

## Without persistence

Without a `RunStore`, there is no queue and no other pod. `signal` finds the run in the local
`runs` map and calls `Run.deliver(event)`, which adds a mailbox entry that runs
`treeState.addEvent(event)` **on the run's own thread** (`TreeState` is not thread-safe). The
entry also wakes the loop. The run applies all mailbox entries before its next tick, so the event
is in the inbox when the tree is ticked. `signal` returns `false` if the run isn't active in this
runtime.

## Example: a HITL approval end to end

`Human.approval(channel, name, question, onResponse)` is not a node type of its own. Like all
agentic primitives, it is a fragment built from a generic core node, `requestReply`, which sends a
request as a task and waits for the reply to exactly that request:

```java
requestReply(name,                                       // label: the question's name
    bb -> new Question(question.apply(bb),               // input: question text and the
        bb.getHumanConversation()),                      //   blackboard's conversation
    request -> send(channel, name, kind, request),       // task: HumanChannel.send(HumanRequest)
    (bb, conversation) -> bb.setHumanConversation(...),  // sent: the conversation the channel returned
    HumanResponse.class, HumanResponse::requestId,       // reply type and its correlation id
    onResponse)
  .kind("human-approval")
```

In the incident example it is wrapped in `timeout(4h, ...)`:

```mermaid
sequenceDiagram
  autonumber
  participant T as Run loop<br />(owner pod A)
  participant X as TaskExecutor<br />(any pod)
  participant C as HumanChannel<br />(e.g. Slack)
  participant H as Human
  participant B as Pod B<br />(webhook handler)
  participant S as RunStore

  T->>T: tick: requestReply computes question text, conversation<br />and a new request id
  T->>X: submit TaskRequest(runId, tree, nodeId, CorrelatedRequest(id, Question))
  T->>S: save state (task, request id), RUNNING
  X->>C: send(HumanRequest(runId, id, name, APPROVAL, text, conversation))<br />runId from TaskContext
  X-->>T: completion listener → wakeUp
  T->>T: tick: task done, conversation written back,<br />waiting for the reply → RUNNING
  T->>S: save, sleep (renew lease every lease/3)
  C->>H: "Roll back deploy 42?"
  H->>C: clicks Approve
  C->>B: callback
  B->>S: signal → appendEvent(runId, HumanResponse) + NOTIFY
  S-->>T: eventAppended(runId) → eventsPending, wakeUp
  T->>S: pendingEvents(runId)
  T->>T: inbox ← HumanResponse<br />tick: requestReply takes the one with its id, onResponse → SUCCESS
  T->>S: save(state, consumedEventIds = [id]) in one tx
```

Step by step:

1. **Asking.** On the first tick, `requestReply` reads the question text and the
   `HumanConversation` from the blackboard (ticking thread), creates a request id (`<nodeId>#<uuid>`) and submits a task with both
   (`CorrelatedRequest`). The id is in the node's memory and the task input, so the task can run on
   any pod, and running it twice sends the same id.
2. **Sending.** The task's work calls `HumanChannel.send` with a `HumanRequest` that contains the
   run id and the conversation (e.g. a Slack thread; `HumanChannels` routes by its type). The work
   has no blackboard; it reads the run id from `TaskContext.current()`, which the executor binds
   with `TaskContext.callWithin` (a `ScopedValue`). Tasks run at least once, so channels must
   tolerate duplicate requests. The channel returns the conversation to use from now on; once the
   task succeeded, the ticking thread writes it back to the blackboard (`sent` of `requestReply`),
   e.g. the thread that the first question opened.
3. **Not asking twice.** While the node is active, its memory holds the request id, so later ticks,
   including reactive re-ticks from the guard above, don't send again. The memory is part of
   `TreeState`, so a restarted or moved run doesn't ask again either.
4. **Waiting.** `requestReply` returns `RUNNING`. The run goes idle and wakes only for idle checks,
   lease renewals and the `timeout` deadline (`requestWakeUpAt`). The whole wait is data in the
   saved state, so it survives pod restarts and moves between pods with the run.
5. **Answering.** The channel's integration calls `runtime.signal(request.runId(),
   HumanResponse.approve(request, user))`, on any pod. It has to keep the request id with the
   question, e.g. in the value of a Slack button.
6. **Correlation.** The event reaches the owner as described above. `requestReply` only takes the
   `HumanResponse` whose `requestId` is the one it sent. Replies to earlier requests of the same
   node (same id prefix) are discarded from the inbox; other replies stay for other nodes.
7. **Result.** `onResponse` writes e.g. `confirmedBy` to the blackboard. The fragment succeeds if
   the answer is an approval and fails if it is a rejection. A `retry` around it starts a new
   attempt, and since a new loop iteration resets the subtree, the question is asked again, with a
   new request id.
8. **Timeout.** If nobody answers in 4 h, `timeout` cancels the subtree and fails. A late answer is
   still accepted by `signal` (the run is still active) and lands in the inbox, but it carries the
   old request id: no later question takes it, and the node's next activation discards it.

## Guards: reacting to events while something else runs

Events can also interrupt work. The incident agent puts a `pollEvent(ChatMessage.class, ...)` in
the first branch of a `reactiveSelector`. On every tick, while the investigation (second branch)
is `RUNNING`, the guard drains new chat messages, adds them to the blackboard and succeeds on
"false alarm". The selector then cancels the running investigation (and through it its tasks). The
guard has to be non-blocking, which is why there is a separate `pollEvent` and not
`awaitEvent` inside a selector.

What wakes the run in this case is the event itself: `signal` → notification → wake-up → tick.
A guard that only reads the blackboard has nothing that wakes the run when the input changes, and
would only notice the change at the next idle wake-up.

## Cancelling through the store

`runtime.cancel(runId)` (and `JabetRun.cancel()`) reuses the event path, so cancelling works like
`signal` on any pod, for parked runs and for runs whose owner is gone. Without persistence it goes
to the local run directly. With persistence it appends a cancel request to the run's events
(`RunStore.appendEvent`, false once the run finished). It is a fixed marker string, not a value
encoded by the codec, so codec settings like `JacksonCodec`'s allowed value types can't reject it.
The notification wakes the owner (or reloads the run on the pod that parked it); the parked-run
sweep and takeovers find it like any pending event. The owner recognises it in `fetchEvents`, keeps
it out of the inbox, cancels the tree and saves the run as `CANCELLED`, which deletes the request
in the same transaction.

There is no `run.update(lambda)` or `run.wakeUp()`: a lambda can't travel through the store, so
outside input is always an event, and runs wake up on their own when anything relevant happens.

## Sharp edges

These follow directly from the design. Keep them in mind when you build trees with events:

- **A lost tick asks again.** If the owner crashes after sending a question but before saving, the
  new owner asks again with a new request id (and cancels the old task if it hasn't run yet). An
  answer to the first message is then ignored as stale; the human has to answer the second one.
- **`pollEvent` takes everything that matches.** Every event it drains is gone, even if `apply`
  returned `FAILURE`. Without a match predicate that is every event of its type, so a guard that
  polls a type drains the events an `awaitEvent` elsewhere waits for (the guard runs first). Give
  the guard a predicate (`pollEvent(type, matches, apply)`) to leave the others in the inbox.
- **Unconsumed events stay until they expire.** Events that no node takes stay in the inbox (and
  so in every saved state) until the run ends, unless the runtime has an `eventExpiry`. Then they
  are dropped before a tick once they are older than that. The age counts from when the owner moved
  the event into the inbox (runtime clock), not from the `signal` call. Events added with
  `treeState.addEvent(event)` (no time) never expire.
- **Events are code-loading data.** The Jackson codec stores events like task values, with a class
  name envelope, and loads that class on decode. Only trusted parties may write to the store.
- **Same trees everywhere.** The pod that decodes an event must have the event class on its
  classpath, like every other value that moves between pods.
- **Latency is bounded by notifications.** In the normal case an event is processed right after
  its `NOTIFY`. If the notification is lost, it is processed at the next recheck (at most
  `notificationRecheck` plus an idle interval later; for an unloaded run, at the next sweep of the
  recovery loops). If the run has no owner (pod died), it waits until
  another pod takes the run over (up to the lease duration plus half a lease for the recovery
  loop).
