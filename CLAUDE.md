# CLAUDE.md

## Project

**jabet** (Java Behavior Trees) is a library for running LLM agents as behavior trees on the JVM.
It is early-stage and design-driven. The goals that shape every change:

- **Stateless trees.** Node instances are immutable blueprints. All execution state lives in a
  per-run `TreeState` (map of `NodeId` → `NodeMemory`), so one tree can serve many concurrent runs
  and the state can be serialized between ticks (persistence, crash recovery, time-travel debugging).
- **Separation of control flow and data.** The tree only returns `TickResult`
  (`SUCCESS` / `FAILURE` / `RUNNING`). Domain data lives in the blackboard (`BB`), never in nodes.
- **Async leaves and preemption.** Slow leaves (LLM / tool calls) run as tasks outside the tick and
  return `RUNNING`; reactive composites re-evaluate guards each tick and `cancel` running subtrees.
- **Distributed runs.** Runs are persisted after every tick and owned via leases; tasks are data and
  can run on any pod. A run survives pod restarts and moves to another pod if its pod dies.

## Working on this project

- Planned work and known gaps are tracked as GitHub issues (`gh issue list`). When an issue is
  done, close it (reference it in the commit, e.g. `fixes #12`) and update the usage docs and this
  file to match the code. New gaps go into new issues, not into the README.
- Follow standard behavior tree semantics (as in BehaviorTree.CPP / py_trees) unless a decision
  here says otherwise.

## Build

Java 25 via SDKMAN, Maven. SDKMAN must be initialized in every shell command:

```bash
source ~/.sdkman/bin/sdkman-init.sh && sdk use java 25-tem && mvn test
```

- Dependencies resolve through the corporate Artifactory mirror, which needs a VPN connection
  (otherwise 403). Without the VPN, `mvn -o test` still works if everything is in `~/.m2`.
- `jabet-postgres`, `jabet-starter` and `jabet-examples` tests need Docker (Testcontainers). Build a single module with
  `mvn test -pl jabet-core` (add `-am` to include the modules it depends on).
- Lombok is used (`@Getter`, `@RequiredArgsConstructor`, `@StandardException`) and is wired as an
  annotation processor in `maven-compiler-plugin`.

## Architecture docs

`docs/` holds deeper architectural documentation (the README is the usage guide):
`docs/event-handling.md` (signal → store → inbox → `awaitEvent`/`pollEvent`, exactly-once, HITL).
`docs/runtime-and-distribution.md` (run loop, wake-ups, leases, takeover, task execution, NOTIFY channels).
`docs/error-handling.md` (`Failure` recording and kinds, `retry` policies, `onFailure`, `ensure` / `resource`, infrastructure faults).
`docs/metrics.md` (every meter with its tags, cluster gauges, health).
`docs/comparison.md` (jabet vs. LangGraph and Embabel, strengths, weaknesses, when to use jabet;
update its gaps when the referenced issues are closed).
Keep these in sync when changing the described mechanisms.

## Layout

Multi-module Maven build, groupId `com.github.warmuuh`:

- `jabet-core` – engine, builder, SPIs, in-memory runtime, metrics. **Only runtime dependency:
  Micrometer** (`micrometer-core`). Also
  publishes a test-jar with test helpers and SPI contract tests for backend modules.
- `jabet-jackson` – `JacksonCodec` (Jackson 3, `tools.jackson`; annotations are still in
  `com.fasterxml.jackson.annotation`). Node memory gets an `@type` class name via a mixin, task
  values an envelope `{type, value}`, properties declared as `Object` / type variables /
  interfaces / abstract classes an `@type` (own `ValueTyping`: like `JAVA_LANG_OBJECT` plus
  non-concrete types, but not collections and maps, so `List.of` still decodes; checked by
  `allowedValueTypes`); decoding loads named classes, so stored data must be trusted.
- `jabet-postgres` – `PostgresRunStore`, `PostgresTaskExecutor`, `JabetPostgresSchema` (DDL in
  `schema.sql`; pod registry in `jabet_pod` + `jabet_pod_tree`, cascade on delete; semaphores in
  `jabet_permit` (counter row per `(name, key)`, locked by every acquire / release),
  `jabet_permit_holder`, `jabet_permit_waiter` (FIFO by `waiter_id`), both cascade with the run), plain JDBC via the package-private `Jdbc` helper. Tests use Testcontainers
  (`PostgresTestDatabase`, one shared container; needs Docker) and isolate themselves through
  unique tree names / run ids, since the tables are shared between tests.
- `jabet-agentic` – fragments in `com.github.warmuuh.jabet.agentic`: `Human` (approval / input /
  notify via `HumanChannel` (`send` / `notify`, both return the conversation to use from now on),
  `HumanRequest`, `HumanNotification`, `HumanResponse`, `InMemoryHumanChannel`; conversations, #5:
  `Human.*` require `<BB extends HumanConversing>`, the blackboard holds a `HumanConversation`
  (serializable data, e.g. a Slack thread, never a client) that goes with every request; a returned,
  moved-on conversation is written back via `requestReply`'s `sent`; `HumanChannels.routing().on(type,
  TypedHumanChannel)` dispatches by conversation type; `InMemoryConversation` for tests; no
  concrete Slack / web channels, those are up to the application) and `Llm` (an instance
  bound to a client and a blackboard type, `Llm<BB> llm = Llm.using(client)`:
  `call(prompt).thenApply(apply)` / condition / selector, plus the static `budget`; `BB` sits on
  `Llm` because `call(bb -> ...)` alone gives Java nothing to infer it from;
  via `LlmClient`, `LlmPrompt<T>`, `Verdict`). The prompt carries the answer type (`String` = text),
  so `LlmClient` has a single `complete(LlmPrompt<T>)`. Usage: clients
  report `LlmUsage` through `completeWithUsage` (task result `LlmResult<T>`); fragments add it to
  blackboards implementing `LlmUsageTracking`; `Llm.budget` guards on it. `springai/SpringAiLlmClient` needs Spring AI
  2.x, an `optional` dependency: never use Spring AI types outside the `springai` package.
  Fragments set a `kind` (and `Human.*` a label = question name). `llm.withTools(...)` passes tools
  to `LlmClient.withTools(...)` and gives its calls kind `llm-agent`; for Spring AI tools are
  objects with `@Tool` methods.
- `jabet-fsm` – `StateMachine` in `com.github.warmuuh.jabet.fsm` (#29): enum states on the
  blackboard (`over(get, set)`), declared with `state(s, StateBuilder)` (`run`, `goTo`,
  `goToOneOf`, `onFailure`, `on(eventType, ...)`), plus `interrupt`s and `onTransition`; immutable,
  `validate()` / `fragment()` / `transitions()` / `toMermaid()`. Compiled from core nodes only (no
  new node class): `onFailure` (its "failed" handler records `TooManyTransitionsException` when the inner loop fails
  without a failure) → `repeatWhile` (enters `initial` in its condition) → optional
  `reactiveSelector` of interrupt `pollEvent`s → `selector "dispatch"` with one `sequence` per state
  (`condition`, optional `reactiveSelector "events"`, body wrapped in `onFailure`, `selector
  "transitions"`) and a trailing "unknown state" leaf. Every state body is wrapped in `onFailure`
  so that plain `FAILURE`s get recorded (`StateFailedException`); that is how the machine tells a
  failed state from too many transitions. Event and interrupt `pollEvent`s match only while the
  machine is in the state / not in the target, so one event triggers one transition. Runtime errors
  extend `StateMachineException` (a `JabetExecutionException`), definition errors are
  `JabetException`s. Changing a machine changes the tree's fingerprint (a new tree version).
- `jabet-starter` – Spring Boot 4 auto-configuration in `com.github.warmuuh.jabet.spring` (usage and
  all properties in `jabet-starter/README.md`). `JabetAutoConfiguration` (services, runtime,
  fallback in-memory executor and `JavaSerializationCodec`), `JabetJacksonAutoConfiguration`,
  `JabetPostgresAutoConfiguration` (store, executor, schema init; needs a `DataSource`) and
  `JabetAgenticAutoConfiguration` (`SpringAiLlmClient`, `InMemoryHumanChannel`) and
  `JabetHealthAutoConfiguration` (`JabetHealthIndicator`, needs the optional `spring-boot-health`);
  the application's `MeterRegistry` goes into `JabetServices` and the `PostgresTaskExecutor`,
  `jabet.metrics.cluster.*` turns on the cluster gauges; every bean is
  `@ConditionalOnMissingBean`. The backend auto-configurations run *before* `JabetAutoConfiguration`
  so that its fallbacks back off. Trees are `JabetTreeDefinition` beans (name, version (1 unless
  `.withVersion(n)`), blackboard type, `services -> node`), built with the application's services and registered by the runtime bean.
  Settings are the `JabetProperties` record (`jabet.*`). All other jabet modules and Spring AI are
  `optional` dependencies. The agentic auto-configuration is ordered last and keys on a
  `ChatModel`/`ChatClient` bean, not on `ChatClient.Builder` (Spring AI defines a builder even
  without a model, and its model auto-configurations declare no order). Tests use
  `ApplicationContextRunner`; the Postgres test needs Docker.
- `jabet-examples` – `examples/incident/IncidentInvestigationAgent`, the reference scenario of the
  project (see README). When an API change affects how agents are written, update it and its test,
  which runs the whole scenario with fakes (real runtime, scripted LLM, `InMemoryHumanChannel`).
  The fakes (`demo/DemoTools`, `demo/ScriptedIncidentLlm`) live in main code so that
  `demo/IncidentInvestigationDemo` (`mvn -q -pl jabet-examples exec:java`) can use them too;
  with `-Dexec.args=claude` it uses Claude via `demo/ClaudeLlm` (Spring AI Anthropic, needs
  `ANTHROPIC_API_KEY`) instead of the scripted LLM. The example blackboard tracks `LlmUsage`.
  `multipod/` runs the same agent on two pods sharing a Postgres container: `IncidentPod` (runtime +
  `PostgresTaskExecutor` + store, short lease), `DemoDatabase` (Testcontainers, main scope),
  `MultiPodDemo` (`-Dexec.mainClass=...multipod.MultiPodDemo`) and `MultiPodIncidentTest` (pod A
  shuts down while waiting for the human, pod B takes over). The agent posts with `Human.notify`
  to the blackboard's conversation (`DemoTools.CONVERSATION` in demos and tests;
  `demo/LoggingHumanChannel` prints the posts); the chat tool only reads the channel history. This is where codec problems of the
  agent show up: blackboard fields must not be final (Jackson 3 can't set them;
  `JacksonCodec.checkBlackboardType` rejects such blackboards at `register`).
  `examples/incident/IncidentStateMachineAgent` is the same investigation on `jabet-fsm`
  (blackboard `PhasedInvestigation extends Investigation`, reuses `evidence` / `post` of
  `IncidentInvestigationAgent`), tested by `IncidentStateMachineAgentTest` with the same fakes.
  `examples/bookwriter/BookWriterAgent` ports Embabel's BookWriter (research, outline, chapters,
  publish). The chapters run in a sequential `forEach` over the outline's chapter indexes, whose
  local hands the index to the chapter fragment (no parallel fan-out over a dynamic list yet, #22); the test
  checks the order of the chapter prompts. `demo/BookWriterDemo` (`-Dexec.mainClass=...bookwriter.demo.BookWriterDemo`, `claude` as first
  arg) reuses `incident/demo/ClaudeLlm`.

`jabet-core/src/main/java/com/github/warmuuh/jabet/`

- `Jabet` – entry point: `Jabet.tree(root -> ...)` or `Jabet.tree(services, root -> ...)`.
- `JabetTrees` – `render(tree)` prints a tree as text with types, labels and kinds;
  `fingerprint(tree)` hashes its structure (types, nesting, labels, kinds; not lambdas or settings).
- `JabetServices` – infrastructure the nodes need (`TaskExecutor`, `Clock`, `MeterRegistry`), wired
  in at build time. With a registry (default `JabetMetrics.none()`, records nothing) its canonical
  constructor wraps the executor in a `MeteredTaskExecutor` (unwrapping an existing one first).
- `metrics/` – `JabetMetrics` (meter names, tag keys, `treeTags(TreeRef)`, `none()`) and
  `MeteredTaskExecutor` (counts submissions, times the work where it runs: it wraps the work passed
  to `submit` and the resolvers on `attach`; node kinds come from `TaskWorkResolver.metadata`). The
  runtime's meters are in the package-private `runtime/RuntimeMetrics` (gauges are removed on
  `close()`). Meters are listed in `docs/metrics.md`; keep it in sync.
- `builder/` – fluent lambda builder. `NodeBuilder` (sealed) holds one factory method per node type;
  `SingleNodeBuilder` takes exactly one node (tree root or decorator child), `CompositeBuilder`
  collects children. The builder assigns path-based `NodeId`s (`root`, `root/0`, `root/1/0`) and
  validates the definition (missing or extra nodes, empty composites, invalid counts). Labels are
  only passed as first argument of a factory method's overload (`.sequence("investigate", ...)`);
  there is no `.label(...)` to call afterwards (only `.kind(...)`). `Fragment<BB>` is the named type for
  `Consumer<SingleNodeBuilder<BB>>`; it has no chainable methods on purpose (calling one on a
  generic factory result breaks inference of `BB` from the target type).
- `core/` – engine: `JabetNode` (contract), `JabetAbstractNode` (holds `NodeId` + initial memory and
  `getMemory`/`setMemory`/`resetMemory` helpers), `TreeState`, `NodeMemory`, `TickResult`, and the
  node implementations: leaves `JabetAction`, `JabetCondition`, `JabetAsyncAction`, `JabetRequestReply`, `JabetDelay`,
  `JabetFireAndForget` (submits a `SideEffect` as a `skipNotify` task and succeeds, no memory); composites
  `JabetSequence`, `JabetSelector`, `JabetParallel`, `JabetReactiveSequence`, `JabetReactiveSelector`,
  `JabetChoose` (decision as a task, input `Choice`, result mapped to the index by `apply`),
  `JabetOnFailure` (body + handler; keeps the body's `Failure` in `OnFailureMemory` and hands it to the handler as a read-only `Local`, #65), `JabetEnsure`
  (`ensure` / `resource`: optional acquire `…/0` + body, then a release task on every path; a
  `TaskNode`); decorators (sealed base `JabetDecorator`) `JabetInverter`, `JabetForceSuccess`,
  `JabetForceFailure`, `JabetOnce`, `JabetRetry`, `JabetRepeat`, `JabetRepeatWhile` (condition also
  gets the iteration count), `JabetForEach`, `JabetTimeout`, `JabetCooldown`, `JabetWithLocal`
  (`withLocal`, #50: a `Local<T>` handle whose value lives in the node's `LocalMemory`; the handle
  owns a `ScopedValue` that the node binds while ticking its child; nodes that own a local's value
  implement the package-private sealed `LocalScope`: `JabetWithLocal`, `JabetForEach` (element) and a
  named `JabetRepeat` (iteration), #57, and `JabetOnFailure` (the failure, #65); these locals are read-only),
  `JabetSemaphore` (`semaphore`, #69: holds slots of `Permit`s while its child runs; `SemaphoreMemory`
  keeps the resolved, sorted permits; see Architecture decisions).
  `TreeState` carries the run's `RunId`, its `TreeRef` (registered name, version + fingerprint), its
  `startedAt` (persisted, for `jabet.run.duration`), the transient `Permits` handle of semaphore
  nodes (`usePermits` / `permits()`, default a run-local `InMemoryPermits`) and the transient set of semaphores that
  checked their slots in this load (`permitsChecked`, #72), a transient wake-up request for the tick
  loop, the transient failures recorded during the tick (`takeRecordedFailures`, for metrics), plus the run's event inbox (`addEvent`, `takeEvent`, `expireEvents`; entries are
  `InboxEvent`s with a receive time, which the runtime sets and uses for `eventExpiry`). `JabetAsyncAction.execute(input)` is
  what workers call, also on other pods. `JabetAwaitEvent` (blocking) and `JabetPollEvent` (non-blocking, for guards) consume events from
  the inbox.
  `NodeMetadata` (kind, label) describes nodes; `TaskNode` marks nodes whose work runs as a task.
- `spi/` – interfaces for pluggable infrastructure: `TaskExecutor` (+ `TaskRequest`, `TaskId`,
  `TaskStatus`, `TaskCompletionListener`, `TaskWorkResolver`, `TaskContext`), `RunStore` (+
  `StoredRun`, `RunStatus`, `StoredEvent`, `RunEventListener`), `JabetCodec`. For the cluster
  gauges: `RunStore.countUnownedRuns()` (active runs with free / expired lease) and
  `TaskExecutor.queueStats()` (`TaskQueueStats` per tree; default empty, Postgres implements it).
  Pod registry (#38): `RunStore.heartbeat(owner, trees, podTimeout)` / `removePod` / `livePods`
  (`LivePod`); the runtime computes orphaned work from it (see Architecture decisions).
  Semaphores (#69): `RunStore.acquirePermit` (→ `PermitAcquisition` `Granted` / `Waiting(position)`),
  `releasePermit`, `permitStatus(name)` (`PermitStatus`, `PermitHolder`), `countPermits()`
  (`PermitCount`), marker `RunStore.PERMIT_GRANTED`.
- `runtime/` – `JabetRuntime` / `JabetRun` (`awaitResult(runId)` → `FinishedRun` from any pod; without persistence
  from finished runs kept in memory for the `runRetention`; `JabetRun` is a stateless handle (runtime + `RunId`, #51:
  `awaitResult`, `signal`, `cancel`), `runtime.run(runId)` makes one for any id, `isLoaded(runId)` tells whether the
  run is loaded here; named tree registry, event-driven tick loop with one
  virtual thread per run, an internal mailbox (local events, wake-ups), optional persistence with leases and
  recovery, optional unloading of waiting runs (`unloadAfter`, see Architecture decisions); idle
  wake-ups recheck pending events at most every `notificationRecheck`) and dependency-free SPI implementations: `InMemoryTaskExecutor`, `InMemoryRunStore`,
  `JavaSerializationCodec`.
- `exception/` – `JabetException` (runtime) and subtypes (`PermitTimeoutException` for a
  semaphore's `acquireTimeout`).

## Conventions for node implementations

- The node hierarchy is sealed: `JabetNode` permits `JabetAbstractNode`, which permits the concrete
  `final` node classes and intermediate sealed bases (`JabetDecorator`). Every new node type must be
  added to the matching `permits` clause and live in `core/`. Users extend via leaf lambdas, never by subclassing.
- Every new node type needs a factory method in `NodeBuilder`; composites get a
  `Consumer<CompositeBuilder<BB>>` (see `composite(...)`), decorators a
  `Consumer<SingleNodeBuilder<BB>>` (see `decorator(...)`). Validate arguments (e.g. counts >= 1)
  in the node constructor and mention the `NodeId` in the message. Add the overload with the label
  as first argument too.
- Don't overload builder methods with functional interfaces of the same arity (e.g. `Consumer<BB>`
  and `Function<BB, ?>`): `bb -> foo(bb)` fits both and won't compile. Use distinct names instead
  (`action` / `actionWithResult`).
- Every node implements the lifecycle: `getChildren()`, `cancel(TreeState)` (stop running work in the
  subtree, clear its memory; no-op if not running) and `reset(TreeState)` (clear memory of the whole
  subtree, no side effects).
- Never keep mutable per-run fields on a node. Define a nested `record XxxMemory(...) implements
  NodeMemory` and read/write it through `JabetAbstractNode` helpers.
- Leaves are stateless by default (`JabetAction` re-runs on every tick). Result caching for
  side effects belongs in a `Once` decorator, and `Parallel` tracks its finished children in its own memory.
- Reset a node's own memory (`resetMemory`) when it reaches a terminal result. Do **not** reset the
  children's subtree on a terminal result: a reactive parent may re-tick a finished branch, and
  `Once` caches inside it must survive. Subtrees are reset only when a loop (`Retry`, `Repeat`)
  starts a new iteration, or when the whole tree is reset / a fresh `TreeState` is used for a new run.
  `Once` and `Cooldown` are the nodes whose memory outlives their terminal result.
- `Retry` takes a `RetryPolicy` (attempts, `Backoff`, `retryOn`). With a backoff it is `RUNNING`
  between attempts and keeps the due time in `RetryMemory`; `retryOn` only filters attempts that
  recorded a failure (`failureSince`), plain `FAILURE`s are always retried.
- Loops (`Retry`, `Repeat`, `RepeatWhile`, `ForEach`) iterate within the same tick until the child
  returns `RUNNING`. Every loop needs a bound (a count, `maxIterations`, the list size), otherwise a
  child that finishes synchronously spins forever inside one tick. A running iteration is resumed
  without re-checking the loop's condition or binding its element again.
- `ForEach` is sequential: elements share the child's node ids, one at a time; the current element
  is stored in `ForEachMemory` when it starts (so a resumed element doesn't read the list again) and
  exposed to the child as a read-only `Local` (#57; there is no blackboard `bind` form).
- `cancel` on a node that is not running must have no effect, in particular it must not clear a
  `Once` cache. Composites only cancel children that are actually running: reactive composites
  preempt the previously running child only if it comes *after* the child that took over.
- Composites pass the same `blackboard` and `treeState` down to children.
- Memory records must stay serializable (`NodeMemory extends Serializable`): store IDs/handles, not
  live objects like `CompletableFuture`.
- `NodeMemory` stays an open interface so users can write stateful custom leaves.
- Services: a node that needs infrastructure gets it from `JabetServices` in its builder method
  (constructor argument), never from a static or from the blackboard. Time always comes from the
  services' `Clock`, never `Instant.now()`.
- Time-based nodes (`Timeout`, `Retry` with a `Backoff`, `Cooldown`, `Delay`) must call `treeState.requestWakeUpAt(deadline)` whenever
  they are ticked before their deadline (`Cooldown` also while returning `FAILURE`), otherwise the runtime only notices the deadline after its idle interval.
- `TaskExecutor` implementations must call completion listeners only after `poll` returns the
  terminal status (the in-memory one uses `FutureTask.done()`), or a woken run sees `Pending` and
  sleeps again. For `TaskRequest.skipNotify()` tasks (fire-and-forget) they call no listeners at
  all, and nobody polls them (local executors may forget them when they finish). They must run work inside `TaskContext.callWithin(request, ...)`.
- `RunStore` implementations: `appendEvent` only for active runs; `save` deletes the consumed
  events in the same transaction; once `addEventListener` returns, notifications must arrive
  (the Postgres store waits until `LISTEN` is active). The runtime still rechecks pending events
  on idle wake-ups (every `notificationRecheck`), so a lost notification only delays an event.
  `park` releases without notifying and keeps the run out of takeover candidates / unowned counts
  until `tryAcquire` unparks it; `findParkedRuns` lists due ones (store time) first. `heartbeat`
  replaces the pod's entry (store time) and deletes *other* pods' expired entries, never its own.
- `TaskExecutor.finishedTasks(ids)` must not change the tasks (`poll` still returns their
  status afterwards) and counts unknown tasks as finished; the default (empty set) means "can't
  tell", parked runs then only wake up through listeners.
- `JabetAction` calls `treeState.requestPolling()` when it returns `RUNNING`: it is the only leaf
  that relies on idle ticks, and such runs are never unloaded. A new node that returns `RUNNING`
  must wait for a task, an event or a `requestWakeUpAt` deadline, or request polling.
- Infrastructure that depends on the run (not on the tree), like the semaphore's `Permits`, is a
  transient handle on `TreeState` that the runtime sets for every loaded run, never a node field.
- Short-lived subtree state (loop counters, one round's input, a result only the next node reads)
  goes into `withLocal`, not into blackboard fields. Locals only work on the ticking thread inside
  their subtree (a `ScopedValue` bound by the node); task work gets values through its input.
- Reusable fragments (e.g. from `jabet-agentic`) are `Fragment<BB>`s that users add with
  `.subtree(fragment)` or `.subtree("label", fragment)`; fragments get the tree's services via
  `builder.services()`. Builder methods keep taking `Consumer<...>` parameters, factories return
  `Fragment<BB>`.
- Nodes that submit tasks implement `TaskNode` (`execute(input)`); the runtime's resolver finds
  them by node id, so their work also runs on other pods. Task inputs must be codec-friendly
  (records of simple types, like `Choice`).
- Metadata is set by the builder through `JabetAbstractNode.describe(...)` (label from the factory
  overload, `.kind` applies to the node added last). It is the only thing on a node that changes after construction, and
  only while the tree is being built.
- User-facing work functions (`asyncAction`, `choose`) are `Work<I, R>` (may throw checked
  exceptions); nodes run them through `Work.run`, which wraps checked exceptions in
  `WorkFailedException`. The SPI (`TaskExecutor.submit`, `TaskWorkResolver`) keeps plain
  `Function`s.
- Async nodes: user code that touches the blackboard runs on the ticking thread only; the
  background part gets an explicit input value and returns a value. Memory stores the `TaskId`.
  Cancelling must call `TaskExecutor.cancel`.
- Errors: an exception thrown by user code inside a leaf turns into `FAILURE` *and* is recorded
  with `fail(treeState, e)` (`JabetAbstractNode`), failed / lost tasks with `failTask(treeState,
  status)`. Never catch and drop an exception silently. `JabetException` is for misuse of the
  library (invalid tree definition, inconsistent state).
- Code style: 2-space indent, Java 25 features (records, sealed types, `ScopedValue`) welcome.

## Architecture decisions

- **Core's only runtime dependency is Micrometer** (#37; Lombok is `provided` only). LLM clients,
  databases, Slack etc. live in separate modules. Metrics: tags `tree` / `version` on every run
  or task meter, event and exception types as tags, never run or node ids (node `kind` instead).
  Meters measured where the work happens (`jabet.task` on the worker's pod); values that only
  the store knows are opt-in cluster gauges (`Builder.clusterMetrics(interval)`, polled in the
  background and cached, aggregate with `max`). `runtime.health()` (`RuntimeHealth`) backs the
  starter's health indicator.
- **Orphaned work** (#38): every runtime with persistence heartbeats its registered trees into the
  `RunStore` (every lease / 3, after `register`, on its own thread even without automatic recovery;
  `close()` removes the entry; live = seen within `podTimeout`, default 3 × lease). The cluster
  refresh computes orphans in the runtime (no extra store count query): `countActiveRuns()` and
  `queueStats()` pending minus the trees of live pods (plus its own). Gauges
  `jabet.cluster.runs.orphaned` / `jabet.cluster.tasks.orphaned` carry a `fingerprint` tag;
  `RuntimeHealth.orphanedRuns/orphanedTasks` are the cached values. Orphans never make health
  `DOWN` (restarting doesn't fix them); rolling deployments are handled by an alert delay, not a
  grace period. The registry is not used for takeover decisions.
- **Concurrency:** nodes are immutable and safe to share between threads. A `TreeState` is not
  thread-safe: exactly one thread ticks a given run at a time (across pods enforced by the `RunStore` lease).
- **Node IDs depend on structure.** Inserting, removing or reordering a node shifts the IDs of its
  later siblings and their subtrees, so a persisted `TreeState` no longer matches. Changing a tree's
  structure means runs that are still in progress cannot be resumed (versioning of trees is open).
- **Distribution** goes through SPIs in the core (`RunStore` incl. leases, `TaskExecutor`,
  `JabetCodec`; next: event delivery) with in-memory defaults. Nodes must only use these interfaces, never a concrete
  backend. Backends (Postgres first, more later) are separate Maven modules and must pass a shared
  SPI test suite.
- **Tasks are data:** `TaskRequest(runId, tree, nodeId, input)`. A pod that did not submit a
  task finds the work function through the `TaskWorkResolver` the runtime attaches to the executor
  (registered `TreeRef` + node ID). So all pods must register the same trees under the same names.
- **Tree versions:** `register(name, version, tree, type)` (`register(name, tree, type)` = version
  1); several versions of a name live side by side (`registry`: name → version → registration).
  `start` uses the latest version; a run stays on its version. Runs (`StoredRun.tree`,
  `TreeState.tree`) and tasks carry a `TreeRef` (name, version, `JabetTrees.fingerprint`). Runtimes
  only take over runs (`findTakeoverCandidates(trees, …)` filters in the store) and resolve tasks
  of a `TreeRef` they registered, so a pod with a changed tree (or a forgotten version bump) never
  misreads an old run's state. `countActiveRuns()` (store: all pods) shows when a version can be
  removed. Data from before fingerprints has an empty one (Postgres column default), which matches
  no tree. No migration of running runs between versions (approaches discussed in #6).
- **Postgres executor:** workers only claim tasks whose `(tree_name, tree_version, tree_fingerprint)` is known to
  an attached resolver (`TaskWorkResolver.trees()`), so pods with different trees can share the table.
  Trees using it must therefore be registered in a runtime. A task whose claim expired
  `maxAttempts` times (default 5) is set to `FAILED` by the next claiming worker (poison tasks);
  the in-memory executors never reclaim, so the SPI contract doesn't cover it. Task rows are kept after completion so
  a new run owner can still read results. Two retentions purge them (#53, both measured with the
  backend's time): `runRetention` deletes finished runs (`RunStore.deleteFinishedRuns` returns their
  ids) and then all their tasks (`TaskExecutor.deleteTasksOfRuns`), the history window;
  `taskRetention` deletes finished tasks of any run (`deleteFinishedTasks`), a correctness bound
  that must stay above the longest pod downtime. `retention(d)` (`jabet.retention`) sets both. Database time (`now()`) is used for task claims and run
  leases (`RunStore` methods take a lease `Duration`, the store measures it); the runtime's `Clock`
  only for local timing (renewal cadence, node deadlines).
- **Run ownership:** the lease lives on the run row of the `RunStore`. Every save checks version and
  owner (`RunConflictException` otherwise); a run that hits a conflict stops locally *without*
  cancelling the tasks of its saved state (the new owner polls them), but cancels those its lost
  tick submitted. Taking a run over cancels the run's other open tasks
  (`TaskExecutor.cancelOrphanedTasks`, keeping `TaskNode.pendingTask` of the loaded state). `close()` with persistence hands runs over
  (save + release) instead of cancelling. An interrupted run thread with persistence stops like a lost
  run (#72, `abandon`, `runs.lost{reason=interrupted}`): no `tree.cancel`, the saved state stays the
  truth, the lease expires. Only a run that fails for real (`RuntimeException`) cancels its tree.
- **Unloading waiting runs** (#15, with persistence by default after `unloadAfter` = 3 × lease, `keepRunsLoaded()` /
  `jabet.unload-after=0` turns it off): after a tick, a run
  that got no wake-up (other than idle) for `unloadAfter`, doesn't poll and has no deadline within
  `unloadAfter` is saved, then `RunStore.park`ed (lease released without notification, `wake_at`
  and waiting task ids recorded) and detached; its handle stops working. The parking runtime keeps
  it in `parkedRuns` (registered before parking, mailbox checked after detaching, so no wake-up is
  lost) and reloads it on task / event notifications and at `wake_at` (local `DelayQueue`). Other
  runtimes ignore those notifications (no thundering herd); the recovery loop of every runtime
  calls `reloadParkedRuns` (`findParkedRuns` + `TaskExecutor.finishedTasks`) as the fallback.
  Reloading skips `cancelOrphanedTasks`. Postgres columns `parked`, `wake_at`, `waiting_tasks`.
- **Store errors are transient:** any non-conflict exception of `RunStore.save` is retried with
  backoff while the lease lasts (local clock from the last successful save); then the run stops
  like on a conflict. A failing `pendingEvents` only delays events. Only tree and codec errors
  fail a run.
- **Async results** are serializable values applied to the blackboard by the ticking thread, never
  blackboard mutations from inside the task (the task may run on another pod). Tasks run at least
  once, so they must be idempotent.
- **Agentic primitives** (HITL, LLM calls, ...) are not new node classes: they are builder methods
  that compose generic core nodes (`AsyncAction`, `AwaitEvent`, decorators) and attach a node
  `kind` so tooling can still tell them apart. This keeps the sealed hierarchy closed and lets the
  agentic layer live in its own module.
- **External events are data:** `runtime.signal(runId, event)` stores the event with the run (via
  the `RunStore`, so it works from any pod) and wakes the owner, which moves it into the
  `TreeState` inbox; `awaitEvent` nodes consume matching events. Each event is processed exactly
  once: it is deleted from the store in the same transaction that saves the state containing it.
  There is no `run.update(lambda)`: a lambda can't travel through the store. HITL is built on it.
- **Stateless run handles** (#51): `JabetRun` holds no link to the in-memory run, every method goes
  through the runtime, so it works on any pod, for parked runs and with or without persistence.
  `cancel` with persistence appends an internal cancel request to the run's events (the fixed
  marker `JabetRuntime.CANCEL_REQUEST`, not codec-encoded, so allowed value types can't reject it):
  it wakes / reloads the run like an event, `fetchEvents` keeps it out of the inbox and sets
  `cancelRequested`, the `CANCELLED` save deletes it. No new `RunStore` method.
- **Semaphores** (#69, `JabetSemaphore`, `.semaphore(Permit | List<Permit>, body)`): slots live
  in the `RunStore` (not a separate SPI), so the end of a run releases them in its terminal `save`
  transaction (and `deleteFinishedRuns`); nodes reach them through the transient `Permits` handle on
  `TreeState`. Without persistence the runtime has its own `InMemoryPermits` (per runtime only).
  Holder = `(runId, nodeId)`, acquire is idempotent (that is how a woken node and a new owner after
  takeover learn they hold the slot). Strict FIFO handoff: a release gives the slot to the oldest
  waiter in the same transaction and appends the fixed marker `RunStore.PERMIT_GRANTED` to its run,
  which wakes / reloads it like any event; `fetchEvents` keeps it out of the inbox. The limit of a
  handoff is the one stored by the key's latest acquire; lowered limits never revoke. Several permits
  are sorted by `(name, key)` (no deadlocks); slots taken stay held while waiting for the next.
  Store errors keep the node `RUNNING` (retry after 1 s); a release failing in `cancel` is left to
  the run's end. After every load (#72) the node acquires its held slots once more (first tick,
  `TreeState.permitsChecked`), as a saved state can claim a slot the store freed after the save. A
  lost slot: cancel the body, release the later slots, wait for the lost one again (fresh timeout),
  restart the body from scratch; counted as `jabet.permit.lost` (a metric, not a recorded `Failure`,
  so `retry` / `onFailure` don't react to it). Metrics are tagged with the permit `name` only, never the key.
- **`jabet-agentic` module:** primitives are factories returning fragments (`Fragment<BB>`)
  composed from core nodes, used via `.subtree(...)`: static for `Human`, instance methods for
  `Llm` (so the client and tools aren't passed to every call). Their
  SPIs (`LlmClient`, `HumanChannel`) live in `com.github.warmuuh.jabet.agentic`; the Spring AI
  adapter in the `springai` sub-package with Spring AI as an *optional* dependency. Only an
  in-memory `HumanChannel` for now, no Slack adapter.
- **HITL conversations:** the tree doesn't know the transport. The blackboard (`HumanConversing`)
  names the run's `HumanConversation`, chosen by whoever starts the run; the `HumanChannel` is
  infrastructure wired in at build time and routes by the conversation's type. A missing
  conversation fails the fragment (`JabetExecutionException`), there is no fallback channel.
- **HITL correlation:** every question gets a request id. `Human.*` uses the generic core node
  `requestReply` (`JabetRequestReply`, with an optional `sent` that applies the send task's result
  before waiting): it creates a correlation id `<nodeId>#<uuid>` on the ticking
  thread, keeps it in its memory, sends it with the request as a task (`CorrelatedRequest`; the run
  id comes from `TaskContext`) and only takes the reply with that id. Replies to earlier requests of
  the node (same prefix) are discarded. Inside `retry`, every attempt asks again with a new id.
- **LLM prompts and results are task values:** `LlmPrompt` is the task input, so everything a call
  needs must be in it (it may run on another pod), including the answer type (a `Class`, stored by
  name by the codec).

- **Failures are recorded, not thrown:** `TreeState` keeps the run's most recent `Failure` (node
  id, `FailureKind`, exception type, message) plus a `failureCount`, both persisted by the codecs.
  A newer failure replaces the older one; it is not cleared when a selector recovers (standard BT
  libraries don't model this; keeping it simple). Nodes that need *their* child's failure compare
  `failureCount()` from before ticking the child (`failureSince(count)`). `FinishedRun.failure()`
  shows it for `FAILED` runs (decoded from the stored state on other pods); the runtime records a
  failure with a null node id when it fails a run itself. Plain `FAILURE` results record nothing.
- **`onFailure`** is a core node (`JabetOnFailure`, two children: body `…/0`, handler `…/1`), not
  composed from others, because a handler needs the `TreeState`'s failure, which leaves can't read.
  The handler's result is the result (selector semantics); a recovering handler clears the failure.
  The failure reaches the handler as a read-only `Local<Failure>` (#65), not via a blackboard
  `bind`; only `jabet-fsm`'s `StateBuilder.onFailure(target, bind)` keeps a `bind`, because the
  target state is outside the handler's scope.
- **`ensure` / `resource`** (#48, `JabetEnsure`): the cleanup is a `SideEffect` run as a task, not
  a subtree, because `cancel` is synchronous and has no blackboard. Its input is read once (after
  `acquire` / when the body starts) and kept in memory. After the body finished the node waits for
  the release and returns the body's result; on cancel while the body runs the release is submitted
  fire-and-forget (`skipNotify`, may be dropped, failure not recorded); a running release is never
  cancelled. No detached cleanups in `TreeState`, no waiting on re-entry.
- **Failure kinds:** `ERROR`, `TRANSIENT` (a `TransientException` in the cause chain), `LOST`
  (`TaskStatus.Unknown`, which still fails the node; retrying resubmits) and `CANCELLED`.
  `TaskStatus.Failed(kind, type, message)` carries them across pods (Postgres columns
  `error_kind`, `error_type`). Adapters map their library's transient errors to
  `TransientException` (`SpringAiLlmClient`: `TransientAiException`, matched by class name).

## Known limitations

- A changed tree needs a new version; runs in progress can't move to it (the old version stays
  registered until they are done).
- Further gaps are tracked as GitHub issues; add new ones there.

## Tests

JUnit Jupiter 6 + AssertJ, in each module's `src/test/java`. Assert on results; don't just print. Use
`// given` / `// when` / `// then` sections.

- Build trees through `Jabet.tree(...)` in tests, not node constructors, so IDs match real usage.
- The node hierarchy is sealed, so tests cannot write fake nodes. To get `RUNNING`, use
  `actionWithResult(bb -> done.get() ? SUCCESS : RUNNING)`. To set up a specific state, put memory
  records into `TreeState` by hand, e.g. `treeState.put(NodeId.root(), new SequenceMemory(1))`.
- Test helpers live in `jabet-core/src/test/.../support/` (shared via the test-jar):
  `ManualTaskExecutor` (thread-safe; tasks run only when the test calls `complete`/`completeAll`;
  also `lose`, `cancelledTasks`, `pendingTaskOf(nodeId)`, `attachedResolvers`), `MutableClock` and
  `Fixtures`. Use them instead of sleeping. Real threads are only used in the runtime and
  executor tests and in `jabet-postgres`.
- Runtime tests use a long idle interval (1 minute) with 5-second timeouts, so they fail if a wake-up
  is not event-driven. When asserting that a task was interrupted, first wait until the task has
  started: a task cancelled before it starts is never interrupted.
- When a test makes an old owner lose a run through a save conflict, trigger that save before another
  runtime loads the run. Otherwise the new owner may consume the event first and the old owner has
  nothing to save, so it stays loaded until its lease renewal.
- If a work lambda only throws, Java cannot infer its result type: write
  `.<String, String>asyncAction(...)`.
- SPI contract tests: `AbstractRunStoreTest`, `AbstractTaskExecutorTest` and `AbstractCodecTest` in
  `support/`. The executor contract attaches a resolver for a per-test tree name and also passes
  the work to `submit`, so local and distributed executors run the same tests. Every
  implementation (in core or in a backend module) gets a test class extending them. Use
  `Fixtures` for blackboards, task values and custom memory that every codec must support.
- Agentic tests: `HumanTest` uses the real runtime with `InMemoryHumanChannel` (wait for the
  request before answering); `LlmTest` uses `ScriptedLlmClient` with `ManualTaskExecutor`;
  `SpringAiLlmClientTest` uses a fake `ChatModel` behind `ChatClient.create(...)` (no network).
  Spring AI 2 only attaches tools if `ChatModel.getOptions()` returns `ToolCallingChatOptions`,
  so the fake overrides it.
- Never rely on the order in which `CompletableFuture` callbacks run: the runtime unregisters a run
  (`detach()`) *before* completing its result, so `isLoaded` is never true for a finished run.
- Multi-pod tests: two `JabetRuntime`s with `recoverAutomatically(false)` sharing one store and one
  `ManualTaskExecutor` (see `JabetRuntimePersistenceTest`). Check where a run is loaded with
  `isLoaded`, and wait for a pod to stop a run with `await(() -> !pod.isLoaded(id))`. To make a run
  tick (and save) without changing its tree, signal an event it doesn't consume;
  `ManualTaskExecutor.notifyWithoutCompleting` wakes it without any change.
- Work passed directly to `TaskExecutor.submit` (SPI tests) is a plain `Function`: test code that
  blocks there must handle `InterruptedException` itself.
- Assert that `TreeState` is empty after a terminal result, so leaked memory gets caught
  (except for `Once` caches, which stay until reset).

## Commits

Always use [Conventional Commits](https://www.conventionalcommits.org/) (`feat:`, `fix:`,
`refactor:`, `docs:`, `test:`, `chore:`, `ci:` ...): release-please derives the next version and
the changelog from them. `feat:` bumps the minor version, `fix:` (and `perf:`) the patch version, a
`!` after the type (`feat!:`) or a `BREAKING CHANGE:` footer a breaking change (minor while < 1.0,
major afterwards). Other types don't trigger a release. A PR title must follow the same format
(squash merges use it as the commit message).

## CI and releases

- `.github/workflows/build.yml` runs `mvn verify` (with Docker for Testcontainers) for every PR and
  push to `main`.
- `.github/workflows/release.yml` runs release-please on `main` (`release-please-config.json`,
  `.release-please-manifest.json`). It keeps a release PR open (changelog + version); merging it
  tags `vX.Y.Z`, creates the GitHub release and publishes all modules except `jabet-examples` to
  Maven Central (Central Portal, `-Prelease`: sources, javadoc, GPG signatures).
- The version in the poms is the CI-friendly `${revision}` (`0.0.0-SNAPSHOT` locally); the release
  build passes `-Drevision=X.Y.Z`, and `flatten-maven-plugin` resolves it in installed / published
  poms. Never put a fixed version into a module pom.
- Central rejects poms without `<name>` and `<description>` (it does not count inherited ones), so
  every published module declares both. New modules too.
- Secrets: `CENTRAL_USERNAME` / `CENTRAL_TOKEN` (Central Portal user token), `GPG_PRIVATE_KEY`
  (armored), `GPG_PASSPHRASE`.
