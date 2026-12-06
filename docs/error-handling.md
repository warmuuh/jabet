# Error handling

How errors in a tree turn into results, what the run remembers about them, and which nodes react
to them. Infrastructure faults (a store outage, a lost pod, a task that kills its worker) are
covered at the end. The mechanics behind them are in
[runtime-and-distribution.md](runtime-and-distribution.md).

## Errors are results

A behavior tree has no exceptions in its control flow. Every node returns `SUCCESS`, `FAILURE` or
`RUNNING`, and parents decide what a `FAILURE` means: a sequence stops, a selector tries the next
child, `retry` starts again. jabet keeps this: **an exception thrown by user code fails the node**.
That includes an action, a condition, the input / work / apply of an async action, an LLM call or
an event handler. Nothing above the leaf sees the exception.

What jabet adds is that the error isn't lost. The failing node records it as a `Failure` in the
run's `TreeState`:

```java
public record Failure(NodeId nodeId, FailureKind kind, String type, String message) { ... }
```

| Field | Content |
|---|---|
| `nodeId` | the node that failed; `null` if the runtime failed the run itself (see below) |
| `kind` | what went wrong, see [Failure kinds](#failure-kinds) |
| `type` | class name of the exception, after removing jabet's wrappers (`WorkFailedException`, `CompletionException`) |
| `message` | the exception's message, may be null |

Two things are *not* errors:

- **A plain `FAILURE`:** a condition that doesn't hold, an action or `apply` returning `FAILURE`,
  an LLM judge saying "no", a human rejecting. These are answers, and they record nothing.
- **Misuse of the library:** an invalid tree definition, an action returning `null`. These throw
  `JabetException` and fail the whole run (see [When the runtime fails a run](#when-the-runtime-fails-a-run)).

## Failure kinds

| Kind | Set when | Typical reaction |
|---|---|---|
| `ERROR` | user code threw, or a task failed, and nothing marked it as transient | fallback, or fail |
| `TRANSIENT` | the exception, or one of its causes, is a `TransientException` | retry with backoff |
| `LOST` | the executor doesn't know the task anymore (`TaskStatus.Unknown`), e.g. an in-memory executor after a restart | retry, which resubmits the task |
| `CANCELLED` | the task was cancelled by someone other than the node, e.g. an operator | usually fail |

`TransientException` is the one marker in core. Throw it (or wrap the real exception in it) for
errors that may go away when tried again later: rate limits, timeouts, an overloaded model.

```java
try {
  return client.query(input);
} catch (HttpTooManyRequestsException e) {
  throw new TransientException("rate limited", e);
}
```

Adapters do this mapping for their library. `SpringAiLlmClient` turns Spring AI's
`TransientAiException` (thrown once Spring AI's own retries are exhausted) into a
`TransientException`. It matches the class by name, so `spring-ai-retry` doesn't have to be on the
classpath. A new `LlmClient` or tool adapter should map its library's transient errors the same way.

## Failures across pods

The work of an async node may run on another pod, so the exception never reaches the node.
Executors report it as data instead:

```java
record Failed(FailureKind kind, String type, String message) implements TaskStatus { ... }
```

`TaskStatus.Failed.of(exception)` computes all three. `InMemoryTaskExecutor` and the test
executor use it directly, and `PostgresTaskExecutor` stores them in the `error_kind`,
`error_type` and `error` columns of `jabet_task`. When the owning pod polls the task, the node
records a `Failure` with the same kind and type as if the work had run locally.

## What the run remembers

`TreeState` keeps **the most recent failure** and a **count** of all failures in the run. Both are
part of the persisted state (both codecs encode them), so they survive a takeover.

- A newer failure replaces the older one.
- It is **not** cleared when a selector or `retry` recovers. Standard behavior tree libraries
  don't model errors at all, so jabet chose the simple rule. The one exception: an `onFailure`
  handler that succeeds clears it, because it handled the error explicitly.
- The count only grows. Nodes that need *their child's* failure remember the count before
  ticking the child and ask `treeState.failureSince(count)`: if the count grew, the most recent
  failure came from the child, otherwise the child failed plainly. `retry` and `onFailure` work
  like this, so an older failure elsewhere in the run is never mistaken for theirs.

### On the result

`FinishedRun.failure()` has the most recent failure of a `FAILED` run, and is empty for other
statuses. `awaitResult` on another pod decodes it from the stored state.

```java
FinishedRun<Incident> finished = runtime.<Incident>awaitResult(runId).get();
if (finished.status() == RunStatus.FAILED) {
  finished.failure().ifPresentOrElse(
      f -> log.warn("investigation failed at {}: {}", f.nodeId(), f),
      () -> log.info("investigation gave up without an error"));
}
```

Because of the "most recent" rule, the failure is usually, but not always, why the run failed. If a
fallback recovered from an error and the run later failed plainly, the older error is still shown.

## Reacting in the tree

The usual behavior tree tools work as before, and the newer ones use the failure's details.

### Fallbacks: `selector`, `forceSuccess`

A selector is the plain fallback: try the next child if one fails. `forceSuccess` makes a step
optional. Neither looks at *why* the child failed.

```java
.selector("hypothesis", options -> options
    .subtree(llm.call(Prompts::propose).thenApply(Incident::setHypothesis))
    .action(bb -> bb.setHypothesis(Hypothesis.unknown())))
```

### `retry` with a policy

`retry(n, child)` retries any failure right away. A synchronous child is retried within the same
tick. `retry(RetryPolicy, child)` adds a wait between attempts and decides which errors to retry:

```java
.retry(RetryPolicy.attempts(5)
        .withBackoff(Backoff.exponential(Duration.ofSeconds(1), Duration.ofMinutes(1)).withJitter(0.2))
        .retryOn(Failure::isTransient),
    attempt -> attempt.subtree(llm.call(...).thenApply(...)))
```

- **Backoff:** `Backoff.fixed(delay)`, or `Backoff.exponential(initial, max)` (doubling), and
  optionally `withJitter(fraction)` so that many runs hitting the same rate limit don't retry in
  lockstep. While it waits, `retry` returns `RUNNING`, keeps the due time in `RetryMemory` and
  asks the runtime to wake the run then. The wait survives persistence and a move to another pod.
  Time comes from the services' `Clock`.
- **`retryOn`:** applies to attempts that failed with an error. A non-matching error fails the
  retry at once, and that error stays the run's failure. Attempts that failed *plainly* (a judge
  saying "no") are always retried, as with `retry(n, ...)`.
- The child's subtree is reset before every attempt, so `once` caches inside it run again.

Typical predicates: `Failure::isTransient`, `f -> f.kind() != FailureKind.ERROR` (transient or
lost tasks), or matching `f.type()` against a specific exception class name.

### `timeout`

`timeout(duration, child)` cancels the child and fails once the deadline passes. The deadline is
absolute and persisted. **A timeout records no `Failure`**: it is a plain `FAILURE`, so `retryOn`
retries it and an `onFailure` handler gets `null` for it. The same holds for `Llm.budget` running out.

### `onFailure`: handling with context

`onFailure([name,] body, (failure, handler) -> ...)` is a fallback that knows what went wrong:

1. It runs `body`. If the body succeeds, so does the node, and the handler doesn't run.
2. If the body fails, the node keeps the body's `Failure` in its memory and hands it to the
   handler as a read-only `Local<Failure>` (see Locals in the README). It is `null` if the body
   failed without an error.
3. The handler runs, and **its result is the node's result**, like a selector's fallback.
   `SUCCESS` means it recovered, which also clears the run's recorded failure. To only react and
   still fail, wrap the handler in `forceFailure`.

Like every local, the failure is only readable on the ticking thread inside the handler: leaves'
code that runs as a task never sees the `TreeState`, so pass what a task needs through its
`input`. It is persisted with the run (`Failure` is a plain record, which both codecs handle), so
a handler that is still running after a restart or takeover reads the same failure. No blackboard
field is needed; if later steps outside the handler need the failure, write it to the blackboard
in the handler (`h.action(bb -> bb.setFailure(failure.get()))`).

**Notify and still fail.** Posting is a tool call, so it is an async action:

```java
.onFailure(
    body -> body.sequence("investigate", steps -> ...),
    (failure, handler) -> handler.forceFailure(notify -> notify
        .asyncAction(bb -> "Investigation failed: " + describe(failure.get()),
            tools.chat()::post, (bb, sent) -> { }))))

static String describe(Failure failure) {
  return failure == null ? "gave up without an error" : failure.message();
}
```

**Let a human decide.** If the handler asks with `Human.approval`, the answer decides the
outcome. Approving recovers and rejecting fails:

```java
(failure, handler) -> handler.subtree(Human.approval(humans, "continue-after-failure",
    bb -> "Investigation failed (" + describe(failure.get()) + "). Mark as handled?",
    Incident::recordDecision))
```

**Choose a strategy by error.** The handler is an ordinary subtree, so a selector with conditions
on the failure picks the strategy:

```java
(failure, handler) -> handler.selector(strategies -> strategies
    .sequence(smaller -> smaller
        .condition(bb -> failure.get() != null
            && "com.example.ContextTooLongException".equals(failure.get().type()))
        .subtree(smallModel.call(Prompts::summarize).thenApply(Incident::setSummary)))
    .forceFailure(giveUp -> giveUp.subtree(notifyTeam())))
```

**Compensate.** Undo the side effects of the steps that already ran, e.g. delete a draft or
release a lock, then fail. Put the compensating steps in a `forceFailure` handler. They only see
the blackboard, so the body has to record there what it did (a draft's id, the lock's name).

`onFailure` is a fallback, not a guard. It reacts once, after the body has failed. To stop a
running body when something happens (an abort message, a budget), use a reactive composite with a
condition in front of it.

### `ensure` / `resource`: releasing on every path

`ensure(releaseInput, body, release)` runs `body` and then `release`, on every path: after the body
succeeded, after it failed, and when the node is cancelled while the body runs. Cancelling covers
a reactive parent preempting it, a `timeout` above it, `run.cancel()` and a run the runtime fails
(all call `cancel` on the tree). `resource(acquire, releaseInput, use, release)` runs `acquire`
first; `use` and the release only run if it succeeded.

The cleanup is a **work function run as a task** (a `SideEffect`, like `fireAndForget`), not a
subtree: `cancel` is synchronous and has no blackboard, so it can't tick one. `releaseInput` reads
what the release needs from the blackboard **once**, right after `acquire` succeeded (or when the
body starts). The value is kept in the node's memory, so the release has it on cancel and after a
crash or takeover; like every task input it must be codec-friendly. A handle the body only creates
later must come from an `acquire` step.

- **The body finished:** the release runs as a regular task, the node is `RUNNING` until it is
  done and then returns the body's result. A crash while releasing resumes waiting for that task;
  the body doesn't run again.
- **The release failed:** after a successful body the node fails and records the release's
  failure. After a failed body the body's failure stays the recorded one; the release's error only
  shows in the `jabet.task` metrics.
- **Cancelled while the body runs:** the body is cancelled and the release submitted
  **fire-and-forget** (`skipNotify`). Nobody waits for it and its failure isn't recorded. It can
  be dropped like any fire-and-forget task: cancelled as orphan when another pod takes the run
  over before it ran, or lost when an in-memory executor shuts down. Handing a run over or losing
  it on a conflict doesn't cancel, so the next owner continues normally.
- **Cancelled while releasing:** the release task keeps running; cancelling a cleanup would
  defeat it.
- **`acquire` failed or was cancelled:** nothing is released. An acquire task interrupted too late
  may still create the resource.

The release runs at least once, on any pod, so it must be idempotent. A node re-entered while its
fire-and-forget release still runs doesn't wait for it; use a fresh handle per attempt.

## When the runtime fails a run

Some errors are not in a node's user code, and they fail the whole run: an invalid tree, an action
returning `null`, a value the codec can't encode. The runtime then cancels the run's tasks, records
a `Failure` with `nodeId == null` and saves the run as `FAILED` if the store allows. With
persistence, `awaitResult` on any pod sees `FAILED` with that failure; without, it completes
exceptionally with the error.

## Infrastructure faults

These are handled below the tree. The tree only sees their outcome, if anything:

| Fault | What happens | What the tree sees |
|---|---|---|
| `RunStore.save` fails (database briefly down) | The run retries the save with a growing delay while its lease lasts. If it can't save in time, it stops locally and leaves its saved tasks running for the next owner. | nothing, or the run continues on another pod from its last saved state |
| `pendingEvents` fails | The events are fetched on a later tick. | events arrive a little later |
| Pod dies | Another pod takes the run over after the lease expires; tasks whose worker died are claimed again. | nothing (lost ticks are repeated) |
| Task's worker dies on every attempt (Postgres) | After `maxAttempts` expired claims (default 5, `jabet.postgres.max-attempts`) the task fails with "gave up after N attempts", kind `ERROR`. | the node fails with that `Failure` |
| Task lost (in-memory executor after a restart) | `TaskStatus.Unknown` | the node fails with kind `LOST`; `retry` resubmits it |
| Another pod took the run over | `RunConflictException`: the run stops locally, the new owner continues. | nothing |

Tasks run at least once: after a takeover or an expired claim, work may run again. Keep task work
idempotent, especially when a retry or a compensating handler calls external systems.

## Writing nodes and adapters

- In a node, never catch an exception and drop it. Use `fail(treeState, e)` for exceptions and
  `failTask(treeState, status)` for a `Failed` / `Unknown` task status (`JabetAbstractNode`).
  Both record the failure and return `FAILURE`.
- A node that needs its child's failure remembers `treeState.failureCount()` before ticking the
  child (in its memory if the child may return `RUNNING`) and calls `failureSince(count)`.
- `TaskExecutor` implementations report errors with `TaskStatus.Failed.of(exception)` and
  cancellations with `TaskStatus.Failed.cancelled()`, so kind and type cross pods.
- Clients for external services (LLMs, tools) throw `TransientException` for errors worth
  retrying, or map their library's equivalent to it.
