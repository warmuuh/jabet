# jabet – Java Behavior Trees for agents

jabet runs LLM agents as behavior trees on the JVM ([introduction to behavior trees](https://www.behaviortree.dev/docs/learn-the-basics/BT_basics/)). LLM calls, tool queries and human approvals
are ordinary tree nodes that you combine with `retry`, `timeout`, `parallel` and reactive guards.

The catch: jabet is not only agentic logic in a behavior tree structure, it is also built to run
in distributed systems. The tree is an immutable blueprint, and everything a run knows (node
memory, blackboard, pending tasks, received events) is plain data that is persisted after every
tick. Slow work like LLM and tool calls runs as tasks that any pod can pick up, external events
(a chat message, a human's answer) are stored with the run, and each run is owned by one pod
through a lease. So an agent can wait hours for a human, survive a deployment or a crashed pod,
and continue on another pod, without you writing any of that plumbing. Backends are pluggable;
in-memory and Postgres are included.

> Status: early prototype; the API will change.

## At a glance: an incident copilot

A Grafana alert fires. The copilot suggests a root cause, checks it against metrics, logs and
deploys, and drops the hypotheses the evidence rules out. It asks the on-call engineer to confirm
the result before posting it. A "false alarm" in the incident channel stops it at any point.

```java
JabetNode<Investigation, ?> copilot = Jabet.<Investigation>tree(services, root -> root
    .reactiveSelector(top -> top
        // guard, re-checked on every tick: a "false alarm" message cancels whatever is running
        .pollEvent(ChatMessage.class, (bb, msg) -> msg.isFalseAlarm() ? SUCCESS : FAILURE)
        .sequence(investigate -> investigate
            .retry(4, attempt -> attempt.sequence(cycle -> cycle
                .subtree("propose hypothesis",                         // LLM proposes a root cause
                    llm.call(Prompts::proposeHypothesis).thenApply(Investigation::setHypothesis))
                .parallel("gather evidence", ParallelPolicy.REQUIRE_ALL, evidence -> evidence
                    .subtree(evidence(grafana::metrics))               // all tools at once,
                    .subtree(evidence(kibana::logs))                   // each optional and
                    .subtree(evidence(github::recentDeploys)))         // time-boxed
                .subtree("prove or disprove",                          // LLM as judge: fails → retry
                    llm.condition(Prompts::evaluate, Investigation::recordVerdict))))
            .subtree(Human.approval(humans, "confirm-root-cause",
                Prompts::confirmation, Investigation::confirm))        // durable wait for a human
            .subtree(Human.notify(humans, "post-root-cause",          // to the run's conversation
                Investigation::rootCausePost)))));

static Fragment<Investigation> evidence(Work<Hypothesis, Evidence> tool) {
  return source -> source.forceSuccess(optional -> optional.timeout(Duration.ofSeconds(30),
      bounded -> bounded.asyncAction(Investigation::getHypothesis, tool, Investigation::addEvidence)));
}
```

This is a shortened version of
[`IncidentInvestigationAgent`](jabet-examples/src/main/java/com/github/warmuuh/jabet/examples/incident/IncidentInvestigationAgent.java),
which also loads the incident, reads the channel and posts on abort.

```mermaid
flowchart TD
  root["<strong>reactiveSelector</strong>"]
  guard["<strong>pollEvent</strong> ChatMessage<br /><i>false alarm?</i>"]
  inv["<strong>sequence</strong><br />investigate"]
  retry["<strong>retry</strong> (max 4)"]
  cycle["<strong>sequence</strong><br />hypothesis cycle"]
  propose["<strong>llm.call</strong><br />propose hypothesis"]
  par["<strong>parallel</strong> (REQUIRE_ALL)<br />gather evidence"]
  grafana["forceSuccess → timeout(30s)<br /><strong>asyncAction</strong> Grafana"]
  kibana["forceSuccess → timeout(30s)<br /><strong>asyncAction</strong> Kibana"]
  github["forceSuccess → timeout(30s)<br /><strong>asyncAction</strong> GitHub"]
  judge["<strong>llm.condition</strong><br />prove or disprove"]
  human["<strong>Human.approval</strong><br />confirm root cause"]
  post["<strong>asyncAction</strong><br />post to chat"]

  root -->|"1st: re-checked every tick,<br />cancels running work"| guard
  root -->|2nd| inv
  inv --> retry --> cycle
  cycle --> propose
  cycle --> par
  cycle --> judge
  par --> grafana
  par --> kibana
  par --> github
  inv --> human
  inv --> post

  classDef llm fill:#e8dcff,stroke:#7c4dff
  classDef tool fill:#dcefff,stroke:#2f80ed
  classDef human fill:#ffe9d6,stroke:#f2994a
  classDef guard fill:#ffdede,stroke:#eb5757
  class propose,judge llm
  class grafana,kibana,github,post tool
  class human human
  class guard guard
```

Purple nodes are LLM calls, blue ones tool calls (tasks that run on any pod), orange the human,
red the guard that preempts everything else.

Here it runs on two pods that share a Postgres database. pod-a goes down for a deployment while
the copilot waits for the human
([`MultiPodDemo`](#on-two-pods), shortened):

```
pod-a started run 6c27ffaa-...
[pod-a] Grafana: loaded incident INC-7
[pod-b] LLM proposes: checkout-db is overloaded                        ①
[pod-b] Grafana: checkout-db CPU at 35%, connections normal            ②
[pod-a] Kibana: no database errors
[pod-a] GitHub: deploy abc123 of checkout at 10:02
[pod-a] LLM judges: disproven (database metrics are normal)            ③
[pod-b] LLM proposes: deploy abc123 introduced a NullPointerException in checkout
[pod-b] Kibana: NullPointerException since deploy abc123 at 10:02
[pod-a] LLM judges: proven (logs show the exception right after the deploy)
Human asked: Root cause of Checkout error rate above 5%: deploy abc123 ... Confirm?
pod-a shuts down (rolling deployment), the run waits in the database   ④
pod-b took over run 6c27ffaa-...                                       ⑤
Human: alice approves, the answer arrives on pod-b                     ⑥
[pod-b] Chat: posted to #inc-7: Root cause: deploy abc123 ... (confirmed by alice)
Run finished on pod-b with SUCCESS
```

1. **Agentic primitives are nodes.** `llm.call`, `llm.condition` and `Human.approval` come from
   `jabet-agentic`. They are built from generic core nodes, so `retry`, `timeout` and guards work
   on them like on any other node.
2. **Tasks run on any pod.** Every LLM and tool call is a task in the shared queue. The prefix
   shows which pod's worker ran it. Results come back as values, and only the pod that owns the run
   applies them to the blackboard.
3. **Composable control flow.** The judge fails the first hypothesis, so `retry` starts a new
   attempt. The disproven hypothesis stays on the blackboard and goes into the next prompt. A slow
   tool only costs its `timeout`, not the investigation.
4. **Stateless trees.** The tree is an immutable blueprint. A run's progress is a small, serializable
   `TreeState` (with the blackboard), saved after every tick. Waiting for a human takes no thread,
   only a row in the database.
5. **Runs move between pods.** pod-a releases its lease on shutdown, and pod-b continues from the
   saved state. If pod-a had crashed, pod-b would take over once the lease expired. The question is
   not asked again.
6. **Events are data.** The human's answer is signalled to the run on any pod, stored with the run
   and processed exactly once.

A reactive guard watches the run the whole time. With `-Dexec.args=false-alarm`, the single-pod
demo shows a chat message cancelling the running Honeycomb query mid-flight.

The full agent is in [`jabet-examples`](#example-incident-investigation); the sections below
explain each building block.

## Why behavior trees?

Graph frameworks such as LangGraph or Koog move a cursor from node to node along edges. A behavior
tree is evaluated from the root on every tick, and every node returns just
`SUCCESS`, `FAILURE` or `RUNNING`. That gives you:

- **Modular subtrees.** Leaves don't know their neighbours, so any subtree can be reused elsewhere
  without rewiring.
- **Composable resilience.** `Retry`, `Timeout` and `Fallback` wrap any node the way `try`/`catch`
  wraps a statement.
- **Preemption.** A reactive selector re-checks high-priority guards (for example "an engineer said
  *abort* in Slack") on every tick and cancels the work that is running.
- **Trees as data.** A tree can be rendered live, inspected, or put together at runtime (by an LLM,
  for example).

See [docs/comparison.md](docs/comparison.md) for a comparison with LangGraph and Embabel, and for
when jabet is (and isn't) the better choice.

## Design

| Concept      | Description                                                                 |
|--------------|-----------------------------------------------------------------------------|
| `JabetNode`  | Immutable node: `TickResult onTick(BB blackboard, TreeState treeState)`.    |
| Blackboard   | Your domain object (`BB`): incident, hypotheses, evidence, ...             |
| `TreeState`  | Per-run execution state: one `NodeMemory` per `NodeId`.                     |
| `NodeMemory` | Serializable record holding a node's state, e.g. `SequenceMemory(index)`.   |

Because nodes keep no state, one tree instance can drive thousands of concurrent runs, and
`TreeState` can be saved between ticks so a run can pause (waiting on a human, say) and resume
after a restart.

## Usage

```java
JabetNode<Incident, ?> tree = Jabet.<Incident>tree(root -> root
    .sequence(seq -> seq
        .action(bb -> bb.load())
        .selector(rootCause -> rootCause                       // first branch that succeeds wins
            .sequence(deploy -> deploy
                .condition(bb -> bb.hasRecentDeploy())
                .action(bb -> bb.checkDeploy()))
            .actionWithResult(bb -> bb.askHuman()))));         // may return RUNNING while waiting
```

| Node | Result |
|---|---|
| `action(Consumer<BB>)` | `SUCCESS`, or `FAILURE` if it throws |
| `actionWithResult(Function<BB, TickResult>)` | whatever the function returns; `FAILURE` if it throws |
| `condition(Predicate<BB>)` | `SUCCESS` if true, `FAILURE` if false or it throws |
| `sequence(...)` | runs children in order until one fails (AND) |
| `selector(...)` | runs children in order until one succeeds (OR, fallback) |
| `inverter(...)` | swaps `SUCCESS` and `FAILURE` of its child |
| `forceSuccess(...)` / `forceFailure(...)` | always `SUCCESS` / `FAILURE` once the child finishes |
| `once(...)` | runs the child once and keeps its result until reset; for side effects in reactive branches |
| `retry(n, ...)` | runs the child up to `n` times until it succeeds |
| `onFailure([name,] body, (failure, handler) -> ...)` | runs `body`; if it fails, runs `handler` with the body's `Failure` as a read-only [local](#locals); the result is the handler's, see [Errors](#errors) |
| `ensure(releaseInput, body, release)` | runs `body`, then the task `release(releaseInput(bb))` on every path (success, failure, cancel); the body's result, see [Errors](#errors) |
| `resource(acquire, releaseInput, use, release)` | like `ensure`, but runs `use` and the release only if `acquire` succeeded |
| `retry(policy, ...)` | like `retry(n, ...)`, with a `Backoff` between attempts (`RUNNING` while waiting) and `retryOn` to only retry some errors, see [Errors](#errors) |
| `repeat(n, ...)` | runs the child `n` times; fails as soon as the child fails |
| `repeat(name, n, (iteration, body) -> ...)` | like `repeat(n, ...)`, and gives `body` the 0-based iteration as a read-only [local](#locals) |
| `repeatWhile(condition, maxIterations, ...)` | runs the child while `condition` holds (checked before every iteration; `(bb, i) -> ...` also gets the number of iterations done so far); `SUCCESS` once it is false, `FAILURE` if the child fails or it still holds after `maxIterations` |
| `withLocal(name, initial, (local, body) -> ...)` | gives `body` a local value instead of a blackboard field, see [Locals](#locals); the body's result |
| `forEach(name, items, (element, body) -> ...)` | runs `body` for every element of the list `items(bb)`, one after the other, with the current element as a read-only [local](#locals); fails as soon as the body fails |
| `asyncActionWithResult(input, work, apply)` | like `asyncAction`, but `apply` returns `SUCCESS` or `FAILURE` |
| `awaitEvent(type, [match,] apply)` | `RUNNING` until a matching event is signalled to the run; then applies it and succeeds |
| `requestReply(input, send, [sent,] replyType, correlationOf, apply)` | sends a request with a new correlation id as a task, then `RUNNING` until the reply with that id arrives; `sent` applies the result of the send task (e.g. a message id) to the blackboard; `apply` decides the result; replies to its earlier requests are discarded |
| `choose(situation, decide, ...)` | decides as a task which one child to run (e.g. by an LLM), then runs only that child |
| `pollEvent(type[, matches], apply)` | non-blocking: applies all (matching) events of `type` in the inbox; `SUCCESS` if one of them returned `SUCCESS`, else `FAILURE`; others stay |
| `subtree(fragment)` | adds a reusable fragment (e.g. from `jabet-agentic`) at this position |
| `reactiveSequence(...)` | like `sequence`, but re-checks all children every tick; a failing earlier child cancels the running one |
| `reactiveSelector(...)` | like `selector`, but re-checks all children every tick; an earlier child that succeeds or runs cancels the running one |
| `asyncAction(input, work, apply)` | runs `work` in the background, `RUNNING` until done; `FAILURE` if any step throws |
| `fireAndForget(input, work)` | submits `work` as a task and succeeds right away, without waiting for it; best-effort side effects like a "still processing..." heartbeat (see below) |
| `parallel(policy, ...)` | ticks all children; `REQUIRE_ALL` or `REQUIRE_ONE` decides, the rest are cancelled |
| `timeout(duration, ...)` | `FAILURE` and cancels the child if it still runs after `duration` |
| `cooldown(duration, ...)` | after the child finishes, `FAILURE` without ticking it until `duration` has passed |
| `delay(duration)` | `RUNNING` until `duration` has passed since its first tick, then `SUCCESS`; e.g. wait before posting a heartbeat or polling again |

`fireAndForget` doesn't return `RUNNING`, so inside a `reactiveSequence` it doesn't preempt a long
task that comes after it. A heartbeat while an analysis runs:

```java
.reactiveSequence("analyse-with-heartbeat", s -> s
    .forceSuccess(f -> f
        .cooldown(Duration.ofMinutes(1), c -> c
            .fireAndForget("still-processing",
                bb -> bb.thread(),
                thread -> notifier.post(thread, "still processing..."))))
    .asyncAction("analyse", bb -> bb.input(), input -> analyse(input),
        (bb, result) -> bb.setResult(result)))
```

It is best-effort. The task runs at least once like every task (on any pod), but nobody waits for
it: its completion doesn't wake the run, and failures only show in the `jabet.task` metrics. It may
also be dropped (cancelled as an orphan when another pod takes the run over), or run after the run
has finished.

Every factory method takes an optional label as first argument, e.g.
`.action("load incident", bb -> bb.load())`, `.sequence("investigate", steps -> ...)` or
`.subtree("propose hypothesis", llm.call(...).thenApply(...))`. Fragments set a `.kind(...)` right after their
node. Labels are what `choose` offers as options and what tooling shows; a label given to
`subtree` replaces the fragment's own.

A fragment is a `Fragment<BB>` (a `Consumer<SingleNodeBuilder<BB>>` that defines one node), so a
reusable piece is a method returning a lambda:
`static Fragment<Incident> notifyTeam() { return node -> node.action(Incident::notifyTeam); }`.

Sequence and selector remember a `RUNNING` child and resume it on the next tick. Decorators wrap
exactly one child, e.g. `.retry(3, attempt -> attempt.sequence(...))`. `retry` and `repeat` reset
their child between iterations, which also clears `once` caches inside it.

### Locals

Short-lived values of a subtree (a loop counter, one round's input, the result that only the next
node reads) don't need a blackboard field. `withLocal` keeps such a value in its node's memory and
hands the body a `Local<T>` handle:

```java
.withLocal("round", () -> 0, (round, b) -> b
    .repeatWhile(bb -> bb.needsWork() && round.get() < bb.getMaxRounds(), 10, r -> r
        .sequence(s -> s
            .action(bb -> round.update(i -> i + 1))
            .subtree(reviewRound()))))
```

The value is created by `initial` when the body starts, persisted with the run's `TreeState` (so
it survives `RUNNING` ticks, restarts and takeover) and dropped when the body finishes or is
cancelled; a reactive parent that re-ticks a finished body starts with a fresh value. The name is
the node's label. Every `withLocal` has its own handle, so a reusable fragment can bring its own
state, and locals of the same name in sibling or nested subtrees don't clash.

`get`, `set` and `update` only work inside the body and on the ticking thread (the node binds the
handle while it ticks its child): anywhere else, also in work that runs as a task, they throw and
the node fails. Pass the value into a task through its `input`. Values go through the run's codec,
so keep them codec-friendly and immutable, and change them with `set` / `update` rather than in
place.

Loops provide locals too: `forEach` hands its body the current element and a named `repeat` the
0-based iteration, both read-only (as is the `Failure` an `onFailure` handler gets) (`set` throws, nest a `withLocal` for a mutable value per
element). Like the `withLocal` value, the element is kept in the loop's memory, so a running
element resumes with the same element after a restart even if the list changed:

```java
.forEach("chapter", bb -> bb.getOutline().chapters(), (chapter, b) -> b
    .subtree(writeChapter(chapter)))
```

For a plain iteration count `repeatWhile` hands it to the condition:
`.repeatWhile((bb, i) -> i < bb.getMaxRounds(), 10, ...)`.

### Async work

Slow steps (LLM and tool calls) are split into three functions, so that only the ticking thread
touches the blackboard:

```java
.parallel(ParallelPolicy.REQUIRE_ALL, evidence -> evidence
    .timeout(Duration.ofSeconds(30), t -> t
        .asyncAction(bb -> bb.hypothesis(),                    // input: read on the ticking thread
                     h -> honeycomb.queryTraces(h),            // work: runs on a virtual thread
                     (bb, traces) -> bb.addEvidence(traces)))) // apply: back on the ticking thread
    .asyncAction(bb -> bb.hypothesis(), h -> kibana.searchLogs(h), Incident::addEvidence))
```

The work function is a `Work<I, R>`, which may throw checked exceptions (e.g. `IOException` of a
tool client); any exception fails the node. Background work runs on the `TaskExecutor` of the tree's `JabetServices`. `Jabet.tree(...)` uses an
in-memory executor on virtual threads and the system clock. Pass your own with
`Jabet.tree(services, root -> ...)`, e.g. a fake clock in tests or, later, a distributed executor.
Cancelling an async action (directly, through `timeout`, or because a `parallel` was decided)
interrupts its thread.

### Errors

An exception in user code (an action, a condition, the input / work / apply of an async action)
fails the node, like in any behavior tree: handle it with a selector as fallback, `retry` or
`forceSuccess`. The error is not swallowed, though: the node records it as a `Failure` in the run's
`TreeState`, so it is persisted with the run and shows up on `FinishedRun.failure()`, also on other
pods.

```java
FinishedRun<Incident> finished = runtime.<Incident>awaitResult(runId).get();
finished.failure().ifPresent(f -> log.warn("investigation failed at {}: {}", f.nodeId(), f));
// Failure(nodeId=root/1/0, kind=TRANSIENT, type=com.example.RateLimitedException, message=429 ...)
```

A plain `FAILURE` (a condition that doesn't hold, a judge saying "no") is not an error and records
nothing. The state keeps the *most recent* failure; if a fallback recovered from it and the run
fails later without an error, that older failure is still reported.

The `kind` says what went wrong:

| kind | when |
|---|---|
| `ERROR` | user code threw (or a task failed) |
| `TRANSIENT` | user code threw a `TransientException`, or an exception caused by one (rate limits, timeouts). `SpringAiLlmClient` turns Spring AI's `TransientAiException` into one |
| `LOST` | the executor doesn't know the task anymore, e.g. after a restart; retrying resubmits it |
| `CANCELLED` | the task was cancelled by someone else |

Kind and exception type survive a task that ran on another pod (`TaskStatus.Failed` carries them).

`retry` with a `RetryPolicy` uses them: wait between attempts and only retry what may go away.

```java
.retry(RetryPolicy.attempts(5)
        .withBackoff(Backoff.exponential(Duration.ofSeconds(1), Duration.ofMinutes(1)).withJitter(0.2))
        .retryOn(Failure::isTransient),                       // an invalid prompt fails at once
    attempt -> attempt.subtree(llm.call(...).thenApply(...)))
```

While waiting, `retry` is `RUNNING` and asks the runtime to wake the run up when the next attempt is
due; the wait is part of the persisted state, so it survives a move to another pod. `retryOn` only
filters errors: a plain `FAILURE` of the child (e.g. a judge saying "no") is always retried.

To react to a failure with context, use `onFailure`. It is a fallback that knows what went wrong:
the handler gets the body's `Failure` as a read-only [local](#locals) (null if the body failed
without an error), and its result is the node's result.

```java
.onFailure(
    body -> body.sequence("investigate", steps -> ...),
    (failure, handler) -> handler.forceFailure(notify -> notify  // tell the team, then still fail
        .action(bb -> bb.post("Investigation failed: " + failure.get().message()))))
```

A handler that succeeds has recovered, which also clears the run's recorded failure. Branch on
`failure.get().kind()` in the handler to pick a strategy, e.g. a smaller model on a context-length error.

To release a resource on every path, use `ensure` or `resource` instead of pairing the release by
hand. The release also runs when a reactive parent, a `timeout` above or `run.cancel()` stops the
body, which an `onFailure` handler doesn't:

```java
.resource("sandbox",
    acquire -> acquire.asyncAction(bb -> bb.pr(), sandboxes::launch, StoryRun::setSandboxId),
    bb -> bb.getSandboxId(),                                  // read once, after acquire succeeded
    use -> use.timeout(timeout, t -> t.requestReply(...)),
    sandboxes::release)                                       // a task: must be idempotent

.ensure(bb -> bb.getClaim(),                                  // read once, when the body starts
    body -> body.requestReply(...),
    claims::release)
```

The release is a work function run as a task, not a subtree: `cancel` can't tick a subtree. The
result is the body's once the release finished; a failing release fails a successful body. When
the node is cancelled, the release is submitted fire-and-forget (nobody waits for it).

See [docs/error-handling.md](docs/error-handling.md) for the rules behind failures, more handler
patterns (human decision, compensation) and how infrastructure faults are handled.

### Preemption

Reactive composites start from the first child on every tick, so guards keep supervising running
work:

```java
.reactiveSelector(sel -> sel
    .sequence(abort -> abort                                   // checked on every tick
        .condition(bb -> bb.chatSays("false alarm"))
        .action(bb -> bb.reply("Aborting investigation.")))
    .reactiveSequence(investigate -> investigate
        .condition(bb -> bb.tokenBudgetLeft())                 // checked on every tick
        .once(o -> o.asyncAction(bb -> bb.incident(), llm::proposeHypothesis, Incident::setHypothesis))
        .asyncAction(bb -> bb.hypothesis(), honeycomb::queryTraces, Incident::addEvidence)))
```

When the abort guard succeeds, the running Honeycomb query is cancelled (its thread is interrupted).
Children before the running one are ticked again on every tick, which is what you want for
conditions. Wrap actions there in `once(...)`: otherwise they run again, and an async step that
restarts preempts the work after it.

### Semaphores

`semaphore` limits how many runs use a scarce resource at the same time, per key: sandboxes per
team, one run per repository, a shared API key. The node takes a slot before it ticks its body and
frees it on every path (body finished, cancel by a reactive guard, `timeout` or `run.cancel()`, end
of the run):

```java
.semaphore(Permit.of("sandbox-per-team", StoryRun::getTeam, 3), body -> body
    .subtree(worker(...)))

// several slots, taken in a fixed order (by name and key), so runs can't deadlock
.semaphore(List.of(
        Permit.of("team", StoryRun::getTeam, bb -> limits.forTeam(bb.getTeam())), // limit from config
        Permit.of("repo", StoryRun::getRepo, 1).acquireTimeout(Duration.ofHours(1))),
    body -> ...)
```

- A run without a free slot **waits durably**: it holds no thread, can be unloaded, and the run
  that releases a slot hands it straight to the oldest waiter of the key (FIFO), on any pod.
- Keys (`String.valueOf` of the key function) and limits are read once, when the node starts. A
  raised limit takes effect at once; a lowered one only as slots are released (holders are never
  revoked).
- A slot belongs to the run (and node), not to a pod: after a takeover the run keeps it. When the
  run finishes, fails, is cancelled or deleted, the store frees everything it still holds.
- The body never runs without its slots: after a load the node checks them once more. If the
  store lost one (it was freed under the saved state), the body is cancelled and starts from
  scratch once the slot is free again (`jabet.permit.lost`).
- `acquireTimeout` fails the node with a recorded `PermitTimeoutException` if it waits longer.
- A nested semaphore on the same key in the same run takes a second slot.
- `runtime.permitStatus(name)` lists holders and waiters per key; the wait time is the timer
  `jabet.permit.wait`, held and waiting slots are cluster gauges ([docs/metrics.md](docs/metrics.md)).

Without persistence the slots are per runtime. With persistence they live in the `RunStore`
(Postgres: `jabet_permit*` tables), see
[docs/runtime-and-distribution.md](docs/runtime-and-distribution.md#semaphores).

### Tree state

The builder assigns path-based node IDs (`root`, `root/0`, `root/1/0`, ...), so a stored
`TreeState` still matches the tree after it is rebuilt, as long as the structure is unchanged.
`JabetTrees.fingerprint(tree)` hashes that structure (node types, nesting, labels and kinds; not
lambdas or settings like retry counts). The runtime stores it with every run and task and only
resumes a run, or runs a task, with a registered tree of the same name, version *and*
fingerprint, so a changed tree never misreads the state of a run that started with the old one.

### Changing a tree: versions

To change a tree while runs are in progress, register the changed tree as a new version and keep
the old one until its runs have finished. New runs start with the latest version; running ones stay
on the version they started with, also when they move to another pod:

```java
runtime
    .register("incident", 1, IncidentAgentV1.tree(services), Incident.class)  // until its runs are done
    .register("incident", 2, IncidentAgent.tree(services), Incident.class);   // new runs

runtime.countActiveRuns();  // {incident@1#3f9c…=4, incident@2#a71e…=12}: v1 can go at 0
```

`register(name, tree, type)` registers version 1. Bump the version for any change that a running
run must not see: a changed structure (it changes the fingerprint, and a pod with only the changed
tree would leave the old runs alone), but also changed behavior in the same structure (a lambda,
a prompt), which the fingerprint can't detect. All pods must register the same versions. During a
rolling deployment, old pods keep running the version-1 runs and their tasks, new pods take new
runs and pick up version-1 runs that old pods hand over. `countActiveRuns()` counts runs of all
pods; a version that no pod registers anymore but still has runs points to runs that were stranded.

### Running trees

`JabetRuntime` runs each tree run on its own virtual thread and only ticks when something can
change the outcome: a task of the run finished, a node's deadline is reached (e.g. `timeout`), or
an external event arrived. There is no busy polling; leaves that poll by returning `RUNNING` are
ticked again after an idle interval (default 1 second). With persistence, waiting runs are
unloaded after a while (see [Persistence and several pods](#persistence-and-several-pods)).

```java
JabetServices services = JabetServices.defaults();
JabetNode<Incident, ?> tree = Jabet.tree(services, root -> ...);   // build once, share
JabetRuntime runtime = new JabetRuntime(services)                   // same services as the tree
    .register("incident-investigation", tree, Incident.class);

JabetRun<Incident> run = runtime.start("incident-investigation", incident);

FinishedRun<Incident> finished = run.awaitResult().get();   // also if the run moved to another pod
// finished.status(): SUCCEEDED, FAILED or CANCELLED; finished.blackboard(): the final blackboard
// finished.failure(): for FAILED runs, the error that made a node fail (see "Errors")

// a handle for any run id, e.g. rebuilt from a REST request on another pod
JabetRun<Incident> same = runtime.run(runId);
same.signal(new ChatMessage("carol", "false alarm"));   // = runtime.signal(runId, event), see "Events"
same.cancel();                                          // = runtime.cancel(runId); false if unknown or finished
```

A `JabetRun` is only a reference (runtime + run id): every method goes through the runtime, so a
handle works on any pod, whether the run is loaded there, parked or owned by another pod. Only the
run's thread touches the blackboard: change it from outside by signalling an event the tree
consumes. `cancel` cancels whatever runs in the tree and ends the run as `CANCELLED`; with
persistence it is stored with the run like an event, so it also reaches unloaded runs and runs on
other pods. `runtime.isLoaded(runId)` tells whether the run is loaded in this runtime right now.

### Events

External input (a human's answer, a new chat message, a webhook) reaches a run as an event:

```java
.timeout(Duration.ofHours(4), wait -> wait
    .awaitEvent(Approval.class,
        (bb, approval) -> approval.request().equals("deploy-fix"),
        (bb, approval) -> bb.setApproved(approval.approved())))

runtime.signal(runId, new Approval("deploy-fix", true));   // from any pod
```

Events wait in the run's inbox (part of `TreeState`) until an `awaitEvent` takes them, so an event
that arrives early is not lost. With persistence, `signal` stores the event in the `RunStore` and the
owning pod picks it up; it is removed in the same transaction that saves the state containing it.
Events nobody consumes stay until the run ends, or until they are older than the runtime's
`eventExpiry(Duration)`.
See [docs/event-handling.md](docs/event-handling.md) for how events travel to the run and why
each is processed exactly once.

Work functions can find out which run they work for through `TaskContext.current()`, e.g. to tell an
external system where to send its answer.

### Agentic primitives (`jabet-agentic`)

Ready-made fragments for LLM calls and human-in-the-loop, added with `.subtree(...)`. The `Llm`
fragments come from an `Llm` bound to a client; the prompt says which type the answer is converted
to (`LlmPrompt<T>`, `String` for text):

```java
Llm<Incident> llm = Llm.using(new SpringAiLlmClient(chatClientBuilder.build())); // springai package
HumanChannel humans = ...;                                          // InMemoryHumanChannel in tests

Jabet.<Incident>tree(services, root -> root
    .retry(5, attempt -> attempt
        .sequence(cycle -> cycle
            .subtree("propose hypothesis", llm
                .call(bb -> LlmPrompt.of(SYSTEM, "Incident: " + bb.summary() + "\nPropose a hypothesis.",
                    Hypothesis.class))
                .thenApply(Incident::setHypothesis))
            .subtree("prove or disprove", llm.condition(
                bb -> LlmPrompt.user("Does " + bb.evidence() + " confirm " + bb.hypothesis() + "?"),
                Incident::recordVerdict))
            .timeout(Duration.ofHours(4), t -> t
                .subtree(Human.approval(humans, "apply-fix",
                    bb -> "Apply fix for " + bb.hypothesis() + "?",
                    (bb, response) -> bb.setApprovedBy(response.responder())))))));
```

| Fragment | Behavior |
|---|---|
| `llm.call(prompt).thenApply(apply)` | async LLM call; the answer (structured output, or text for `LlmPrompt<String>`) is applied to the blackboard |
| `llm.condition(question[, onVerdict])` | LLM as judge: `SUCCESS` if its `Verdict` holds, `FAILURE` otherwise |
| `llm.withTools(tools).call(prompt).thenApply(apply)` | the LLM may call tools (e.g. Spring AI `@Tool` objects) until it answers; kind `llm-agent` |
| `llm.selector(situation, options)` | the LLM picks one of the labeled options to run, based on the situation |
| `Llm.budget(maxTokens, body)` | runs `body` while the blackboard's token usage stays below `maxTokens`, cancels it (`FAILURE`) once used up |
| `Human.approval(channel, name, question, onResponse)` | asks once, waits for the answer; `SUCCESS` if approved, `FAILURE` if rejected |
| `Human.input(channel, name, question, onAnswer)` | asks once, waits for a text answer |
| `Human.notify(channel, name, message)` | posts a message, nothing is expected back; `SUCCESS` once sent |

Fragment nodes carry a kind (`llm`, `llm-agent`, `llm-condition`, `llm-selector`, `llm-budget`,
`human-approval`, `human-input`, `human-notification`) for tooling.

Token usage: if the blackboard implements `LlmUsageTracking` (a `getLlmUsage` / `setLlmUsage` pair
holding an `LlmUsage`), every `Llm` fragment adds the tokens of its call, as reported by
`LlmClient.completeWithUsage` (`SpringAiLlmClient` reads them from the response metadata). The usage
is part of the blackboard, so it survives restarts and moves with the run. `Llm.budget` checks it in
a reactive guard; a call's usage is only known when it finishes, so the call that crosses the budget
still completes.

Conversations: the blackboard of a tree that uses `Human.*` implements `HumanConversing` (a
`getHumanConversation` / `setHumanConversation` pair holding a `HumanConversation`). Every question
and notification goes to that conversation, so the tree doesn't know whether a run talks over Slack,
a web UI or anything else: whoever starts the run decides. A conversation is a serializable record
defined next to its channel (`record SlackConversation(String channel, String threadTs) implements
HumanConversation`), never a client. `HumanChannels` routes by conversation type, so one tree can
use different transports in different runs. A channel may move the conversation on (e.g. the first
message opened a thread); `Human.*` writes the conversation it returns back to the blackboard. jabet
only ships `InMemoryHumanChannel` / `InMemoryConversation`; concrete channels are up to the
application:

```java
public class Incident implements HumanConversing {
  private HumanConversation humanConversation;    // getter / setter, set when the run starts
  ...
}

HumanChannel humans = HumanChannels.routing()
    .on(SlackConversation.class, new SlackHumanChannel(slack))  // implements TypedHumanChannel
    .on(WebConversation.class, new WebHumanChannel(...))
    .build();

runtime.start("incident", new Incident(alert, new SlackConversation(event.channel(), event.ts())));
```

LLM calls run as async tasks, so reactive guards can cancel them and a distributed executor can run
them on any pod. `Human.*` sends the question through the `HumanChannel`; the channel's integration
answers with `runtime.signal(request.runId(), HumanResponse.approve(request, user))`, on any
pod. The response carries the request's id, so a late answer or a second click on an earlier
question (e.g. after a `timeout`, or in the previous `retry` attempt) is ignored. Spring AI is an optional dependency: add `org.springframework.ai:spring-ai-client-chat` to use
`SpringAiLlmClient`, or implement `LlmClient` yourself.

### State machines (`jabet-fsm`)

Some processes are easier to read as phases with transitions than as a tree. `StateMachine`
declares them as data and compiles them into core nodes, so the result is a fragment like any
other. The current state is an enum on the blackboard:

```java
StateMachine<Incident, Phase> incident = StateMachine
    .over(Incident::getPhase, Incident::setPhase)
    .initial(Phase.TRIAGE)
    .finalStates(Phase.DONE, Phase.ABORTED)
    .maxTransitions(20)
    .state(Phase.TRIAGE, s -> s
        .run(llm.call(Prompts::triage).thenApply(Incident::setSeverity))
        .goTo("severe", Phase.INVESTIGATE, Incident::isSevere)    // guarded, first match wins
        .goTo(Phase.DONE))                                        // unguarded = else
    .state(Phase.INVESTIGATE, s -> s
        .run(llm.withTools(grafana).call(Prompts::investigate).thenApply(Incident::setFindings))
        .onFailure(Phase.ESCALATE)                                // body failed -> ESCALATE
        .goTo(Phase.AWAIT_APPROVAL))
    .state(Phase.AWAIT_APPROVAL, s -> s                           // no body: waits for its events
        .on(Approval.class, (bb, a) -> a.approved(), Phase.REMEDIATE)
        .on(Approval.class, (bb, a) -> !a.approved(), Phase.ABORTED))
    .state(Phase.ESCALATE, s -> s
        .run(page(pager))
        .goToOneOf(Set.of(Phase.INVESTIGATE, Phase.ABORTED), Incident::getProposedPhase))
    .state(Phase.REMEDIATE, s -> s.run(remediate()).goTo(Phase.DONE))
    .interrupt(Cancel.class, Phase.ABORTED)                       // preempts whatever state runs
    .onTransition((bb, from, to) -> bb.history().add(from + " -> " + to));

Jabet.tree(services, root -> root.subtree("incident", incident.fragment()));
```

| Declaration | Behavior |
|---|---|
| `state(s, def)` with `run(body)` | the state's work, any fragment; without a body the state only evaluates its transitions or waits for its events |
| `goTo(target[, guard])`, `goTo(label, target, guard)` | after the body: the first matching transition is taken, an unguarded one is the else |
| `goToOneOf(targets, choose)` | goes to the state `choose` returns (e.g. proposed by an LLM); anything outside `targets` fails with `IllegalTransitionException` |
| `onFailure(target[, bind])` | a failing body goes to `target` (the failure is cleared); `bind` writes the `Failure` to the blackboard for the next states; without it the machine fails |
| `on(eventType[, matches][, apply], target)` | an event (`runtime.signal`) that arrives while in the state cancels its body and goes to `target`; if no `goTo` matches after the body, the state waits for its events |
| `interrupt(eventType[, matches][, apply], target)` | the same for every state of the machine |
| `onTransition((bb, from, to) -> ...)` | called for every transition, including entering `initial` (`from` is null) |

`fragment()` validates the definition first and throws a `JabetException` that names the
problem: transitions to undeclared states, unreachable states, no reachable final state, guarded
transitions after an unconditional one, states without transitions, and so on. `states()`,
`transitions()` and `toMermaid()` describe the machine for docs and tooling.

At run time the machine enters `initial` if the blackboard holds no state, otherwise it resumes in
the one it holds. It succeeds in a final state and otherwise fails with a recorded `Failure`:
`NoTransitionException`, `IllegalTransitionException`, `StateFailedException` (a body failed
without an error), the body's own error, or `TooManyTransitionsException` after `maxTransitions`
(default 100). A state that is waiting (e.g. for a human) keeps its memory in the run's state, so
it survives restarts and takeovers. Changing the machine changes the tree's structure: register
it as a new tree version, as for any other tree change. Each visit of a state starts clean, and
`once` caches inside a body don't carry over to the next visit.

### Persistence and several pods

With persistence, the runtime saves `TreeState` and blackboard to a `RunStore` after every tick
and owns each run through a lease. If a pod dies, another one takes its runs over once the lease
expires; on a graceful shutdown (`runtime.close()`) the leases are released and the other pods are
notified, so one of them takes each run over right away.

```java
JabetRuntime runtime = JabetRuntime.builder(services)
    .persistence(runStore, new JacksonCodec())   // jabet-jackson; or JavaSerializationCodec in core
    .owner(podName)
    .runRetention(Duration.ofDays(30))           // delete finished runs with their tasks after 30 days
    .taskRetention(Duration.ofDays(7))           // optional: also finished tasks of long-running runs
    .build()
    .register("incident-investigation", tree, Incident.class);
```

Two retentions bound what is kept, because they serve different purposes:

- `runRetention` is the history window: a finished run and all its tasks (its LLM and tool calls,
  their results and errors) are kept (e.g. for audits) until the run is older than this. Without
  one, they are never deleted. A finished run needs none of its tasks anymore, so they go with it.
- `taskRetention` (optional) bounds the task table of runs that run for a long time: it deletes
  finished tasks older than this, whether their run is still active or not. It is a correctness
  bound: keep it well above the longest time a pod may be down, since a task result that the run's
  owner hasn't read yet is deleted as well and the run then sees a lost task. Without one, tasks are
  only deleted with their run.

`retention(d)` sets both to the same duration. Without persistence, the runtime keeps the outcomes
of finished runs for `awaitResult(runId)` in memory until they are older than the `runRetention`
(without one, until the runtime closes).

With the `jabet-postgres` module, pods share one database:

```java
JabetPostgresSchema.createIfMissing(dataSource);   // or copy JabetPostgresSchema.sql() into Flyway
JacksonCodec codec = new JacksonCodec();
PostgresTaskExecutor executor = PostgresTaskExecutor.builder(dataSource, codec)
    .workerName(podName)
    .build();                                       // starts workers; close on shutdown
JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
JabetRuntime runtime = JabetRuntime.builder(services)
    .persistence(new PostgresRunStore(dataSource), codec)
    .owner(podName)
    .build()
    .register("incident-investigation", Jabet.tree(services, root -> ...), Incident.class);
```

Tasks go into the `jabet_task` table and are run by workers on any pod that knows the tree. Workers
keep their claim alive with heartbeats; if a pod dies, its tasks are run again elsewhere (at least
once, so make task work idempotent). `LISTEN/NOTIFY` wakes the run's owner when a task finishes on
another pod.
See [docs/runtime-and-distribution.md](docs/runtime-and-distribution.md) for ownership, leases,
wake-ups, takeover and how pods communicate.

Runs that wait for a long time (e.g. hours for a human) are unloaded, so that they hold no
thread, memory or lease meanwhile. By default this happens once a run got no wake-up for three
lease durations (90 s with the default lease):

```java
JabetRuntime runtime = JabetRuntime.builder(services)
    .persistence(new PostgresRunStore(dataSource), codec)
    .unloadAfter(Duration.ofSeconds(30))   // sooner; or .keepRunsLoaded() to turn it off
    .build();
```

An unloaded run is parked in the store and loaded again, on any pod, when one of its tasks
finishes, an event is signalled to it or its deadline (`timeout`, `delay`, ...) is due. Runs whose
leaves poll (`actionWithResult` returning `RUNNING`) stay loaded. `JabetRun` handles keep working
for unloaded runs: `signal`, `cancel` and `awaitResult` go through the store.

Task values are encoded with their class name, and so are properties declared as `Object` or as a
type variable (e.g. `T value` of a generic result record), so `List<MyRecord>` or `Result<T>` task
values decode to the right types.
The blackboard is stored as plain JSON: give its fields setters and don't make them final, as
Jackson can't restore final fields or collections that only have a getter. `JacksonCodec` checks the
blackboard type when the tree is registered and fails with the offending fields. Every pod must register the same
trees under the same names. Async tasks are described by data
(run, tree name and fingerprint, node ID, input), so a distributed executor can run them on any pod: the worker
finds the work function in its own copy of the tree. Task inputs, results and the blackboard must
be encodable by the codec.

### Metrics and health

The runtime reports [Micrometer](https://micrometer.io) metrics to the services' registry: runs,
ticks and wake-ups, saves, state sizes, leases and takeovers, events, failures (by kind, exception
and node kind) and tasks (by node kind). Cluster gauges (unowned runs, pending tasks, age of the
oldest pending task, orphaned runs and tasks of trees no live pod has registered) query the store
and are opt-in. `runtime.health()` checks the store and finds
stuck runs.

```java
JabetServices services = JabetServices.defaults()
    .withTaskExecutor(executor)
    .withMeterRegistry(meterRegistry);
JabetRuntime runtime = JabetRuntime.builder(services)
    .persistence(store, codec)
    .clusterMetrics(Duration.ofSeconds(30))     // on one pod: every pod would report the same values
    .build();
```

All meters and tags: [docs/metrics.md](docs/metrics.md).

### Spring Boot

With [`jabet-starter`](jabet-starter/README.md), all of the above is auto-configured: declare
trees as `JabetTreeDefinition` beans and inject `JabetRuntime`. Postgres, Jackson and the Spring AI
`LlmClient` are picked up from the classpath, the runtime settings are `jabet.*` properties.
Metrics go to the application's `MeterRegistry`, and there is a `jabet` health indicator.

```java
@Bean
JabetTreeDefinition<Incident> incidentInvestigation(LlmClient client) {
  Llm<Incident> llm = Llm.using(client);
  return JabetTreeDefinition.of("incident-investigation", Incident.class, root -> root
      .subtree("propose hypothesis",
          llm.call(Prompts::proposeHypothesis).thenApply(Incident::setHypothesis)));
}
```

A changed tree is a second bean with `.withVersion(2)`, next to the old definition.

To tick a tree by hand (e.g. in tests), give each run its own `TreeState`:

```java
TreeState state = new TreeState();
TickResult result;
do {
  result = tree.onTick(blackboard, state);
} while (result == TickResult.RUNNING);
```

`tree.cancel(state)` stops whatever is running and clears its state; `tree.reset(state)` clears the
state of the whole tree so the next tick starts fresh.

## Example: incident investigation

`jabet-examples` contains the agent this project started from
(`IncidentInvestigationAgent`): triggered for a new Grafana incident, it reads the incident channel,
then works hypothesis-driven: the LLM proposes a root cause, Grafana, Honeycomb, Kibana, GitHub and
Jira gather evidence in parallel (each optional and time-boxed), an LLM judge proves or disproves
it, and disproven hypotheses feed into the next proposal. A human confirms the result before it is
posted. A "false alarm" message in the channel stops everything and cancels running queries.

```
reactiveSelector
├── stop on false alarm      selector(condition aborted, pollEvent ChatMessage) → Human.notify
└── investigate              sequence
    ├── load incident        asyncAction (Grafana)
    ├── read incident channel asyncAction (chat)
    ├── hypothesis cycle     retry(4) → sequence
    │   ├── propose hypothesis   llm.call
    │   ├── gather evidence      parallel(REQUIRE_ALL) of forceSuccess(timeout(asyncAction)) × 5
    │   └── prove or disprove    llm.condition
    ├── confirm-root-cause   timeout(4h, Human.approval)
    └── post-root-cause      Human.notify
```

Try it with fake tools and a scripted LLM; the demo prints the tree (`JabetTrees.render(tree)`) and
what the agent does:

```bash
mvn -q install -DskipTests
mvn -q -pl jabet-examples exec:java                          # finds the root cause
mvn -q -pl jabet-examples exec:java -Dexec.args=false-alarm  # aborted by a chat message
ANTHROPIC_API_KEY=... mvn -q -pl jabet-examples exec:java -Dexec.args=claude  # with Claude
```

`IncidentInvestigationAgentTest` runs the same scenarios as tests. With `claude`, the agent's LLM
calls go to Claude (`claude-opus-5-5`, override with `JABET_DEMO_MODEL`) through
`SpringAiLlmClient` and Spring AI's Anthropic module (`demo/ClaudeLlm`). The tools stay fake, so
the model investigates the same staged incident, possibly taking other turns than the script; the
demo prints each proposal and verdict with its token usage. In your own setup, pass any
`SpringAiLlmClient` instead of the `ScriptedIncidentLlm`, and signal new chat messages with
`runtime.signal(runId, new ChatMessage(author, text))`.

`IncidentStateMachineAgent` is the same investigation as a `jabet-fsm` state machine (LOAD,
HYPOTHESIZE, GATHER_EVIDENCE, EVALUATE, CONFIRM, REPORT, plus ESCALATE when the human rejects
or the hypotheses run out, and a false-alarm interrupt). `IncidentStateMachineAgentTest` runs it
with the same fakes and checks its Mermaid diagram.

### On two pods

`MultiPodDemo` runs the same agent on two pods (`IncidentPod`: a `JabetRuntime` with a
`PostgresTaskExecutor` each) sharing a Postgres database, started with Testcontainers (needs
Docker). pod-a starts the run and the workers of both pods pick up its tasks; while the run waits for
the human, pod-a shuts down (rolling deployment), pod-b takes the run over from the database, the
approval arrives on pod-b, and pod-b posts the result. The question is not asked again: the run's
state moved with it.

```bash
mvn -q -pl jabet-examples exec:java \
  -Dexec.mainClass=com.github.warmuuh.jabet.examples.incident.multipod.MultiPodDemo
```

```
pod-a started run 567a7f3f-...
[pod-a] Grafana: loaded incident INC-7
[pod-b] Chat: read history of #inc-7
[pod-b] LLM proposes: checkout-db is overloaded
[pod-b] Grafana: checkout-db CPU at 35%, connections normal
[pod-a] Honeycomb: p99 of /checkout at 2.3s
...
Human asked: Root cause of Checkout error rate above 5%: deploy abc123 ... Confirm?
pod-a shuts down (rolling deployment), the run waits in the database
pod-b took over run 567a7f3f-...
Human: alice approves, the answer arrives on pod-b
[pod-b] Chat: posted to #inc-7: Root cause: deploy abc123 ... (confirmed by alice)
Run finished on pod-b with SUCCESS
```

`MultiPodIncidentTest` checks the same. On several pods everything the run holds goes through the
codec: task results like the channel history are records (`ChatHistory`), and the blackboard's
fields have setters, since Jackson can't restore final fields (registering such a blackboard fails).

## Example: book writer

`BookWriterAgent` (package `examples.bookwriter`) is a port of Embabel's
[BookWriter](https://github.com/embabel/embabel-agent-examples/blob/main/examples-java/src/main/java/com/embabel/example/crew/bookwriter/BookWriter.java)
(itself based on CrewAI's "write a book with flows"): research the topic, outline the book, research
and write every chapter, publish the result as markdown. Where Embabel plans the order
of its actions from their types, the tree states it; and where Embabel asks for a form, the tree asks
a human in free text and lets the LLM extract the `BookRequest`.

```
sequence
├── book request         selector(condition request given, Human.input → llm.call parse request)
├── research topic       llm.withTools(research tools).call
├── create outline       retry(3) → sequence(llm.call outline, condition 1..10 chapters)
├── chapter              forEach(chapter index of the outline → local chapter)
│   └── chapter          sequence(researcher.call research, llm.call write)
└── publish book         asyncAction (BookPublisher)
```

Embabel's `parallelMap` over the outline's chapters becomes a `forEach`: one chapter subtree that
runs once per chapter, reading the current chapter's index from the loop's local. The chapters are
written one after the other; parallel fan-out over a dynamic list is still open
([#22](https://github.com/warmuuh/jabet/issues/22)). Since every chapter is its own pair of tasks, a
run that moves to another pod keeps the finished chapters.

```bash
mvn -q -pl jabet-examples exec:java \
  -Dexec.mainClass=com.github.warmuuh.jabet.examples.bookwriter.demo.BookWriterDemo
# with Claude, optionally with your own book description:
ANTHROPIC_API_KEY=... mvn -q -pl jabet-examples exec:java \
  -Dexec.mainClass=com.github.warmuuh.jabet.examples.bookwriter.demo.BookWriterDemo \
  -Dexec.args="claude A short guide to Rust for Java developers, 500 words per chapter"
```

The demo saves the book to `target/books`. It passes no research tools, so Claude researches
from its own knowledge; pass e.g. a web search with Spring AI `@Tool` methods as `researchTools`.
`BookWriterAgentTest` runs it with `ScriptedBookLlm`.

## Limitations

- Runs in progress can't move to a new tree version: the old version stays registered until they
  are done (no migration of a run's state between versions).
- Open work and known gaps are tracked in [GitHub issues](https://github.com/warmuuh/jabet/issues).

## Modules

| Module | Contents | Dependencies |
|---|---|---|
| `jabet-core` | engine, builder, SPIs, in-memory runtime, store and executor, metrics | Micrometer |
| `jabet-jackson` | `JacksonCodec` (JSON) | Jackson 3 |
| `jabet-postgres` | `PostgresRunStore`, `PostgresTaskExecutor`, schema | PostgreSQL JDBC driver |
| `jabet-agentic` | LLM and human-in-the-loop fragments, `InMemoryHumanChannel`, `SpringAiLlmClient` | Spring AI (optional) |
| `jabet-fsm` | `StateMachine`: declarative state machines compiled into fragments | none (`jabet-core`) |
| [`jabet-starter`](jabet-starter/README.md) | Spring Boot auto-configuration: runtime, backends and LLM client by classpath, `jabet.*` properties | Spring Boot 4; the other modules and Spring AI optional |
| `jabet-examples` | example agents (not published) | `jabet-agentic`, `jabet-fsm`, `jabet-postgres`, `jabet-jackson`, Testcontainers |

## Build

Requires Java 25 and Maven; the `jabet-postgres`, `jabet-starter` and `jabet-examples` tests need Docker
(Testcontainers).

```bash
mvn install                  # all modules
mvn test -pl jabet-core      # just the core
```

## License

[MIT](LICENSE)
