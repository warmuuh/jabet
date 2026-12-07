package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.InMemoryPermits;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.core.Permits;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TaskNode;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.ParkedRun;
import com.github.warmuuh.jabet.spi.PermitAcquisition;
import com.github.warmuuh.jabet.spi.PermitStatus;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskQueueStats;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ConcurrentNavigableMap;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Event-driven tick loop. Every run ticks on its own virtual thread and sleeps until something can
 * change the outcome:
 * <ul>
 *   <li>a task of the run finished ({@link com.github.warmuuh.jabet.spi.TaskExecutor} listener),</li>
 *   <li>a node's requested wake-up time is reached (e.g. a timeout deadline),</li>
 *   <li>an event was signalled or the run was cancelled, or</li>
 *   <li>the idle interval passed, for leaves that poll by returning RUNNING.</li>
 * </ul>
 * After an idle wake-up the run rechecks the store for events whose notification got lost, at most
 * every {@link Builder#notificationRecheck notification recheck interval}.
 *
 * <p>Trees are registered under a name and must be built with the same {@link JabetServices} as
 * the runtime. With {@link Builder#persistence persistence}, every run is saved to a
 * {@link RunStore} after each tick, owned through a lease, and taken over by another runtime
 * (pod) if its owner disappears. Runs and tasks carry the tree's name, version and
 * {@link JabetTrees#fingerprint fingerprint} ({@link TreeRef}): a runtime only takes over runs, and
 * runs tasks, of a tree version it has registered with the same structure. Several versions of a
 * tree can be registered side by side: new runs start with the latest, running ones stay on theirs.
 *
 * <p>With {@link Builder#unloadAfter unloadAfter}, runs that only wait (e.g. for a human) are
 * unloaded after a while: saved and parked in the store, without lease, thread or memory. The
 * runtime that parked a run loads it again on a notification or when its deadline is due; the
 * recovery loop of every runtime picks up the rest ({@link #reloadParkedRuns}).
 *
 * <p>The runtime reports metrics to the services' {@link JabetServices#meterRegistry() registry}
 * (see {@link com.github.warmuuh.jabet.metrics.JabetMetrics}); use one registry per runtime. Cluster
 * gauges, which query the store, are opt-in ({@link Builder#clusterMetrics}).
 */
public final class JabetRuntime implements AutoCloseable {

  private static final Duration DEFAULT_IDLE_INTERVAL = Duration.ofSeconds(1);
  private static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(30);
  private static final Duration DEFAULT_NOTIFICATION_RECHECK = Duration.ofSeconds(30);
  /** Default of {@link Builder#unloadAfter}, in lease durations. */
  private static final int DEFAULT_UNLOAD_AFTER_LEASES = 3;
  /** Default of {@link Builder#podTimeout}, in lease durations. */
  private static final int DEFAULT_POD_TIMEOUT_LEASES = 3;
  /** Value in {@link #parkedRuns} for runs without a wake-up time. */
  private static final Instant NO_WAKE_UP = Instant.MAX;
  private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);
  private static final int RECOVERY_BATCH = 100;
  private static final Duration PURGE_INTERVAL = Duration.ofMinutes(1);
  private static final Duration FIRST_SAVE_RETRY = Duration.ofMillis(50);

  // reasons why a run woke up (metrics)
  private static final String WAKE_TASK = "task";
  private static final String WAKE_EVENT = "event";
  private static final String WAKE_DEADLINE = "deadline";
  private static final String WAKE_IDLE = "idle";
  private static final String WAKE_START = "start";
  private static final String WAKE_SWEEP = "sweep";
  private static final String WAKE_PERMIT = "permit";
  /**
   * Stored event that asks the run's owner to cancel it ({@link #cancel}). A fixed marker instead
   * of a codec-encoded value, so that no codec setting (e.g. allowed value types) can reject it;
   * the codecs never produce it (JSON objects, Base64).
   */
  static final String CANCEL_REQUEST = "jabet:cancel-request";

  private record Registration<BB>(TreeRef ref, JabetNode<BB, ?> tree, Class<BB> blackboardType,
                                  Map<NodeId, JabetNode<BB, ?>> nodes) {}

  private record Persistence(RunStore store, JabetCodec codec, String owner, Duration leaseDuration) {}

  /** Without persistence: outcome of a run that finished in this runtime. */
  private record LocalOutcome(CompletableFuture<FinishedRun<?>> outcome, Instant finishedAt) {}

  /** Wake-up of a run this runtime parked; stale once the run left {@link #parkedRuns}. */
  private record ParkedWakeUp(RunId runId, Instant wakeAt, long dueNanos) implements Delayed {
    @Override
    public long getDelay(TimeUnit unit) {
      return unit.convert(dueNanos - System.nanoTime(), TimeUnit.NANOSECONDS);
    }

    @Override
    public int compareTo(Delayed other) {
      return Long.compare(dueNanos, ((ParkedWakeUp) other).dueNanos);
    }
  }

  private final JabetServices services;
  private final Duration idleInterval;
  private final Duration notificationRecheck;
  private final Duration unloadAfter;
  private final Duration eventExpiry;
  private final Persistence persistence;
  private final Duration runRetention;
  private final Duration taskRetention;
  private final Duration leaseDuration;
  private final RuntimeMetrics metrics;
  private final Thread clusterMetricsThread;
  private final Duration podTimeout;
  private final Thread heartbeatThread;
  /** Serializes heartbeats (a stale tree set must not overwrite a newer one) and the removal on close. */
  private final Object heartbeatLock = new Object();
  /** Orphaned work as of the last cluster refresh, for {@link #health()}. */
  private volatile Map<TreeRef, Long> orphanedRuns = Map.of();
  private volatile Map<TreeRef, Long> orphanedTasks = Map.of();
  /** Registered trees by name and version. */
  private final ConcurrentMap<String, ConcurrentNavigableMap<Integer, Registration<?>>> registry =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<RunId, Run<?>> runs = new ConcurrentHashMap<>();
  /** Without persistence: finished runs, so that {@link #awaitResult} still finds them. */
  private final ConcurrentMap<RunId, LocalOutcome> finishedRuns = new ConcurrentHashMap<>();
  /** Runs this runtime parked (unloaded) and loads again first, with their wake-up time. */
  private final ConcurrentMap<RunId, Instant> parkedRuns = new ConcurrentHashMap<>();
  private final DelayQueue<ParkedWakeUp> parkedWakeUps = new DelayQueue<>();
  private final TaskCompletionListener completionListener = (runId, taskId) -> {
    Run<?> run = runs.get(runId);
    if (run != null) {
      run.wakeUp(WAKE_TASK);
    } else {
      wakeParked(runId, WAKE_TASK);
    }
  };
  private final TaskWorkResolver workResolver = new TaskWorkResolver() {
    @Override
    public Set<TreeRef> trees() {
      return registeredTrees();
    }

    @Override
    public Optional<Function<Object, ?>> resolve(TreeRef tree, NodeId nodeId) {
      return resolveWork(tree, nodeId);
    }

    @Override
    public Optional<NodeMetadata> metadata(TreeRef tree, NodeId nodeId) {
      return registration(tree).map(registration -> registration.nodes().get(nodeId))
          .map(JabetNode::getMetadata);
    }
  };
  private final RunEventListener eventListener = new RunEventListener() {
    @Override
    public void eventAppended(RunId runId) {
      Run<?> run = runs.get(runId);
      if (run != null) {
        run.eventsArrived();
      } else {
        wakeParked(runId, WAKE_EVENT);
      }
    }

    @Override
    public void runFinished(RunId runId) {
      parkedRuns.remove(runId); // e.g. loaded and finished by another runtime
      if (resultWaiters.containsKey(runId)) {
        completeIfFinished(runId);
      }
    }

    @Override
    public void leaseReleased(RunId runId) {
      if (recoveryThread != null && !closed && !runs.containsKey(runId)) {
        // off the notification thread; another pod may win the race, then tryAcquire fails
        Thread.ofVirtual().name("jabet-takeover-" + runId).start(() -> recoverReleased(runId));
      }
    }
  };
  private volatile boolean closed;
  private final ConcurrentMap<RunId, Set<CompletableFuture<FinishedRun<?>>>> resultWaiters =
      new ConcurrentHashMap<>();
  private final Thread recoveryThread;
  private final Thread parkedWakeUpThread;
  /** Without persistence: the semaphore slots of this runtime's runs; null with persistence. */
  private final InMemoryPermits localPermits;
  /** The permit handle every loaded run gets ({@link TreeState#usePermits}). */
  private final Permits permits;

  /** In-memory runtime without persistence. */
  public JabetRuntime(JabetServices services) {
    this(builder(services));
  }

  /** In-memory runtime without persistence; {@code idleInterval} as in {@link Builder#idleInterval}. */
  public JabetRuntime(JabetServices services, Duration idleInterval) {
    this(builder(services).idleInterval(idleInterval));
  }

  private JabetRuntime(Builder builder) {
    if (builder.unloadAfter != null && builder.store == null) {
      throw new JabetException("unloadAfter needs persistence: unloaded runs are kept in the store");
    }
    this.services = builder.services;
    this.idleInterval = builder.idleInterval;
    this.notificationRecheck = builder.notificationRecheck;
    this.unloadAfter = builder.store == null || builder.keepRunsLoaded ? null
        : builder.unloadAfter != null ? builder.unloadAfter
        : builder.leaseDuration.multipliedBy(DEFAULT_UNLOAD_AFTER_LEASES);
    this.eventExpiry = builder.eventExpiry;
    this.persistence = builder.store == null ? null
        : new Persistence(builder.store, builder.codec, builder.owner, builder.leaseDuration);
    this.runRetention = builder.runRetention;
    this.taskRetention = builder.taskRetention;
    this.leaseDuration = builder.leaseDuration;
    this.podTimeout = builder.podTimeout != null ? builder.podTimeout
        : builder.leaseDuration.multipliedBy(DEFAULT_POD_TIMEOUT_LEASES);
    this.metrics = new RuntimeMetrics(services.meterRegistry());
    if (persistence == null) {
      this.localPermits = new InMemoryPermits(services.clock());
      this.permits = localPermits.handle(this::permitGranted);
    } else {
      this.localPermits = null;
      RunStore store = persistence.store();
      this.permits = new Permits() {
        @Override
        public PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
          return store.acquirePermit(name, key, limit, runId, nodeId);
        }

        @Override
        public void release(String name, String key, RunId runId, NodeId nodeId) {
          store.releasePermit(name, key, runId, nodeId);
        }
      };
    }
    services.taskExecutor().addCompletionListener(completionListener);
    services.taskExecutor().attach(workResolver);
    if (persistence != null) {
      persistence.store().addEventListener(eventListener);
    }
    this.recoveryThread = persistence == null || !builder.recoverAutomatically ? null
        : Thread.ofVirtual().name("jabet-recovery-" + builder.owner).start(this::recoveryLoop);
    this.parkedWakeUpThread = unloadAfter == null ? null
        : Thread.ofVirtual().name("jabet-parked-" + builder.owner).start(this::parkedWakeUpLoop);
    this.clusterMetricsThread = builder.clusterMetricsInterval == null ? null
        : Thread.ofVirtual().name("jabet-cluster-metrics-" + builder.owner)
            .start(() -> clusterMetricsLoop(builder.clusterMetricsInterval));
    // also without automatic recovery, so that such a pod isn't taken for gone
    this.heartbeatThread = persistence == null ? null
        : Thread.ofVirtual().name("jabet-heartbeat-" + builder.owner).start(this::heartbeatLoop);
  }

  public static Builder builder(JabetServices services) {
    return new Builder(services);
  }

  /** Registers a tree as version 1 of {@code name}, see {@link #register(String, int, JabetNode, Class)}. */
  public <BB> JabetRuntime register(String name, JabetNode<BB, ?> tree, Class<BB> blackboardType) {
    return register(name, 1, tree, blackboardType);
  }

  /**
   * Registers a version of a tree. Runtimes on all pods must register the same trees under the same
   * names and versions, so that runs and tasks can move between them. A run stays on the version it
   * started with: it is only resumed, and its tasks only run, on runtimes that have registered that
   * version with the same {@link JabetTrees#fingerprint fingerprint}.
   *
   * <p>To change a tree while runs are in progress, register the changed tree as a new version and
   * keep the old one registered until {@link #countActiveRuns()} shows no runs of it anymore. New
   * runs start with the latest version. With persistence, the codec checks the blackboard type first
   * ({@link JabetCodec#checkBlackboardType}).
   *
   * @param version at least 1
   */
  public <BB> JabetRuntime register(String name, int version, JabetNode<BB, ?> tree,
      Class<BB> blackboardType) {
    if (persistence != null) {
      persistence.codec().checkBlackboardType(blackboardType);
    }
    Registration<BB> registration = new Registration<>(
        new TreeRef(name, version, JabetTrees.fingerprint(tree)), tree, blackboardType, indexNodes(tree));
    if (registry.computeIfAbsent(name, key -> new ConcurrentSkipListMap<>())
        .putIfAbsent(version, registration) != null) {
      throw new JabetException("version " + version + " of tree " + name + " is already registered");
    }
    metrics.treeRegistered(registration.ref());
    if (persistence != null) {
      try {
        heartbeat(); // other pods see the new tree right away
      } catch (RuntimeException e) {
        metrics.storeError("heartbeat"); // the heartbeat loop sends it again
      }
    }
    return this;
  }

  /** Name, version and fingerprint of every registered tree version. */
  public Set<TreeRef> registeredTrees() {
    Set<TreeRef> trees = new HashSet<>();
    registry.values().forEach(versions -> versions.values().forEach(registration -> trees.add(registration.ref())));
    return trees;
  }

  /**
   * Number of active runs per tree version, to see when an old version can be removed. With
   * persistence it counts the runs of all pods (from the store), including runs of trees that no pod
   * has registered anymore; without, the runs of this runtime.
   */
  public Map<TreeRef, Long> countActiveRuns() {
    if (persistence != null) {
      return persistence.store().countActiveRuns();
    }
    return runs.values().stream()
        .collect(Collectors.groupingBy(run -> run.treeState.tree(), Collectors.counting()));
  }

  /**
   * Holders and waiters of every key of the semaphore {@code name} ({@code Permit.name()}): with
   * persistence of all pods (from the store), without of this runtime.
   */
  public List<PermitStatus> permitStatus(String name) {
    return persistence != null ? persistence.store().permitStatus(name) : localPermits.status(name);
  }

  /** Without persistence: a release handed a slot to a run of this runtime. */
  private void permitGranted(RunId runId) {
    Run<?> run = runs.get(runId);
    if (run != null) {
      run.wakeUp(WAKE_PERMIT);
    }
  }

  /** Starts a new run of the latest version of the tree registered under {@code treeName}. */
  public <BB> JabetRun<BB> start(String treeName, BB blackboard) {
    Registration<BB> registration = latest(treeName);
    TreeState treeState = new TreeState(RunId.random(), registration.ref());
    treeState.startedAt(services.clock().instant());
    long version = 0;
    if (persistence != null) {
      persistence.store().create(
          new StoredRun(treeState.runId(), registration.ref(), persistence.codec().encodeState(treeState),
              persistence.codec().encodeBlackboard(blackboard), version, RunStatus.ACTIVE),
          persistence.owner(), persistence.leaseDuration());
    }
    metrics.runStarted(registration.ref());
    launch(new Run<>(registration, blackboard, treeState, version));
    return new JabetRun<>(this, treeState.runId());
  }

  /**
   * A handle for any run id, e.g. one rebuilt from a REST request on another pod. It doesn't check
   * that the run exists: {@link JabetRun#signal} and {@link JabetRun#cancel} return false and
   * {@link JabetRun#awaitResult} fails for unknown runs.
   */
  public <BB> JabetRun<BB> run(RunId runId) {
    return new JabetRun<>(this, runId);
  }

  /**
   * Whether the run is loaded in this runtime right now (ticking or waiting on this pod), e.g. to
   * see in tests or diagnostics which pod owns a run. Use the run's {@link JabetRun handle} to
   * interact with it, which works wherever it is loaded.
   */
  public boolean isLoaded(RunId runId) {
    return runs.containsKey(runId);
  }

  /**
   * Cancels whatever is running in the run's tree and ends it as {@code CANCELLED}. With
   * persistence this works on any pod, also for unloaded runs and runs owned by another pod: the
   * request is stored with the run like an event (it never reaches the tree's inbox), wakes or
   * reloads the run on its owner and is consumed by the {@code CANCELLED} save. The run ends
   * asynchronously; use {@link #awaitResult} to wait for it.
   *
   * @return false if the run is unknown or has finished
   */
  public boolean cancel(RunId runId) {
    if (persistence != null) {
      return persistence.store().appendEvent(runId, CANCEL_REQUEST);
    }
    Run<?> run = runs.get(runId);
    if (run == null) {
      return false;
    }
    run.cancel();
    return true;
  }

  /**
   * Delivers an event to a run, e.g. a human's answer or a new chat message; {@code awaitEvent} nodes
   * consume it. With persistence the event is stored with the run, so this works on any pod, also
   * while the run moves between pods. Events must be encodable by the codec.
   *
   * @return false if the run is unknown or has finished
   */
  public boolean signal(RunId runId, Object event) {
    boolean accepted;
    if (persistence != null) {
      accepted = persistence.store().appendEvent(runId, persistence.codec().encodeValue(event));
    } else {
      Run<?> run = runs.get(runId);
      accepted = run != null;
      if (accepted) {
        run.deliver(event);
      }
    }
    metrics.signalled(event, accepted);
    return accepted;
  }

  /**
   * Waits for a run to finish, on any pod: with persistence, the run's status is read from the store
   * when the owner saves it as finished (the store notifies all pods; a poll every
   * {@link Builder#notificationRecheck notification recheck interval} is the fallback), and the blackboard is decoded with the registered tree's type. Without persistence,
   * only runs of this runtime are known: active ones and those that finished less than the
   * {@link Builder#runRetention run retention} ago (all, if none is set, until the runtime closes).
   *
   * @return completes with the outcome; fails if the run is unknown, its tree isn't registered here,
   *     or the runtime is or gets closed
   * @see JabetRun#awaitResult()
   */
  @SuppressWarnings("unchecked")
  public <BB> CompletableFuture<FinishedRun<BB>> awaitResult(RunId runId) {
    if (closed) {
      return CompletableFuture.failedFuture(new JabetException("runtime closed"));
    }
    if (persistence == null) {
      Run<BB> run = (Run<BB>) runs.get(runId);
      if (run != null) {
        return run.outcome;
      }
      // a run is put here before it leaves runs, so a run that just finished is found here
      LocalOutcome finished = finishedRuns.get(runId);
      if (finished == null) {
        return CompletableFuture.failedFuture(new JabetException("run " + runId + " is unknown here"));
      }
      return finished.outcome().thenApply(outcome -> (FinishedRun<BB>) outcome);
    }
    CompletableFuture<FinishedRun<?>> future = new CompletableFuture<>();
    resultWaiters.compute(runId, (id, waiters) -> { // atomic with the removal when completing
      Set<CompletableFuture<FinishedRun<?>>> set = waiters != null ? waiters : ConcurrentHashMap.newKeySet();
      set.add(future);
      return set;
    });
    completeIfFinished(runId); // it may have finished already
    if (closed) { // close() ran meanwhile and may have swept the waiters before this one was added
      failWaiters(runId, new JabetException("runtime closed"));
    }
    if (!future.isDone()) {
      Thread.ofVirtual().name("jabet-await-" + runId).start(() -> pollResult(runId, future));
    }
    return future.thenApply(finished -> (FinishedRun<BB>) finished);
  }

  private void pollResult(RunId runId, CompletableFuture<FinishedRun<?>> future) {
    while (!future.isDone() && !closed) {
      try {
        Thread.sleep(notificationRecheck); // only for lost notifications
        completeIfFinished(runId);
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        // store temporarily unavailable: try again
      }
    }
    if (!future.isDone()) { // closed: no exit path may leave the future pending
      resultWaiters.computeIfPresent(runId, (id, waiters) -> {
        waiters.remove(future);
        return waiters.isEmpty() ? null : waiters;
      });
      future.completeExceptionally(new JabetException("runtime closed"));
    }
  }

  /** Removes the waiters of the run and fails them. */
  private void failWaiters(RunId runId, Throwable error) {
    Set<CompletableFuture<FinishedRun<?>>> waiters = resultWaiters.remove(runId);
    if (waiters != null) {
      waiters.forEach(waiter -> waiter.completeExceptionally(error));
    }
  }

  /** Completes the waiters of the run if the store has it as finished. */
  private void completeIfFinished(RunId runId) {
    if (!resultWaiters.containsKey(runId)) {
      return;
    }
    Optional<StoredRun> stored;
    FinishedRun<?> finished;
    try {
      stored = persistence.store().load(runId);
      if (stored.isPresent() && stored.get().status() == RunStatus.ACTIVE) {
        return;
      }
      if (stored.isEmpty()) {
        throw new JabetException("run " + runId + " is unknown");
      }
      // decode with the run's tree version, or the latest if this pod doesn't have it (any pod may await)
      Registration<?> registration = registration(stored.get().tree())
          .orElseGet(() -> latest(stored.get().tree().name()));
      RunStatus status = stored.get().status();
      finished = new FinishedRun<>(runId, status,
          persistence.codec().decodeBlackboard(stored.get().blackboard(), registration.blackboardType()),
          status == RunStatus.FAILED
              ? failureOf(status, persistence.codec().decodeState(stored.get().state()))
              : Optional.empty());
    } catch (RuntimeException e) {
      failWaiters(runId, e);
      return;
    }
    Set<CompletableFuture<FinishedRun<?>>> waiters = resultWaiters.remove(runId);
    if (waiters != null) {
      waiters.forEach(waiter -> waiter.complete(finished));
    }
  }

  private static Optional<Failure> failureOf(RunStatus status, TreeState treeState) {
    return status == RunStatus.FAILED ? treeState.lastFailure() : Optional.empty();
  }

  /**
   * Checks the runtime: whether it is running, whether the store answers (a lookup of an unknown
   * run), and which runs are stuck in a tick for longer than the lease duration.
   */
  public RuntimeHealth health() {
    String storeError = null;
    if (persistence != null) {
      try {
        persistence.store().load(RunId.random());
      } catch (RuntimeException e) {
        storeError = e.getClass().getName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
      }
    }
    Instant stuckSince = services.clock().instant().minus(leaseDuration);
    int stuck = (int) runs.values().stream().filter(run -> run.tickingSince(stuckSince)).count();
    return new RuntimeHealth(!closed, storeError, runs.size(), stuck, registeredTrees(),
        orphanedRuns, orphanedTasks);
  }

  /**
   * Tells the store that this runtime is alive and which trees it has registered
   * ({@link RunStore#heartbeat}). Runs automatically with persistence, every third of the lease
   * duration and after each {@link #register}; public for tests and manual use. No-op without
   * persistence or once closed.
   */
  public void heartbeat() {
    if (persistence == null) {
      return;
    }
    synchronized (heartbeatLock) {
      if (!closed) {
        persistence.store().heartbeat(persistence.owner(), registeredTrees(), podTimeout);
      }
    }
  }

  /**
   * The runtimes (of all pods sharing the store) that sent a heartbeat within the
   * {@link Builder#podTimeout pod timeout}, with their registered trees; empty without persistence.
   */
  public List<LivePod> livePods() {
    return persistence == null ? List.of() : persistence.store().livePods(podTimeout);
  }

  /**
   * Takes over active runs of the registered trees whose lease is free or expired, e.g. because
   * their pod died. Runs automatically in the background when persistence is enabled; public for tests and manual use.
   *
   * @return the number of runs taken over
   */
  public int recoverRuns() {
    if (persistence == null) {
      return 0;
    }
    int recovered = 0;
    for (RunId runId : persistence.store().findTakeoverCandidates(registeredTrees(), RECOVERY_BATCH)) {
      if (!runs.containsKey(runId) && tryRecover(runId, "recovered", false)) {
        recovered++;
      }
    }
    return recovered;
  }

  /**
   * Loads parked runs of the registered trees again whose wake-up time has come, that have pending
   * events, or whose tasks have finished. It is the fallback for runs whose notification got lost or
   * whose parking runtime is gone; runs automatically together with {@link #recoverRuns}; public for
   * tests and manual use.
   *
   * @return the number of runs loaded
   */
  public int reloadParkedRuns() {
    if (persistence == null) {
      return 0;
    }
    List<ParkedRun> parked = persistence.store().findParkedRuns(registeredTrees(), RECOVERY_BATCH);
    Set<TaskId> waiting = parked.stream()
        .filter(run -> !run.due())
        .flatMap(run -> run.waitingTasks().stream())
        .collect(Collectors.toSet());
    Set<TaskId> finished = waiting.isEmpty() ? Set.of() : services.taskExecutor().finishedTasks(waiting);
    int reloaded = 0;
    for (ParkedRun run : parked) {
      boolean wake = run.due() || run.waitingTasks().stream().anyMatch(finished::contains);
      if (wake && !runs.containsKey(run.runId())) {
        parkedRuns.remove(run.runId());
        if (tryRecover(run.runId(), WAKE_SWEEP, true)) {
          reloaded++;
        }
      }
    }
    return reloaded;
  }

  /**
   * Deletes runs that finished at least the {@link Builder#runRetention run retention} ago together
   * with all their tasks, and finished tasks older than the {@link Builder#taskRetention task
   * retention} (each a no-op if not set). With persistence it runs automatically about once a
   * minute together with the recovery, without persistence whenever a run starts; public for tests
   * and manual use.
   *
   * @return the number of deleted runs
   */
  public int purgeFinished() {
    if (persistence == null) {
      if (runRetention == null) {
        return 0;
      }
      Instant cutoff = services.clock().instant().minus(runRetention);
      int before = finishedRuns.size();
      finishedRuns.values().removeIf(finished -> !finished.finishedAt().isAfter(cutoff));
      return Math.max(0, before - finishedRuns.size());
    }
    if (taskRetention != null) {
      metrics.purged("tasks", services.taskExecutor().deleteFinishedTasks(taskRetention));
    }
    if (runRetention == null) {
      return 0;
    }
    // runs first, then their tasks: the other way round, a failure in between would leave a run
    // without its history; tasks orphaned that way are only removed by a task retention
    List<RunId> purged = persistence.store().deleteFinishedRuns(runRetention);
    metrics.purged("runs", purged.size());
    if (!purged.isEmpty()) {
      metrics.purged("tasks", services.taskExecutor().deleteTasksOfRuns(purged));
    }
    return purged.size();
  }

  /**
   * Stops all local runs. With persistence they are saved and their leases released, so another
   * runtime takes them over (graceful pod shutdown). Without persistence they are cancelled.
   * Waits up to 10 seconds for the runs to stop.
   */
  @Override
  public void close() {
    closed = true;
    if (recoveryThread != null) {
      recoveryThread.interrupt();
    }
    if (parkedWakeUpThread != null) {
      parkedWakeUpThread.interrupt();
    }
    parkedRuns.clear(); // they are in the store; other runtimes pick them up
    if (clusterMetricsThread != null) {
      clusterMetricsThread.interrupt();
    }
    if (heartbeatThread != null) {
      heartbeatThread.interrupt();
    }
    runs.values().forEach(run -> {
      if (persistence != null) {
        run.handOver();
      } else {
        run.cancel();
      }
    });
    CompletableFuture<?>[] stopped = runs.values().stream()
        .map(run -> run.result.handle((result, error) -> null))
        .toArray(CompletableFuture[]::new);
    try {
      CompletableFuture.allOf(stopped).get(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      // best effort; leases expire anyway
    }
    resultWaiters.keySet().forEach(runId -> failWaiters(runId, new JabetException("runtime closed")));
    finishedRuns.clear();
    services.taskExecutor().detach(workResolver);
    services.taskExecutor().removeCompletionListener(completionListener);
    if (persistence != null) {
      persistence.store().removeEventListener(eventListener);
      synchronized (heartbeatLock) { // no heartbeat after this: closed is set
        try {
          persistence.store().removePod(persistence.owner());
        } catch (RuntimeException e) {
          metrics.storeError("heartbeat"); // the entry expires after the pod timeout
        }
      }
    }
    metrics.close();
  }

  private <BB> void launch(Run<BB> run) {
    if (persistence == null) {
      purgeFinished();
    }
    if (runs.putIfAbsent(run.id(), run) != null) {
      throw new JabetException("run " + run.id() + " is already running");
    }
    metrics.runLaunched(run.treeState.tree());
    Thread.ofVirtual().name("jabet-run-" + run.id()).start(run::loop);
  }

  private void recoverReleased(RunId runId) {
    try {
      if (!closed && !runs.containsKey(runId)) {
        tryRecover(runId, "released", false);
      }
    } catch (RuntimeException e) {
      metrics.storeError("takeover"); // the recovery poll will try again
    }
  }

  /** Loads a parked run that this runtime parked, if no other runtime loaded it meanwhile. */
  private void wakeParked(RunId runId, String reason) {
    if (parkedRuns.remove(runId) != null) {
      startReload(runId, reason);
    }
  }

  private void startReload(RunId runId, String reason) {
    if (closed) {
      return;
    }
    Thread.ofVirtual().name("jabet-reload-" + runId).start(() -> {
      try {
        if (!closed && !runs.containsKey(runId)) {
          tryRecover(runId, reason, true);
        }
      } catch (RuntimeException e) {
        metrics.storeError("reload"); // the next sweep finds it again
      }
    });
  }

  private void parkedWakeUpLoop() {
    while (!Thread.currentThread().isInterrupted()) {
      try {
        ParkedWakeUp due = parkedWakeUps.take();
        if (parkedRuns.remove(due.runId(), due.wakeAt())) {
          startReload(due.runId(), WAKE_DEADLINE);
        }
      } catch (InterruptedException e) {
        return;
      }
    }
  }

  /**
   * Acquires and loads a run.
   *
   * @param parked whether the run is parked (loaded again) rather than taken over from another runtime
   */
  private boolean tryRecover(RunId runId, String reason, boolean parked) {
    Optional<StoredRun> candidate = persistence.store().load(runId);
    Optional<Registration<?>> registration = candidate.flatMap(run -> registration(run.tree()));
    if (registration.isEmpty()) {
      return false; // e.g. a tree only other pods know, or one whose structure changed since
    }
    if (!persistence.store().tryAcquire(runId, persistence.owner(), persistence.leaseDuration())) {
      return false;
    }
    StoredRun stored = persistence.store().load(runId).orElseThrow(); // reload after acquiring
    resume(registration.get(), stored, !parked);
    if (parked) {
      metrics.reloaded(stored.tree(), reason);
    } else {
      metrics.takeover(stored.tree(), reason);
    }
    return true;
  }

  /**
   * @param cancelOrphans whether the owner may have submitted tasks after its last save; not the case
   *     for parked runs, which were saved right before parking
   */
  private <BB> void resume(Registration<BB> registration, StoredRun stored, boolean cancelOrphans) {
    Timer.Sample decoding = metrics.startTimer();
    TreeState treeState = persistence.codec().decodeState(stored.state());
    BB blackboard = persistence.codec().decodeBlackboard(stored.blackboard(), registration.blackboardType());
    metrics.codec(stored.tree(), decoding, "decode");
    if (cancelOrphans) {
      cancelOrphanedTasks(stored.runId(), pendingTasks(registration.nodes(), treeState));
    }
    launch(new Run<>(registration, blackboard, treeState, stored.version()));
  }

  /** A tick lost before its save may have submitted tasks that no node of the saved state waits for. */
  private void cancelOrphanedTasks(RunId runId, Set<TaskId> keep) {
    try {
      services.taskExecutor().cancelOrphanedTasks(runId, keep);
    } catch (RuntimeException e) {
      // best effort: orphans only cost work, their results are never read
    }
  }

  /** The tasks that nodes of the state wait for. */
  private static Set<TaskId> pendingTasks(Map<NodeId, ? extends JabetNode<?, ?>> nodes, TreeState treeState) {
    Set<TaskId> tasks = new HashSet<>();
    nodes.values().forEach(node -> {
      if (node instanceof TaskNode taskNode) {
        taskNode.pendingTask(treeState).ifPresent(tasks::add);
      }
    });
    return tasks;
  }

  private void recoveryLoop() {
    Duration interval = persistence.leaseDuration().dividedBy(2);
    Instant nextPurge = services.clock().instant();
    while (!Thread.currentThread().isInterrupted()) {
      try {
        Thread.sleep(interval);
        recoverRuns();
        reloadParkedRuns();
        Instant now = services.clock().instant();
        if (!now.isBefore(nextPurge)) {
          nextPurge = now.plus(PURGE_INTERVAL);
          purgeFinished();
        }
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        metrics.storeError("recovery"); // store temporarily unavailable: try again next round
      }
    }
  }

  private void heartbeatLoop() {
    Duration interval = persistence.leaseDuration().dividedBy(3);
    while (!Thread.currentThread().isInterrupted()) {
      try {
        heartbeat();
        Thread.sleep(interval);
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        metrics.storeError("heartbeat"); // try again at the next interval
        try {
          Thread.sleep(interval);
        } catch (InterruptedException interrupted) {
          return;
        }
      }
    }
  }

  /** Polls the store (and executor) for the cluster gauges, see {@link Builder#clusterMetrics}. */
  private void clusterMetricsLoop(Duration interval) {
    while (!Thread.currentThread().isInterrupted()) {
      try {
        refreshClusterMetrics();
        Thread.sleep(interval);
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        metrics.storeError("cluster-metrics");
        try {
          Thread.sleep(interval);
        } catch (InterruptedException interrupted) {
          return;
        }
      }
    }
  }

  /**
   * Updates the cluster gauges once; runs in the background with {@link Builder#clusterMetrics}.
   * Registered trees without runs or tasks report 0.
   *
   * <p>With persistence it also finds <em>orphaned</em> work: active runs and pending tasks of tree
   * versions that no live pod ({@link #livePods}) has registered, so that no pod will ever process
   * them. They are reported as gauges and in {@link #health()}.
   */
  public void refreshClusterMetrics() {
    Map<TreeRef, Long> active = new HashMap<>(countActiveRuns());
    Map<TreeRef, Long> unowned = new HashMap<>(
        persistence == null ? Map.of() : persistence.store().countUnownedRuns());
    Map<TreeRef, TaskQueueStats> tasks = new HashMap<>(services.taskExecutor().queueStats());
    Map<TreeRef, Long> runOrphans = new HashMap<>();
    Map<TreeRef, Long> taskOrphans = new HashMap<>();
    if (persistence != null) {
      Set<TreeRef> live = registeredTrees(); // this pod is alive, whether its heartbeat got through or not
      livePods().forEach(pod -> live.addAll(pod.trees()));
      active.forEach((tree, count) -> {
        if (count > 0 && !live.contains(tree)) {
          runOrphans.put(tree, count);
        }
      });
      tasks.forEach((tree, stats) -> {
        if (stats.pending() > 0 && !live.contains(tree)) {
          taskOrphans.put(tree, stats.pending());
        }
      });
    }
    registeredTrees().forEach(tree -> {
      active.putIfAbsent(tree, 0L);
      unowned.putIfAbsent(tree, 0L);
      tasks.putIfAbsent(tree, new TaskQueueStats(0, 0, Duration.ZERO));
    });
    metrics.clusterPermits(persistence != null ? persistence.store().countPermits() : localPermits.counts());
    metrics.clusterRuns(active, unowned);
    metrics.clusterTasks(tasks);
    metrics.clusterOrphans(runOrphans, taskOrphans);
    orphanedRuns = Map.copyOf(runOrphans);
    orphanedTasks = Map.copyOf(taskOrphans);
  }

  @SuppressWarnings("unchecked")
  private <BB> Registration<BB> latest(String treeName) {
    ConcurrentNavigableMap<Integer, Registration<?>> versions = registry.get(treeName);
    if (versions == null || versions.isEmpty()) {
      throw new JabetException("no tree registered under " + treeName);
    }
    return (Registration<BB>) versions.lastEntry().getValue();
  }

  /** The registration of exactly this tree: same name, version and fingerprint. */
  private Optional<Registration<?>> registration(TreeRef tree) {
    ConcurrentNavigableMap<Integer, Registration<?>> versions = tree == null ? null : registry.get(tree.name());
    Registration<?> registration = versions == null ? null : versions.get(tree.version());
    return registration != null && registration.ref().equals(tree)
        ? Optional.of(registration) : Optional.empty();
  }

  private Optional<Function<Object, ?>> resolveWork(TreeRef tree, NodeId nodeId) {
    return registration(tree).flatMap(registration ->
        registration.nodes().get(nodeId) instanceof TaskNode taskNode
            ? Optional.of(taskNode::execute) : Optional.empty());
  }

  private static <BB> Map<NodeId, JabetNode<BB, ?>> indexNodes(JabetNode<BB, ?> tree) {
    Map<NodeId, JabetNode<BB, ?>> nodes = new HashMap<>();
    Deque<JabetNode<BB, ?>> open = new ArrayDeque<>();
    open.push(tree);
    while (!open.isEmpty()) {
      JabetNode<BB, ?> node = open.pop();
      nodes.put(node.getNodeId(), node);
      node.getChildren().forEach(open::push);
    }
    return Map.copyOf(nodes);
  }

  public static final class Builder {

    private final JabetServices services;
    private Duration idleInterval = DEFAULT_IDLE_INTERVAL;
    private Duration notificationRecheck = DEFAULT_NOTIFICATION_RECHECK;
    private Duration unloadAfter;
    private boolean keepRunsLoaded;
    private RunStore store;
    private JabetCodec codec;
    private String owner = "jabet-" + UUID.randomUUID();
    private Duration leaseDuration = DEFAULT_LEASE_DURATION;
    private boolean recoverAutomatically = true;
    private Duration runRetention;
    private Duration taskRetention;
    private Duration eventExpiry;
    private Duration clusterMetricsInterval;
    private Duration podTimeout;

    private Builder(JabetServices services) {
      this.services = services;
    }

    /** Longest time a running tree sleeps without any event (default 1 second). */
    public Builder idleInterval(Duration idleInterval) {
      this.idleInterval = idleInterval;
      return this;
    }

    /**
     * How often an idle run rechecks the store for events whose notification got lost (default 30
     * seconds), also the poll interval of {@link JabetRuntime#awaitResult} on other pods. Lost
     * notifications are rare (e.g. while the store's notification connection reconnects), so this
     * only bounds how long such an event waits.
     */
    public Builder notificationRecheck(Duration notificationRecheck) {
      requirePositive("notification recheck", notificationRecheck);
      this.notificationRecheck = notificationRecheck;
      return this;
    }

    /**
     * Unloads runs that only wait (with persistence by default after 3 lease durations, 90 seconds
     * with the default lease; see {@link #keepRunsLoaded} to turn it off). A run is unloaded once it got
     * no wake-up (task, event, deadline, ...) for {@code unloadAfter}, unless a leaf polls (an action
     * returned RUNNING) or its next deadline is less than {@code unloadAfter} away. Unloading saves
     * the run and parks it in the store with its deadline and the tasks it waits for, without lease,
     * thread or memory ({@link JabetRun} handles keep working). This runtime loads it again on
     * a notification (task finished, event signalled) or at its deadline; every runtime's recovery
     * loop loads parked runs that are due, as a fallback (e.g. if this runtime is gone). Conditions
     * are only re-evaluated when the run wakes up, not periodically.
     */
    public Builder unloadAfter(Duration unloadAfter) {
      requirePositive("unloadAfter", unloadAfter);
      this.unloadAfter = unloadAfter;
      this.keepRunsLoaded = false;
      return this;
    }

    /** Never unloads runs: they stay loaded on their owner until they finish or move to another runtime. */
    public Builder keepRunsLoaded() {
      this.keepRunsLoaded = true;
      this.unloadAfter = null;
      return this;
    }

    private static void requirePositive(String name, Duration duration) {
      if (duration.isNegative() || duration.isZero()) {
        throw new IllegalArgumentException(name + " must be positive, was " + duration);
      }
    }

    /** Saves runs to {@code store} after every tick, encoded with {@code codec}. */
    public Builder persistence(RunStore store, JabetCodec codec) {
      this.store = store;
      this.codec = codec;
      return this;
    }

    /** Identifies this runtime as lease owner, e.g. the pod name (default: random). */
    public Builder owner(String owner) {
      this.owner = owner;
      return this;
    }

    /** How long a lease lasts without renewal (default 30 seconds). */
    public Builder leaseDuration(Duration leaseDuration) {
      this.leaseDuration = leaseDuration;
      return this;
    }

    /**
     * How long after its last heartbeat a runtime still counts as live (default 3 lease durations).
     * Runtimes send a heartbeat with their registered trees every third of the lease duration;
     * active runs and pending tasks of trees that no live runtime has registered count as orphaned
     * (see {@link JabetRuntime#refreshClusterMetrics}). Only applies with persistence.
     */
    public Builder podTimeout(Duration podTimeout) {
      requirePositive("podTimeout", podTimeout);
      this.podTimeout = podTimeout;
      return this;
    }

    /** Whether to look for runs to take over every half lease duration (default true). */
    public Builder recoverAutomatically(boolean recoverAutomatically) {
      this.recoverAutomatically = recoverAutomatically;
      return this;
    }

    /**
     * Shorthand for {@link #runRetention} and {@link #taskRetention} with the same duration. Keep it
     * well above the longest time a pod may be down (see {@link #taskRetention}).
     */
    public Builder retention(Duration retention) {
      return runRetention(retention).taskRetention(retention);
    }

    /**
     * Deletes finished runs (with leftover events) and all their tasks once the run finished at least
     * {@code runRetention} ago; by default they are kept forever. This is the history window (run
     * list, final state, failures, the LLM and tool calls of the run), a product or compliance
     * decision; a finished run needs none of its tasks anymore. Without persistence, it is how long
     * the outcomes of finished runs stay available to {@link JabetRuntime#awaitResult} (by default
     * until the runtime closes). Every pod may purge, deleting is idempotent.
     */
    public Builder runRetention(Duration runRetention) {
      this.runRetention = requireNotNegative("runRetention", runRetention);
      return this;
    }

    /**
     * Deletes finished tasks once they finished at least {@code taskRetention} ago, whether their run
     * is still active or not, to bound the task table of long-running runs; by default they are only
     * deleted with their run ({@link #runRetention}). Keep it well above the longest time a pod may be
     * down: a task result that the run's owner hasn't read yet is deleted as well, and the run then
     * sees a lost task. Only applies with persistence.
     */
    public Builder taskRetention(Duration taskRetention) {
      this.taskRetention = requireNotNegative("taskRetention", taskRetention);
      return this;
    }

    private static Duration requireNotNegative(String name, Duration duration) {
      if (duration.isNegative()) {
        throw new IllegalArgumentException(name + " must not be negative, was " + duration);
      }
      return duration;
    }

    /**
     * Drops events that waited longer than {@code eventExpiry} in a run's inbox without being
     * consumed, e.g. a late answer nobody waits for anymore. The age counts from when the run's
     * owner received the event. By default events stay until the run ends.
     */
    public Builder eventExpiry(Duration eventExpiry) {
      if (eventExpiry.isNegative()) {
        throw new IllegalArgumentException("eventExpiry must not be negative, was " + eventExpiry);
      }
      this.eventExpiry = eventExpiry;
      return this;
    }

    /**
     * Reports cluster gauges (active and unowned runs of all pods, pending and running tasks, age of
     * the oldest pending task) by querying the store and the task executor every {@code interval}
     * and caching the values (off by default). Enable it on one pod or deployment: every pod that
     * enables it reports the same values, so aggregate them with {@code max}, not {@code sum}.
     */
    public Builder clusterMetrics(Duration interval) {
      if (interval.isNegative() || interval.isZero()) {
        throw new IllegalArgumentException("cluster metrics interval must be positive, was " + interval);
      }
      this.clusterMetricsInterval = interval;
      return this;
    }

    public JabetRuntime build() {
      return new JabetRuntime(this);
    }
  }

  /** A run loaded in this runtime, ticking on its own thread. */
  private final class Run<BB> {

    /** Mailbox entry; {@code change == null} is a plain wake-up. */
    private record Event<BB>(Consumer<BB> change, String reason) {}

    private final JabetNode<BB, ?> tree;
    private final Map<NodeId, JabetNode<BB, ?>> nodes;
    private final BB blackboard;
    private final TreeState treeState;
    private final CompletableFuture<TickResult> result = new CompletableFuture<>();
    /** Without persistence: the outcome, derived from {@link #result}. */
    private final CompletableFuture<FinishedRun<BB>> outcome;
    private final BlockingQueue<Event<BB>> mailbox = new LinkedBlockingQueue<>();
    private volatile boolean cancelRequested;
    private volatile boolean handOverRequested;
    private volatile boolean eventsPending = true; // check the store when (re)starting
    /** When the current tick started; null between ticks. */
    private volatile Instant tickStartedAt;

    // only touched by the run's thread
    private long version;
    private String savedState;
    private String savedBlackboard;
    private Instant leaseRenewedAt;
    /** When the store was last checked for pending events; null before the first check. */
    private Instant eventsCheckedAt;
    /** When the run last woke up for a reason other than its idle interval (for unloading). */
    private Instant lastActivityAt;
    private final Set<Long> unsavedEventIds = new HashSet<>();
    private Set<TaskId> savedTasks;
    /** Why the run woke up for the current tick, and why it lost its ownership (metrics). */
    private String wakeReason = WAKE_START;
    private String lostReason = "conflict";

    private Run(Registration<BB> registration, BB blackboard, TreeState treeState, long version) {
      this.tree = registration.tree();
      this.nodes = registration.nodes();
      this.blackboard = blackboard;
      this.treeState = treeState;
      this.version = version;
      this.leaseRenewedAt = services.clock().instant();
      this.lastActivityAt = leaseRenewedAt;
      this.savedTasks = pendingTasks(nodes, treeState);
      treeState.usePermits(permits);
      this.outcome = result.handle((tickResult, error) -> {
        if (error != null && !(error instanceof CancellationException)) {
          throw new CompletionException(error);
        }
        RunStatus status = error != null ? RunStatus.CANCELLED
            : tickResult == TickResult.SUCCESS ? RunStatus.SUCCEEDED : RunStatus.FAILED;
        return new FinishedRun<>(treeState.runId(), status, blackboard, failureOf(status, treeState));
      });
    }

    RunId id() {
      return treeState.runId();
    }

    void wakeUp(String reason) {
      mailbox.add(new Event<>(null, reason));
    }

    /** Local cancel: without persistence, and when the runtime closes without persistence. */
    void cancel() {
      cancelRequested = true;
      wakeUp("cancel");
    }

    void eventsArrived() {
      eventsPending = true;
      wakeUp(WAKE_EVENT);
    }

    /** Without persistence: puts the event into the inbox on the run's thread. */
    void deliver(Object event) {
      mailbox.add(new Event<>(blackboard -> {
        treeState.addEvent(event, services.clock().instant());
        metrics.eventReceived(treeState.tree(), event);
      }, WAKE_EVENT));
    }

    void handOver() {
      handOverRequested = true;
      wakeUp("handover");
    }

    private void loop() {
      try {
        while (true) {
          if (!cancelRequested && !handOverRequested) {
            fetchEvents(); // may contain a cancel request
          }
          if (cancelRequested) {
            tree.cancel(treeState);
            recordFailures();
            persist(RunStatus.CANCELLED);
            finished(RunStatus.CANCELLED);
            detach();
            result.cancel(false);
            return;
          }
          if (handOverRequested) {
            persist(RunStatus.ACTIVE);
            releaseQuietly();
            metrics.handover(treeState.tree());
            detach();
            result.completeExceptionally(new JabetException("run " + id() + " was handed over"));
            return;
          }
          if (eventExpiry != null) {
            Map<String, Integer> inbox = RuntimeMetrics.eventTypes(treeState);
            if (treeState.expireEvents(services.clock().instant().minus(eventExpiry)) > 0) {
              metrics.eventsRemoved(treeState.tree(), JabetMetrics.EVENTS_EXPIRED,
                  inbox, treeState);
            }
          }
          TickResult tickResult = tick();
          if (tickResult != TickResult.RUNNING) {
            RunStatus status = tickResult == TickResult.SUCCESS ? RunStatus.SUCCEEDED : RunStatus.FAILED;
            persist(status);
            finished(status);
            detach();
            result.complete(tickResult);
            return;
          }
          if (!persist(RunStatus.ACTIVE)) {
            metrics.tickUnchanged(treeState.tree(), wakeReason);
          }
          Instant wakeUpAt = treeState.takeWakeUpRequest();
          Instant unloadAt = unloadAt(wakeUpAt, treeState.takePollingRequest());
          if (unloadAt != null && !services.clock().instant().isBefore(unloadAt) && unload(wakeUpAt)) {
            return;
          }
          awaitNextTick(wakeUpAt, unloadAt);
        }
      } catch (RunConflictException e) {
        abandon(lostReason, e); // another runtime owns the run now
      } catch (InterruptedException e) {
        if (persistence != null) {
          // the saved state stays the truth: the run is taken over once its lease expires (no
          // release, that would be a store call on an interrupted thread)
          abandon("interrupted", new JabetException("run " + id() + " was interrupted"));
        } else {
          tree.cancel(treeState);
          recordFailures();
          finished(RunStatus.CANCELLED);
          detach();
          result.cancel(false);
        }
        Thread.currentThread().interrupt();
      } catch (RuntimeException e) {
        tree.cancel(treeState);
        treeState.recordFailure(Failure.of(null, e)); // so that waiters on other pods see why
        recordFailures();
        persistQuietly(RunStatus.FAILED);
        finished(RunStatus.FAILED);
        detach();
        result.completeExceptionally(e);
      }
    }

    /**
     * Stops the run locally without cancelling its tree, so that its saved state (and the tasks and
     * slots it holds) is left to the next owner. Only the tasks of the unsaved tick are cancelled:
     * the next owner doesn't know about them.
     */
    private void abandon(String reason, JabetException error) {
      Set<TaskId> unsaved = pendingTasks(nodes, treeState);
      unsaved.removeAll(savedTasks);
      unsaved.forEach(this::cancelQuietly);
      metrics.runLost(treeState.tree(), reason);
      detach();
      result.completeExceptionally(error);
    }

    /**
     * Unregisters the run before its result completes, so callers never find a finished run.
     * Without persistence, every detach ends the run: its outcome is kept for {@link #awaitResult}
     * (before leaving {@code runs}, so that it is always in one of the maps).
     */
    @SuppressWarnings("unchecked")
    private void detach() {
      metrics.runDetached(treeState.tree());
      if (persistence == null) {
        finishedRuns.put(id(), new LocalOutcome(
            (CompletableFuture<FinishedRun<?>>) (CompletableFuture<?>) outcome, services.clock().instant()));
        localPermits.releaseAll(id()).forEach(JabetRuntime.this::permitGranted); // the run ended
      }
      runs.remove(id(), this);
    }

    /** Whether the run is in a tick that started before {@code instant}. */
    boolean tickingSince(Instant instant) {
      Instant started = tickStartedAt;
      return started != null && started.isBefore(instant);
    }

    /** Ticks the tree once and records the tick, the failures and the consumed events. */
    private TickResult tick() {
      Map<String, Integer> inbox = RuntimeMetrics.eventTypes(treeState);
      Timer.Sample sample = metrics.startTimer();
      TickResult tickResult;
      tickStartedAt = services.clock().instant();
      try {
        tickResult = tree.onTick(blackboard, treeState);
      } catch (RuntimeException e) {
        metrics.tick(treeState.tree(), sample, "error");
        throw e;
      } finally {
        tickStartedAt = null;
      }
      metrics.tick(treeState.tree(), sample, tickResult);
      recordFailures();
      metrics.eventsRemoved(treeState.tree(), JabetMetrics.EVENTS_CONSUMED,
          inbox, treeState);
      return tickResult;
    }

    private void recordFailures() {
      metrics.failures(treeState.tree(), treeState.takeRecordedFailures(), failure -> {
        if (failure.nodeId() == null) {
          return "runtime";
        }
        JabetNode<BB, ?> node = nodes.get(failure.nodeId());
        return node == null ? JabetMetrics.NONE
            : JabetMetrics.orNone(node.getMetadata().kind());
      });
    }

    private void finished(RunStatus status) {
      metrics.runFinished(treeState, status, services.clock().instant());
    }

    /**
     * Moves events from the store into the inbox; they are deleted from the store on the next save.
     * A {@link #CANCEL_REQUEST} doesn't go into the inbox but cancels the run;
     * {@link RunStore#PERMIT_GRANTED} only wakes the run (its semaphore takes the slot when ticked).
     */
    private void fetchEvents() {
      if (persistence == null || !eventsPending) {
        return;
      }
      eventsPending = false; // set before reading, so events appended meanwhile trigger another fetch
      List<StoredEvent> pending;
      try {
        pending = persistence.store().pendingEvents(id());
        eventsCheckedAt = services.clock().instant();
      } catch (RuntimeException e) {
        eventsPending = true; // store unavailable: tick without them and try again next tick
        metrics.storeError("pending-events");
        return;
      }
      for (StoredEvent event : pending) {
        if (!unsavedEventIds.add(event.id())) {
          continue;
        }
        if (CANCEL_REQUEST.equals(event.event())) {
          cancelRequested = true; // consumed by the CANCELLED save
        } else if (RunStore.PERMIT_GRANTED.equals(event.event())) {
          // nothing to deliver: consumed by the next save
        } else {
          Object decoded = persistence.codec().decodeValue(event.event());
          treeState.addEvent(decoded, services.clock().instant());
          metrics.eventReceived(treeState.tree(), decoded);
        }
      }
    }

    /**
     * Saves state and blackboard if they changed, the run ended, or the lease needs renewal.
     *
     * @return false if neither state, blackboard nor inbox changed since the last save; true
     *     without persistence, where it can't be told
     */
    private boolean persist(RunStatus status) throws InterruptedException {
      if (persistence == null) {
        return true;
      }
      Timer.Sample encoding = metrics.startTimer();
      String state = persistence.codec().encodeState(treeState);
      String encodedBlackboard = persistence.codec().encodeBlackboard(blackboard);
      metrics.codec(treeState.tree(), encoding, "encode");
      Instant now = services.clock().instant();
      boolean renewalDue = !now.isBefore(leaseRenewedAt.plus(persistence.leaseDuration().dividedBy(3)));
      boolean changed = !unsavedEventIds.isEmpty()
          || !state.equals(savedState) || !encodedBlackboard.equals(savedBlackboard);
      if (status == RunStatus.ACTIVE && !renewalDue && !changed) {
        return false;
      }
      metrics.stateSize(treeState.tree(), state, encodedBlackboard);
      version = save(state, encodedBlackboard, status);
      if (!changed && status == RunStatus.ACTIVE) {
        metrics.leaseRenewed(treeState.tree());
      }
      unsavedEventIds.clear();
      savedTasks = pendingTasks(nodes, treeState);
      savedState = state;
      savedBlackboard = encodedBlackboard;
      leaseRenewedAt = now;
      return changed;
    }

    /**
     * Saves, retrying with a growing delay while the store is unavailable (e.g. a database
     * failover). Gives up once the lease would expire before the next try: then another pod may
     * take the run over, so the run stops like on a conflict and leaves its saved tasks running.
     */
    private long save(String state, String encodedBlackboard, RunStatus status)
        throws InterruptedException {
      Duration delay = FIRST_SAVE_RETRY;
      Duration maxDelay = persistence.leaseDuration().dividedBy(6);
      while (true) {
        Timer.Sample sample = metrics.startTimer();
        try {
          long saved = persistence.store().save(id(), version, persistence.owner(), state, encodedBlackboard,
              status, persistence.leaseDuration(), Set.copyOf(unsavedEventIds));
          metrics.save(treeState.tree(), sample, "success");
          return saved;
        } catch (RunConflictException e) {
          metrics.save(treeState.tree(), sample, "conflict");
          lostReason = "conflict";
          throw e;
        } catch (RuntimeException e) {
          metrics.save(treeState.tree(), sample, "error");
          Instant leaseEnd = leaseRenewedAt.plus(persistence.leaseDuration());
          if (!services.clock().instant().plus(delay).isBefore(leaseEnd)) {
            lostReason = "store-unavailable";
            throw new RunConflictException(
                "run " + id() + ": store unavailable until the lease expired", e);
          }
          Thread.sleep(delay);
          delay = min(delay.multipliedBy(2), maxDelay);
        }
      }
    }

    private void releaseQuietly() {
      try {
        persistence.store().release(id(), persistence.owner());
      } catch (RuntimeException ignored) {
        metrics.storeError("release"); // the lease expires anyway; another pod takes the run over then
      }
    }

    private void cancelQuietly(TaskId taskId) {
      try {
        services.taskExecutor().cancel(taskId);
      } catch (RuntimeException ignored) {
        // best effort
      }
    }

    private void persistQuietly(RunStatus status) {
      try {
        persist(status);
      } catch (RuntimeException ignored) {
        // already failing; the lease will expire
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }

    /**
     * When the run may be unloaded, or null if it must stay loaded: unloading is off, a leaf polls,
     * or its next deadline is too close to be worth it.
     */
    private Instant unloadAt(Instant wakeUpAt, boolean polling) {
      if (unloadAfter == null || polling || cancelRequested || handOverRequested) {
        return null;
      }
      if (wakeUpAt != null && wakeUpAt.isBefore(services.clock().instant().plus(unloadAfter))) {
        return null;
      }
      return lastActivityAt.plus(unloadAfter);
    }

    /**
     * Parks the saved run in the store and lets it go. Registers it in {@link #parkedRuns} before
     * parking and checks the mailbox after detaching: wake-ups before the detach land in the mailbox,
     * later ones find the parked run, so none is lost.
     *
     * @return false if the run stays loaded (something is about to wake it, or the store failed)
     */
    private boolean unload(Instant wakeUpAt) {
      if (!mailbox.isEmpty() || eventsPending) {
        return false;
      }
      parkedRuns.put(id(), wakeUpAt == null ? NO_WAKE_UP : wakeUpAt);
      boolean parked;
      try {
        parked = persistence.store().park(id(), persistence.owner(), wakeUpAt, savedTasks);
      } catch (RuntimeException e) {
        parkedRuns.remove(id());
        metrics.storeError("park"); // stay loaded and try again later
        return false;
      }
      if (!parked) {
        parkedRuns.remove(id());
        lostReason = "conflict";
        throw new RunConflictException("run " + id() + " was taken over before it could be unloaded");
      }
      if (wakeUpAt != null) {
        Duration delay = Duration.between(services.clock().instant(), wakeUpAt);
        parkedWakeUps.add(new ParkedWakeUp(id(), wakeUpAt, System.nanoTime() + delay.toNanos()));
      }
      metrics.unloaded(treeState.tree());
      detach();
      result.completeExceptionally(new JabetException("run " + id() + " was unloaded"));
      Event<BB> pending = mailbox.peek();
      if (pending != null || eventsPending) {
        wakeParked(id(), pending != null ? pending.reason() : WAKE_EVENT);
      }
      return true;
    }

    /** Sleeps until an event arrives or the wake-up time is reached, then applies all events. */
    private void awaitNextTick(Instant requestedWakeUp, Instant unloadAt) throws InterruptedException {
      Duration wait = idleInterval;
      if (persistence != null) {
        wait = min(wait, persistence.leaseDuration().dividedBy(3)); // keep renewing the lease
      }
      boolean deadline = false;
      if (requestedWakeUp != null) {
        Duration untilRequested = Duration.between(services.clock().instant(), requestedWakeUp);
        untilRequested = untilRequested.isNegative() ? Duration.ZERO : untilRequested;
        deadline = untilRequested.compareTo(wait) <= 0;
        wait = min(wait, untilRequested);
      }
      if (unloadAt != null) {
        Duration untilUnload = Duration.between(services.clock().instant(), unloadAt);
        if (untilUnload.compareTo(wait) < 0) {
          deadline = false;
          wait = untilUnload.isNegative() ? Duration.ZERO : untilUnload;
        }
      }
      Event<BB> event = mailbox.poll(wait.toNanos(), TimeUnit.NANOSECONDS);
      Instant now = services.clock().instant();
      if (event == null) {
        if (eventsCheckedAt == null || !now.isBefore(eventsCheckedAt.plus(notificationRecheck))) {
          eventsPending = true; // recheck the store from time to time in case a notification was lost
        }
        wakeReason = deadline ? WAKE_DEADLINE : WAKE_IDLE;
      } else {
        wakeReason = event.reason();
      }
      if (event != null || deadline) {
        lastActivityAt = now;
      }
      metrics.wakeUp(treeState.tree(), wakeReason);
      while (event != null) {
        apply(event);
        event = mailbox.poll();
      }
    }

    private static Duration min(Duration a, Duration b) {
      return a.compareTo(b) <= 0 ? a : b;
    }

    private void apply(Event<BB> event) {
      if (event.change() != null) {
        event.change().accept(blackboard);
      }
    }
  }
}
