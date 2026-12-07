package com.github.warmuuh.jabet.metrics;

import com.github.warmuuh.jabet.core.TreeRef;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;

/**
 * Names and tags of the meters jabet reports to the {@link MeterRegistry} of its
 * {@link com.github.warmuuh.jabet.JabetServices}. Every meter of a run or task is tagged with
 * {@link #TAG_TREE} and {@link #TAG_VERSION}. See {@code docs/metrics.md} for what each meter means.
 */
public final class JabetMetrics {

  /** Tag value for a missing value, e.g. the kind of a node without kind. */
  public static final String NONE = "none";

  public static final String TAG_TREE = "tree";
  public static final String TAG_VERSION = "version";
  public static final String TAG_FINGERPRINT = "fingerprint";
  public static final String TAG_STATUS = "status";
  public static final String TAG_RESULT = "result";
  public static final String TAG_REASON = "reason";
  public static final String TAG_OUTCOME = "outcome";
  public static final String TAG_KIND = "kind";
  public static final String TAG_NODE_KIND = "node.kind";
  public static final String TAG_EXCEPTION = "exception";
  public static final String TAG_TYPE = "type";
  public static final String TAG_PART = "part";
  public static final String TAG_OPERATION = "operation";
  /** Name of a semaphore ({@code Permit.name()}); keys are never tags (unbounded). */
  public static final String TAG_NAME = "name";

  // trees and runs (local: this runtime)
  public static final String TREES_REGISTERED = "jabet.trees.registered";
  public static final String RUNS_ACTIVE = "jabet.runs.active";
  public static final String RUNS_STARTED = "jabet.runs.started";
  public static final String RUNS_FINISHED = "jabet.runs.finished";
  public static final String RUN_DURATION = "jabet.run.duration";

  // ticks
  public static final String TICK = "jabet.tick";
  public static final String WAKEUPS = "jabet.wakeups";
  public static final String TICKS_UNCHANGED = "jabet.ticks.unchanged";

  // persistence and codec
  public static final String STORE_SAVE = "jabet.store.save";
  public static final String STORE_ERRORS = "jabet.store.errors";
  public static final String STATE_SIZE = "jabet.state.size";
  public static final String CODEC = "jabet.codec";
  public static final String PURGED = "jabet.purged";

  // ownership
  public static final String LEASE_RENEWALS = "jabet.lease.renewals";
  public static final String RUNS_LOST = "jabet.runs.lost";
  public static final String RUNS_TAKEOVERS = "jabet.runs.takeovers";
  public static final String RUNS_HANDOVERS = "jabet.runs.handovers";
  public static final String RUNS_UNLOADED = "jabet.runs.unloaded";
  public static final String RUNS_RELOADED = "jabet.runs.reloaded";

  // events
  public static final String EVENTS_SIGNALLED = "jabet.events.signalled";
  public static final String EVENTS_RECEIVED = "jabet.events.received";
  public static final String EVENTS_CONSUMED = "jabet.events.consumed";
  public static final String EVENTS_EXPIRED = "jabet.events.expired";

  // failures
  public static final String FAILURES = "jabet.failures";

  // tasks
  public static final String TASKS_SUBMITTED = "jabet.tasks.submitted";
  public static final String TASK = "jabet.task";
  public static final String TASKS_ACTIVE = "jabet.tasks.active";
  public static final String TASKS_RECLAIMED = "jabet.tasks.reclaimed";
  public static final String TASKS_GIVEN_UP = "jabet.tasks.given.up";
  public static final String WORKERS_BUSY = "jabet.workers.busy";
  public static final String WORKERS_CAPACITY = "jabet.workers.capacity";

  // semaphores
  public static final String PERMIT_WAIT = "jabet.permit.wait";
  public static final String PERMIT_LOST = "jabet.permit.lost";

  // cluster (store queries, opt-in)
  public static final String CLUSTER_RUNS_ACTIVE = "jabet.cluster.runs.active";
  public static final String CLUSTER_RUNS_UNOWNED = "jabet.cluster.runs.unowned";
  public static final String CLUSTER_TASKS_PENDING = "jabet.cluster.tasks.pending";
  public static final String CLUSTER_TASKS_RUNNING = "jabet.cluster.tasks.running";
  public static final String CLUSTER_TASKS_OLDEST_PENDING = "jabet.cluster.tasks.oldest.pending";
  public static final String CLUSTER_RUNS_ORPHANED = "jabet.cluster.runs.orphaned";
  public static final String CLUSTER_TASKS_ORPHANED = "jabet.cluster.tasks.orphaned";
  public static final String CLUSTER_PERMITS_HELD = "jabet.cluster.permits.held";
  public static final String CLUSTER_PERMITS_WAITING = "jabet.cluster.permits.waiting";

  private static final MeterRegistry NO_METRICS = new CompositeMeterRegistry();

  private JabetMetrics() {
  }

  /**
   * Registry that records nothing, the default of {@code JabetServices}. Don't add registries to it;
   * pass your own registry to the services instead.
   */
  public static MeterRegistry none() {
    return NO_METRICS;
  }

  public static boolean isNone(MeterRegistry registry) {
    return registry == NO_METRICS;
  }

  /** {@code tree} and {@code version} of {@code tree}, {@link #NONE} for unregistered trees. */
  public static Tags treeTags(TreeRef tree) {
    return tree == null ? Tags.of(TAG_TREE, NONE, TAG_VERSION, NONE)
        : Tags.of(TAG_TREE, tree.name(), TAG_VERSION, String.valueOf(tree.version()));
  }

  /** {@code value}, or {@link #NONE} if it is null. */
  public static String orNone(String value) {
    return value == null ? NONE : value;
  }

  /** Class name of an event or value, used as {@link #TAG_TYPE}. */
  public static String typeOf(Object value) {
    return value == null ? NONE : value.getClass().getName();
  }
}
