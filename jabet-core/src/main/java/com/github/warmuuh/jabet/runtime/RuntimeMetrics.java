package com.github.warmuuh.jabet.runtime;

import static com.github.warmuuh.jabet.metrics.JabetMetrics.*;

import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.PermitCount;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.TaskQueueStats;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.TimeGauge;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/** The meters of a {@link JabetRuntime}; see {@link com.github.warmuuh.jabet.metrics.JabetMetrics}. */
final class RuntimeMetrics {

  private record GaugeKey(String name, Tags tags) {}

  private final MeterRegistry registry;
  private final ConcurrentMap<TreeRef, AtomicInteger> activeRuns = new ConcurrentHashMap<>();
  /** Values of the cluster gauges, set by the poller. */
  private final ConcurrentMap<GaugeKey, AtomicLong> clusterValues = new ConcurrentHashMap<>();
  /** Gauges this runtime registered, removed again on close. */
  private final List<Meter> gauges = new CopyOnWriteArrayList<>();

  RuntimeMetrics(MeterRegistry registry) {
    this.registry = registry;
  }

  MeterRegistry registry() {
    return registry;
  }

  // --- trees and runs

  void treeRegistered(TreeRef tree) {
    gauges.add(Gauge.builder(TREES_REGISTERED, () -> 1)
        .tags(treeTags(tree).and(TAG_FINGERPRINT, tree.fingerprint()))
        .description("Tree versions registered in this runtime")
        .register(registry));
    AtomicInteger active = activeRuns.computeIfAbsent(tree, ref -> new AtomicInteger());
    gauges.add(Gauge.builder(RUNS_ACTIVE, active, AtomicInteger::get).tags(treeTags(tree))
        .description("Runs loaded in this runtime")
        .register(registry));
  }

  void runLaunched(TreeRef tree) {
    activeRuns.computeIfAbsent(tree, ref -> new AtomicInteger()).incrementAndGet();
  }

  void runDetached(TreeRef tree) {
    activeRuns.computeIfAbsent(tree, ref -> new AtomicInteger()).decrementAndGet();
  }

  void runStarted(TreeRef tree) {
    registry.counter(RUNS_STARTED, treeTags(tree)).increment();
  }

  void runFinished(TreeState treeState, RunStatus status, Instant now) {
    Tags tags = treeTags(treeState.tree()).and(TAG_STATUS, lower(status));
    registry.counter(RUNS_FINISHED, tags).increment();
    treeState.startedAt().ifPresent(startedAt -> {
      Duration duration = Duration.between(startedAt, now);
      if (!duration.isNegative()) {
        registry.timer(RUN_DURATION, tags).record(duration);
      }
    });
  }

  // --- ticks

  Timer.Sample startTimer() {
    return Timer.start(registry);
  }

  void tick(TreeRef tree, Timer.Sample sample, Object result) {
    sample.stop(registry.timer(TICK, treeTags(tree).and(TAG_RESULT, lower(result))));
  }

  void wakeUp(TreeRef tree, String reason) {
    registry.counter(WAKEUPS, treeTags(tree).and(TAG_REASON, reason)).increment();
  }

  void tickUnchanged(TreeRef tree, String reason) {
    registry.counter(TICKS_UNCHANGED, treeTags(tree).and(TAG_REASON, reason)).increment();
  }

  // --- persistence

  void save(TreeRef tree, Timer.Sample sample, String outcome) {
    sample.stop(registry.timer(STORE_SAVE, treeTags(tree).and(TAG_OUTCOME, outcome)));
  }

  void storeError(String operation) {
    registry.counter(STORE_ERRORS, TAG_OPERATION, operation).increment();
  }

  void codec(TreeRef tree, Timer.Sample sample, String operation) {
    sample.stop(registry.timer(CODEC, treeTags(tree).and(TAG_OPERATION, operation)));
  }

  void stateSize(TreeRef tree, String state, String blackboard) {
    summary(tree, "state").record(state.length());
    summary(tree, "blackboard").record(blackboard.length());
  }

  private DistributionSummary summary(TreeRef tree, String part) {
    return DistributionSummary.builder(STATE_SIZE).baseUnit("bytes")
        .description("Encoded size of a run's state and blackboard when saved")
        .tags(treeTags(tree).and(TAG_PART, part)).register(registry);
  }

  void purged(String type, int count) {
    if (count > 0) {
      registry.counter(PURGED, TAG_TYPE, type).increment(count);
    }
  }

  // --- ownership

  void leaseRenewed(TreeRef tree) {
    registry.counter(LEASE_RENEWALS, treeTags(tree)).increment();
  }

  void runLost(TreeRef tree, String reason) {
    registry.counter(RUNS_LOST, treeTags(tree).and(TAG_REASON, reason)).increment();
  }

  void takeover(TreeRef tree, String reason) {
    registry.counter(RUNS_TAKEOVERS, treeTags(tree).and(TAG_REASON, reason)).increment();
  }

  void handover(TreeRef tree) {
    registry.counter(RUNS_HANDOVERS, treeTags(tree)).increment();
  }

  void unloaded(TreeRef tree) {
    registry.counter(RUNS_UNLOADED, treeTags(tree)).increment();
  }

  void reloaded(TreeRef tree, String reason) {
    registry.counter(RUNS_RELOADED, treeTags(tree).and(TAG_REASON, reason)).increment();
  }

  // --- events

  void signalled(Object event, boolean accepted) {
    registry.counter(EVENTS_SIGNALLED, TAG_TYPE, typeOf(event),
        TAG_OUTCOME, accepted ? "accepted" : "rejected").increment();
  }

  void eventReceived(TreeRef tree, Object event) {
    registry.counter(EVENTS_RECEIVED, treeTags(tree).and(TAG_TYPE, typeOf(event))).increment();
  }

  /** Counts the events per type that left the inbox since {@code before} was taken. */
  void eventsRemoved(TreeRef tree, String name, Map<String, Integer> before, TreeState treeState) {
    if (before.isEmpty()) {
      return;
    }
    Map<String, Integer> after = eventTypes(treeState);
    before.forEach((type, count) -> {
      int removed = count - after.getOrDefault(type, 0);
      if (removed > 0) {
        registry.counter(name, treeTags(tree).and(TAG_TYPE, type)).increment(removed);
      }
    });
  }

  static Map<String, Integer> eventTypes(TreeState treeState) {
    List<Object> events = treeState.eventsSnapshot();
    if (events.isEmpty()) {
      return Map.of();
    }
    Map<String, Integer> types = new HashMap<>();
    events.forEach(event -> types.merge(typeOf(event), 1, Integer::sum));
    return types;
  }

  // --- failures

  void failures(TreeRef tree, List<Failure> failures, Function<Failure, String> nodeKind) {
    failures.forEach(failure -> registry.counter(FAILURES, treeTags(tree).and(
        TAG_KIND, lower(failure.kind()),
        TAG_EXCEPTION, orNone(failure.type()),
        TAG_NODE_KIND, nodeKind.apply(failure))).increment());
  }

  // --- cluster

  void clusterRuns(Map<TreeRef, Long> active, Map<TreeRef, Long> unowned) {
    setCluster(CLUSTER_RUNS_ACTIVE, active, Long::longValue);
    setCluster(CLUSTER_RUNS_UNOWNED, unowned, Long::longValue);
  }

  void clusterTasks(Map<TreeRef, TaskQueueStats> stats) {
    setCluster(CLUSTER_TASKS_PENDING, stats, TaskQueueStats::pending);
    setCluster(CLUSTER_TASKS_RUNNING, stats, TaskQueueStats::running);
    setCluster(CLUSTER_TASKS_OLDEST_PENDING, stats, value -> value.oldestPending().toMillis());
  }

  /** Orphaned work per tree version; tagged with the fingerprint, which tells a forgotten version bump. */
  void clusterOrphans(Map<TreeRef, Long> runs, Map<TreeRef, Long> tasks) {
    setCluster(CLUSTER_RUNS_ORPHANED, runs, Long::longValue, RuntimeMetrics::fingerprintTags);
    setCluster(CLUSTER_TASKS_ORPHANED, tasks, Long::longValue, RuntimeMetrics::fingerprintTags);
  }

  /** Held and waiting slots per semaphore name; names that disappeared go to 0. */
  void clusterPermits(Map<String, PermitCount> counts) {
    setByName(CLUSTER_PERMITS_HELD, counts, PermitCount::held);
    setByName(CLUSTER_PERMITS_WAITING, counts, PermitCount::waiting);
  }

  private void setByName(String meter, Map<String, PermitCount> counts, Function<PermitCount, Long> value) {
    Map<Tags, Long> byTags = new HashMap<>();
    counts.forEach((name, count) -> byTags.put(Tags.of(TAG_NAME, name), value.apply(count)));
    setGauges(meter, byTags);
  }

  private static Tags fingerprintTags(TreeRef tree) {
    return treeTags(tree).and(TAG_FINGERPRINT, tree.fingerprint());
  }

  private <V> void setCluster(String name, Map<TreeRef, V> values, Function<V, Long> value) {
    setCluster(name, values, value, JabetMetrics::treeTags);
  }

  /** Sets the gauges of {@code name} to the new values; trees that disappeared go to 0. */
  private <V> void setCluster(String name, Map<TreeRef, V> values, Function<V, Long> value,
      Function<TreeRef, Tags> tagsOf) {
    Map<Tags, Long> byTags = new HashMap<>();
    values.forEach((tree, v) -> byTags.merge(tagsOf.apply(tree), value.apply(v), Long::sum));
    setGauges(name, byTags);
  }

  private void setGauges(String name, Map<Tags, Long> byTags) {
    clusterValues.forEach((key, gauge) -> {
      if (key.name().equals(name) && !byTags.containsKey(key.tags())) {
        gauge.set(0);
      }
    });
    byTags.forEach((tags, v) -> clusterValues.computeIfAbsent(new GaugeKey(name, tags), key -> {
      AtomicLong gauge = new AtomicLong();
      gauges.add(name.equals(CLUSTER_TASKS_OLDEST_PENDING)
          ? TimeGauge.builder(name, gauge, TimeUnit.MILLISECONDS, AtomicLong::get).tags(tags).register(registry)
          : Gauge.builder(name, gauge, AtomicLong::get).tags(tags).register(registry));
      return gauge;
    }).set(v));
  }

  /** Removes the gauges of this runtime, so that a closed runtime doesn't report trees anymore. */
  void close() {
    gauges.forEach(registry::remove);
    gauges.clear();
  }

  private static String lower(Object value) {
    return value.toString().toLowerCase(Locale.ROOT);
  }
}
