# Metrics and health

jabet reports metrics through [Micrometer](https://micrometer.io). Pass a `MeterRegistry` to the
services; the runtime, the task executor and the Postgres executor report to it:

```java
JabetServices services = JabetServices.defaults()
    .withTaskExecutor(executor)
    .withMeterRegistry(meterRegistry);           // default: JabetMetrics.none(), records nothing
JabetRuntime runtime = JabetRuntime.builder(services)
    .persistence(store, codec)
    .clusterMetrics(Duration.ofSeconds(30))      // opt-in, see "Cluster gauges"
    .build();
```

With the Spring Boot starter, the application's `MeterRegistry` (from actuator) is used
automatically.

- Build the trees with the same services as the runtime: nodes submit their tasks through the
  services' executor, which `JabetServices` wraps in a `MeteredTaskExecutor` when a registry is set.
- Use one registry per runtime. Gauges with the same name and tags can only be registered once, so
  two runtimes in one JVM (e.g. in tests) need two registries.
- Meter names and tag keys are constants in `JabetMetrics`.

## Tags

Every meter of a run or task has `tree` (registered name) and `version`. Further tags are listed
per meter. `none` stands for a missing value (e.g. a node without kind). There is no tag for the run
id or the node id: both would create a time series per run or node.

## Local meters

These describe what this runtime (pod) does. Sum them across pods for the cluster totals.

### Trees and runs

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.trees.registered` | gauge | `fingerprint` | 1 per registered tree version. Differing fingerprints of a version across pods mean a forgotten version bump. |
| `jabet.runs.active` | gauge | | Runs loaded in this runtime (unloaded runs don't count). |
| `jabet.runs.started` | counter | | Runs started here. |
| `jabet.runs.finished` | counter | `status` (`succeeded`, `failed`, `cancelled`) | Runs that ended here. |
| `jabet.run.duration` | timer | `status` | Start to end of a run, also if it moved between pods (the start time is stored with the run). |

### Ticks

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.tick` | timer | `result` (`running`, `success`, `failure`, `error`) | Duration of one tick. Leaf lambdas run on the ticking thread, so slow user code shows up here. |
| `jabet.wakeups` | counter | `reason` (`task`, `event`, `deadline`, `idle`, `cancel`, `handover`; a cancel through the store counts as `event`) | Why a waiting run woke up. A high share of `idle` means runs poll by returning `RUNNING`, or wait without anything happening. |
| `jabet.ticks.unchanged` | counter | `reason` | Ticks that changed neither state nor blackboard nor inbox (only with persistence, where the encoded state is compared). Together with `idle` wake-ups, this is the cost of waiting runs (#15). |

### Persistence and codec

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.store.save` | timer | `outcome` (`success`, `conflict`, `error`) | Every save attempt. `error`s are retried while the lease lasts. |
| `jabet.store.errors` | counter | `operation` (`pending-events`, `release`, `recovery`, `takeover`, `cluster-metrics`, `heartbeat`) | Other store calls that failed; no tree tags. |
| `jabet.state.size` | distribution summary (bytes) | `part` (`state`, `blackboard`) | Encoded size when saved. Blackboards that collect LLM conversations grow here. |
| `jabet.codec` | timer | `operation` (`encode`, `decode`) | Encoding state and blackboard per tick, decoding on takeover. |
| `jabet.purged` | counter | `type` (`runs`, `tasks`); no tree tags | Finished runs and tasks deleted by the retention. |

### Ownership

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.lease.renewals` | counter | | Saves only to renew the lease. |
| `jabet.runs.lost` | counter | `reason` (`conflict`, `store-unavailable`, `interrupted`) | Runs this pod stopped because another pod owns them now, because the store was unavailable until the lease expired, or because the run's thread was interrupted (with persistence; another pod takes the run over once its lease expired). |
| `jabet.runs.takeovers` | counter | `reason` (`released`, `recovered`) | Runs taken over from another pod: right after it released them, or found by the recovery (expired lease). |
| `jabet.runs.handovers` | counter | | Runs saved and released on `close()`. |
| `jabet.runs.unloaded` | counter | | Runs unloaded and parked in the store because they only waited (`unloadAfter`). |
| `jabet.runs.reloaded` | counter | `reason` (`task`, `event`, `deadline`, `sweep`) | Parked runs loaded again: by the pod that parked them on a notification or at their deadline, or by the recovery loop of any pod (`sweep`). A high share of `sweep` points to lost notifications or pods that went away. Unloads far above reloads plus finished runs mean runs stay parked. |

### Events

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.events.signalled` | counter | `type`, `outcome` (`accepted`, `rejected`); no tree tags | `runtime.signal(...)` calls; `rejected` if the run is unknown or finished. |
| `jabet.events.received` | counter | `type` | Events moved into a run's inbox by its owner. |
| `jabet.events.consumed` | counter | `type` | Events taken from the inbox by `awaitEvent` / `pollEvent` nodes. |
| `jabet.events.expired` | counter | `type` | Events dropped by the `eventExpiry`. |

`type` is the class name of the event.

### Failures

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.failures` | counter | `kind` (`error`, `transient`, `lost`, `cancelled`), `exception`, `node.kind` | Every recorded `Failure` (see [error-handling.md](error-handling.md)), also those a `retry` or `onFailure` recovers from. `node.kind` is the kind of the failed node (e.g. `llm`), `runtime` if the runtime failed the run itself. |

Plain `FAILURE` results (a condition that doesn't hold) record no failure and are not counted.

### Semaphores

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.permit.wait` | timer | `name` | How long a `semaphore` node waited for a slot, recorded when it got it (0 if it was free). `name` is the permit's name; keys are never tags, they can be unbounded (one per repository). |
| `jabet.permit.lost` | counter | `name` | A `semaphore` node found after a load that the store no longer gives it a slot its saved state held, so it cancelled its body and waits for the slot again. Should stay 0. |

### Tasks

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.tasks.submitted` | counter | `kind` | Tasks submitted by this pod's runs. `kind` is the node's kind (`llm`, `llm-agent`, `human-approval`, ...). |
| `jabet.task` | timer | `kind`, `outcome` (`success`, `error`, `cancelled`), `exception` | Task work that ran on this pod, also for tasks submitted elsewhere. |
| `jabet.tasks.active` | long task timer | `kind` | Task work running on this pod right now. |

`PostgresTaskExecutor` (with `.meterRegistry(...)`, done by the starter) adds:

| Meter | Type | Tags | Meaning |
|---|---|---|---|
| `jabet.tasks.reclaimed` | counter | | Tasks claimed again because the claim of an earlier attempt expired (its worker died or stalled). |
| `jabet.tasks.given.up` | counter | | Tasks failed after `maxAttempts` expired claims (poison tasks). |
| `jabet.workers.busy` | gauge | `worker` | Tasks running on this pod's workers. |
| `jabet.workers.capacity` | gauge | `worker` | Number of workers on this pod. |

## Cluster gauges

Some values only exist in the store, because no pod holds them: runs without owner, tasks no worker
has claimed yet. They are store queries, so they are opt-in: `clusterMetrics(interval)` on the
runtime builder (starter: `jabet.metrics.cluster.enabled=true`) starts a background thread that
queries every `interval` and caches the values; the gauges only read the cache, so scraping doesn't
query the store.

| Meter | Tags | Meaning |
|---|---|---|
| `jabet.cluster.runs.active` | | Active runs of all pods. |
| `jabet.cluster.runs.unowned` | | Active runs whose lease is free or expired; parked (unloaded) runs don't count. Runs show up briefly while they move between pods; a value that stays up means no pod takes them over. |
| `jabet.cluster.tasks.pending` | | Tasks waiting for a worker (distributed executors only). |
| `jabet.cluster.tasks.running` | | Tasks claimed by a worker. |
| `jabet.cluster.tasks.oldest.pending` | | How long the oldest pending task has been waiting; the saturation signal for workers. |
| `jabet.cluster.runs.orphaned` | `fingerprint` | Active runs (parked ones included) of tree versions that no live pod has registered: no pod will ever resume them. |
| `jabet.cluster.tasks.orphaned` | `fingerprint` | Pending tasks of tree versions that no live pod has registered (distributed executors only): no worker will ever claim them. |
| `jabet.cluster.permits.held` | `name` (no tree tags) | Held semaphore slots per permit name, over all keys. Per-key holders and waiters: `runtime.permitStatus(name)`. Without persistence: this runtime's. |
| `jabet.cluster.permits.waiting` | `name` (no tree tags) | Runs (semaphore nodes) waiting for a slot per permit name. |

Enable them on one pod or deployment. Every pod that enables them reports the same values, so
aggregate them with `max`, not `sum`. Registered trees without runs or tasks report 0.

**Orphaned work.** A single pod can't tell "runs I can't take over" (normal when pods deliberately
run different trees) from "runs nobody can take over". So every runtime with persistence sends a
heartbeat with its registered trees to the store (see
[pod registry](runtime-and-distribution.md#pod-registry-and-orphaned-work)), and the cluster refresh
compares active runs and pending tasks with the union of the trees of all live pods. The orphaned
gauges also carry the `fingerprint` tag, because a forgotten version bump shows up exactly there (same
name and version, other fingerprint). Typical causes: a removed tree version that still had runs, a
forgotten registration, a changed tree without a new version.

In a rolling deployment the old pods keep sending heartbeats until they stop, and new runs only
start on pods that have the tree, so orphans are rare and short-lived there. Alert on them with a
delay (e.g. `for: 10m` in a Prometheus rule) rather than at once; jabet itself has no grace period
besides the pod timeout (default 3 lease durations).

Latencies (handover, task wait, completion to tick), wait reasons, inbox size and the health of
the Postgres listeners and workers are open in #39.

## Health

`runtime.health()` returns a `RuntimeHealth`: whether the runtime is running, whether the store
answers (a lookup of an unknown run), the active runs, and the *stuck* runs, whose current tick takes
longer than the lease duration (a blocking leaf; with persistence such a run loses its lease). The
starter turns it into a health indicator (`jabet`, with Spring Boot's health support on the
classpath): `DOWN` if the runtime is closed or the store can't be reached, stuck runs and the
registered trees as details. With cluster metrics, `RuntimeHealth` also carries the orphaned runs and
tasks per tree version from the last refresh (the starter shows them as `orphanedRuns` /
`orphanedTasks`, `name@version:fingerprint` → count); they never make the runtime unhealthy, because
restarting it wouldn't help.
