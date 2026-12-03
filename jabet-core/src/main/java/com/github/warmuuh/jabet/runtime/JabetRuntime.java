package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TaskNode;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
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
 *   <li>{@link JabetRun#update} or {@link JabetRun#wakeUp} was called, or</li>
 *   <li>the idle interval passed, for leaves that poll by returning RUNNING.</li>
 * </ul>
 *
 * <p>Trees are registered under a name and must be built with the same {@link JabetServices} as
 * the runtime. With {@link Builder#persistence persistence}, every run is saved to a
 * {@link RunStore} after each tick, owned through a lease, and taken over by another runtime
 * (pod) if its owner disappears. Runs and tasks carry the tree's name, version and
 * {@link JabetTrees#fingerprint fingerprint} ({@link TreeRef}): a runtime only takes over runs, and
 * runs tasks, of a tree version it has registered with the same structure. Several versions of a
 * tree can be registered side by side: new runs start with the latest, running ones stay on theirs.
 */
public final class JabetRuntime implements AutoCloseable {

  private static final Duration DEFAULT_IDLE_INTERVAL = Duration.ofSeconds(1);
  private static final Duration DEFAULT_LEASE_DURATION = Duration.ofSeconds(30);
  private static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(10);
  private static final int RECOVERY_BATCH = 100;
  private static final Duration PURGE_INTERVAL = Duration.ofMinutes(1);
  private static final Duration FIRST_SAVE_RETRY = Duration.ofMillis(50);

  private record Registration<BB>(TreeRef ref, JabetNode<BB, ?> tree, Class<BB> blackboardType,
                                  Map<NodeId, JabetNode<BB, ?>> nodes) {}

  private record Persistence(RunStore store, JabetCodec codec, String owner, Duration leaseDuration) {}

  /** Without persistence: outcome of a run that finished in this runtime. */
  private record LocalOutcome(CompletableFuture<FinishedRun<?>> outcome, Instant finishedAt) {}

  private final JabetServices services;
  private final Duration idleInterval;
  private final Duration eventExpiry;
  private final Persistence persistence;
  private final Duration retention;
  /** Registered trees by name and version. */
  private final ConcurrentMap<String, ConcurrentNavigableMap<Integer, Registration<?>>> registry =
      new ConcurrentHashMap<>();
  private final ConcurrentMap<RunId, Run<?>> runs = new ConcurrentHashMap<>();
  /** Without persistence: finished runs, so that {@link #awaitResult} still finds them. */
  private final ConcurrentMap<RunId, LocalOutcome> finishedRuns = new ConcurrentHashMap<>();
  private final TaskCompletionListener completionListener = (runId, taskId) -> {
    Run<?> run = runs.get(runId);
    if (run != null) {
      run.wakeUp();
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
  };
  private final RunEventListener eventListener = new RunEventListener() {
    @Override
    public void eventAppended(RunId runId) {
      Run<?> run = runs.get(runId);
      if (run != null) {
        run.eventsArrived();
      }
    }

    @Override
    public void runFinished(RunId runId) {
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

  /** In-memory runtime without persistence. */
  public JabetRuntime(JabetServices services) {
    this(builder(services));
  }

  /** In-memory runtime without persistence; {@code idleInterval} as in {@link Builder#idleInterval}. */
  public JabetRuntime(JabetServices services, Duration idleInterval) {
    this(builder(services).idleInterval(idleInterval));
  }

  private JabetRuntime(Builder builder) {
    this.services = builder.services;
    this.idleInterval = builder.idleInterval;
    this.eventExpiry = builder.eventExpiry;
    this.persistence = builder.store == null ? null
        : new Persistence(builder.store, builder.codec, builder.owner, builder.leaseDuration);
    this.retention = builder.retention;
    services.taskExecutor().addCompletionListener(completionListener);
    services.taskExecutor().attach(workResolver);
    if (persistence != null) {
      persistence.store().addEventListener(eventListener);
    }
    this.recoveryThread = persistence == null || !builder.recoverAutomatically ? null
        : Thread.ofVirtual().name("jabet-recovery-" + builder.owner).start(this::recoveryLoop);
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

  /** Starts a new run of the latest version of the tree registered under {@code treeName}. */
  public <BB> JabetRun<BB> start(String treeName, BB blackboard) {
    Registration<BB> registration = latest(treeName);
    TreeState treeState = new TreeState(RunId.random(), registration.ref());
    long version = 0;
    if (persistence != null) {
      persistence.store().create(
          new StoredRun(treeState.runId(), registration.ref(), persistence.codec().encodeState(treeState),
              persistence.codec().encodeBlackboard(blackboard), version, RunStatus.ACTIVE),
          persistence.owner(), persistence.leaseDuration());
    }
    return launch(new Run<>(registration, blackboard, treeState, version));
  }

  /**
   * Delivers an event to a run, e.g. a human's answer or a new chat message; {@code awaitEvent} nodes
   * consume it. With persistence the event is stored with the run, so this works on any pod, also
   * while the run moves between pods. Events must be encodable by the codec.
   *
   * @return false if the run is unknown or has finished
   */
  public boolean signal(RunId runId, Object event) {
    if (persistence != null) {
      return persistence.store().appendEvent(runId, persistence.codec().encodeValue(event));
    }
    Run<?> run = runs.get(runId);
    if (run == null) {
      return false;
    }
    run.deliver(event);
    return true;
  }

  /**
   * Waits for a run to finish, on any pod: with persistence, the run's status is read from the store
   * when the owner saves it as finished (the store notifies all pods; an idle-interval poll is the
   * fallback), and the blackboard is decoded with the registered tree's type. Without persistence,
   * only runs of this runtime are known: active ones and those that finished less than the
   * {@link Builder#retention retention} ago (all, if no retention is set, until the runtime closes).
   *
   * @return completes with the outcome; fails if the run is unknown, its tree isn't registered here,
   *     or the runtime closes first
   * @see JabetRun#awaitResult()
   */
  @SuppressWarnings("unchecked")
  public <BB> CompletableFuture<FinishedRun<BB>> awaitResult(RunId runId) {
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
    if (!future.isDone()) {
      Thread.ofVirtual().name("jabet-await-" + runId).start(() -> pollResult(runId, future));
    }
    return future.thenApply(finished -> (FinishedRun<BB>) finished);
  }

  private void pollResult(RunId runId, CompletableFuture<FinishedRun<?>> future) {
    while (!future.isDone() && !closed) {
      try {
        Thread.sleep(idleInterval);
        completeIfFinished(runId);
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        // store temporarily unavailable: try again
      }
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
      Set<CompletableFuture<FinishedRun<?>>> waiters = resultWaiters.remove(runId);
      if (waiters != null) {
        waiters.forEach(waiter -> waiter.completeExceptionally(e));
      }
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

  /** Looks up a run that is active in this runtime, e.g. to deliver a webhook event to it. */
  @SuppressWarnings("unchecked")
  public <BB> Optional<JabetRun<BB>> find(RunId runId) {
    return Optional.ofNullable((JabetRun<BB>) runs.get(runId));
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
      if (!runs.containsKey(runId) && tryRecover(runId)) {
        recovered++;
      }
    }
    return recovered;
  }

  /**
   * Deletes runs and tasks that finished at least the {@link Builder#retention retention} ago (no-op
   * without retention). With persistence it runs automatically about once a minute together with
   * the recovery, without persistence whenever a run starts; public for tests and manual use.
   *
   * @return the number of deleted runs
   */
  public int purgeFinished() {
    if (retention == null) {
      return 0;
    }
    if (persistence == null) {
      Instant cutoff = services.clock().instant().minus(retention);
      int before = finishedRuns.size();
      finishedRuns.values().removeIf(finished -> !finished.finishedAt().isAfter(cutoff));
      return Math.max(0, before - finishedRuns.size());
    }
    services.taskExecutor().deleteFinishedTasks(retention);
    return persistence.store().deleteFinishedRuns(retention);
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
    runs.values().forEach(run -> {
      if (persistence != null) {
        run.handOver();
      } else {
        run.cancel();
      }
    });
    CompletableFuture<?>[] stopped = runs.values().stream()
        .map(run -> run.result().handle((result, error) -> null))
        .toArray(CompletableFuture[]::new);
    try {
      CompletableFuture.allOf(stopped).get(CLOSE_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (Exception e) {
      // best effort; leases expire anyway
    }
    resultWaiters.keySet().forEach(runId -> {
      Set<CompletableFuture<FinishedRun<?>>> waiters = resultWaiters.remove(runId);
      if (waiters != null) {
        waiters.forEach(waiter -> waiter.completeExceptionally(new JabetException("runtime closed")));
      }
    });
    finishedRuns.clear();
    services.taskExecutor().detach(workResolver);
    services.taskExecutor().removeCompletionListener(completionListener);
    if (persistence != null) {
      persistence.store().removeEventListener(eventListener);
    }
  }

  private <BB> JabetRun<BB> launch(Run<BB> run) {
    if (persistence == null) {
      purgeFinished();
    }
    if (runs.putIfAbsent(run.id(), run) != null) {
      throw new JabetException("run " + run.id() + " is already running");
    }
    Thread.ofVirtual().name("jabet-run-" + run.id()).start(run::loop);
    return run;
  }

  private void recoverReleased(RunId runId) {
    try {
      if (!closed && !runs.containsKey(runId)) {
        tryRecover(runId);
      }
    } catch (RuntimeException e) {
      // the recovery poll will try again
    }
  }

  private boolean tryRecover(RunId runId) {
    Optional<StoredRun> candidate = persistence.store().load(runId);
    Optional<Registration<?>> registration = candidate.flatMap(run -> registration(run.tree()));
    if (registration.isEmpty()) {
      return false; // e.g. a tree only other pods know, or one whose structure changed since
    }
    if (!persistence.store().tryAcquire(runId, persistence.owner(), persistence.leaseDuration())) {
      return false;
    }
    StoredRun stored = persistence.store().load(runId).orElseThrow(); // reload after acquiring
    resume(registration.get(), stored);
    return true;
  }

  private <BB> void resume(Registration<BB> registration, StoredRun stored) {
    TreeState treeState = persistence.codec().decodeState(stored.state());
    BB blackboard = persistence.codec().decodeBlackboard(stored.blackboard(), registration.blackboardType());
    cancelOrphanedTasks(stored.runId(), pendingTasks(registration.nodes(), treeState));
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
        Instant now = services.clock().instant();
        if (!now.isBefore(nextPurge)) {
          nextPurge = now.plus(PURGE_INTERVAL);
          purgeFinished();
        }
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        // store temporarily unavailable: try again next round
      }
    }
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
    private RunStore store;
    private JabetCodec codec;
    private String owner = "jabet-" + UUID.randomUUID();
    private Duration leaseDuration = DEFAULT_LEASE_DURATION;
    private boolean recoverAutomatically = true;
    private Duration retention;
    private Duration eventExpiry;

    private Builder(JabetServices services) {
      this.services = services;
    }

    /** Longest time a running tree sleeps without any event (default 1 second). */
    public Builder idleInterval(Duration idleInterval) {
      this.idleInterval = idleInterval;
      return this;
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

    /** Whether to look for runs to take over every half lease duration (default true). */
    public Builder recoverAutomatically(boolean recoverAutomatically) {
      this.recoverAutomatically = recoverAutomatically;
      return this;
    }

    /**
     * Deletes finished runs (with leftover events) and finished tasks once they are older than
     * {@code retention}; by default they are kept forever. Without persistence, it is how long the
     * outcomes of finished runs stay available to {@link JabetRuntime#awaitResult} (by default until
     * the runtime closes). Every pod may purge, deleting is
     * idempotent. Keep the retention well above the longest time a pod may be down: a task result
     * that nobody has read yet is deleted as well.
     */
    public Builder retention(Duration retention) {
      if (retention.isNegative()) {
        throw new IllegalArgumentException("retention must not be negative, was " + retention);
      }
      this.retention = retention;
      return this;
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

    public JabetRuntime build() {
      return new JabetRuntime(this);
    }
  }

  private final class Run<BB> implements JabetRun<BB> {

    /** Mailbox entry; {@code change == null} is a plain wake-up. */
    private record Event<BB>(Consumer<BB> change, CompletableFuture<Void> applied) {}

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

    // only touched by the run's thread
    private long version;
    private String savedState;
    private String savedBlackboard;
    private Instant leaseRenewedAt;
    private final Set<Long> unsavedEventIds = new HashSet<>();
    private Set<TaskId> savedTasks;

    private Run(Registration<BB> registration, BB blackboard, TreeState treeState, long version) {
      this.tree = registration.tree();
      this.nodes = registration.nodes();
      this.blackboard = blackboard;
      this.treeState = treeState;
      this.version = version;
      this.leaseRenewedAt = services.clock().instant();
      this.savedTasks = pendingTasks(nodes, treeState);
      this.outcome = result.handle((tickResult, error) -> {
        if (error != null && !(error instanceof CancellationException)) {
          throw new CompletionException(error);
        }
        RunStatus status = error != null ? RunStatus.CANCELLED
            : tickResult == TickResult.SUCCESS ? RunStatus.SUCCEEDED : RunStatus.FAILED;
        return new FinishedRun<>(treeState.runId(), status, blackboard, failureOf(status, treeState));
      });
    }

    @Override
    public RunId id() {
      return treeState.runId();
    }

    @Override
    public CompletableFuture<TickResult> result() {
      return result;
    }

    @Override
    public CompletableFuture<FinishedRun<BB>> awaitResult() {
      // with persistence, the run may end on another pod (handover, takeover)
      return persistence == null ? outcome : JabetRuntime.this.awaitResult(id());
    }

    @Override
    public CompletableFuture<Void> update(Consumer<BB> change) {
      CompletableFuture<Void> applied = new CompletableFuture<>();
      mailbox.add(new Event<>(change, applied));
      if (result.isDone()) {
        rejectPendingUpdates(); // the loop may have drained the mailbox before we added
      }
      return applied;
    }

    @Override
    public void wakeUp() {
      mailbox.add(new Event<>(null, null));
    }

    @Override
    public void cancel() {
      cancelRequested = true;
      wakeUp();
    }

    void eventsArrived() {
      eventsPending = true;
      wakeUp();
    }

    /** Without persistence: puts the event into the inbox on the run's thread. */
    void deliver(Object event) {
      mailbox.add(new Event<>(blackboard -> treeState.addEvent(event, services.clock().instant()),
          new CompletableFuture<>()));
    }

    void handOver() {
      handOverRequested = true;
      wakeUp();
    }

    private void loop() {
      try {
        while (true) {
          if (cancelRequested) {
            tree.cancel(treeState);
            persist(RunStatus.CANCELLED);
            detach();
            result.cancel(false);
            return;
          }
          if (handOverRequested) {
            persist(RunStatus.ACTIVE);
            releaseQuietly();
            detach();
            result.completeExceptionally(new JabetException("run " + id() + " was handed over"));
            return;
          }
          fetchEvents();
          if (eventExpiry != null) {
            treeState.expireEvents(services.clock().instant().minus(eventExpiry));
          }
          TickResult tickResult = tree.onTick(blackboard, treeState);
          if (tickResult != TickResult.RUNNING) {
            persist(tickResult == TickResult.SUCCESS ? RunStatus.SUCCEEDED : RunStatus.FAILED);
            detach();
            result.complete(tickResult);
            return;
          }
          persist(RunStatus.ACTIVE);
          awaitNextTick(treeState.takeWakeUpRequest());
        }
      } catch (RunConflictException e) {
        // another runtime owns the run now; leave the saved tasks running for the new owner, but
        // cancel those of the lost tick, which the new owner doesn't know about
        Set<TaskId> unsaved = pendingTasks(nodes, treeState);
        unsaved.removeAll(savedTasks);
        unsaved.forEach(this::cancelQuietly);
        detach();
        result.completeExceptionally(e);
      } catch (InterruptedException e) {
        tree.cancel(treeState);
        detach();
        result.cancel(false);
        Thread.currentThread().interrupt();
      } catch (RuntimeException e) {
        tree.cancel(treeState);
        treeState.recordFailure(Failure.of(null, e)); // so that waiters on other pods see why
        persistQuietly(RunStatus.FAILED);
        detach();
        result.completeExceptionally(e);
      } finally {
        rejectPendingUpdates();
      }
    }

    /**
     * Unregisters the run before its result completes, so callers never find a finished run.
     * Without persistence, every detach ends the run: its outcome is kept for {@link #awaitResult}
     * (before leaving {@code runs}, so that it is always in one of the maps).
     */
    @SuppressWarnings("unchecked")
    private void detach() {
      if (persistence == null) {
        finishedRuns.put(id(), new LocalOutcome(
            (CompletableFuture<FinishedRun<?>>) (CompletableFuture<?>) outcome, services.clock().instant()));
      }
      runs.remove(id(), this);
    }

    /** Moves events from the store into the inbox; they are deleted from the store on the next save. */
    private void fetchEvents() {
      if (persistence == null || !eventsPending) {
        return;
      }
      eventsPending = false; // set before reading, so events appended meanwhile trigger another fetch
      List<StoredEvent> pending;
      try {
        pending = persistence.store().pendingEvents(id());
      } catch (RuntimeException e) {
        eventsPending = true; // store unavailable: tick without them and try again next tick
        return;
      }
      for (StoredEvent event : pending) {
        if (unsavedEventIds.add(event.id())) {
          treeState.addEvent(persistence.codec().decodeValue(event.event()), services.clock().instant());
        }
      }
    }

    /** Saves state and blackboard if they changed, the run ended, or the lease needs renewal. */
    private void persist(RunStatus status) throws InterruptedException {
      if (persistence == null) {
        return;
      }
      String state = persistence.codec().encodeState(treeState);
      String encodedBlackboard = persistence.codec().encodeBlackboard(blackboard);
      Instant now = services.clock().instant();
      boolean renewalDue = !now.isBefore(leaseRenewedAt.plus(persistence.leaseDuration().dividedBy(3)));
      if (status == RunStatus.ACTIVE && !renewalDue && unsavedEventIds.isEmpty()
          && state.equals(savedState) && encodedBlackboard.equals(savedBlackboard)) {
        return;
      }
      version = save(state, encodedBlackboard, status);
      unsavedEventIds.clear();
      savedTasks = pendingTasks(nodes, treeState);
      savedState = state;
      savedBlackboard = encodedBlackboard;
      leaseRenewedAt = now;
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
        try {
          return persistence.store().save(id(), version, persistence.owner(), state, encodedBlackboard,
              status, persistence.leaseDuration(), Set.copyOf(unsavedEventIds));
        } catch (RunConflictException e) {
          throw e;
        } catch (RuntimeException e) {
          Instant leaseEnd = leaseRenewedAt.plus(persistence.leaseDuration());
          if (!services.clock().instant().plus(delay).isBefore(leaseEnd)) {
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
        // the lease expires anyway; another pod takes the run over then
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

    /** Sleeps until an event arrives or the wake-up time is reached, then applies all events. */
    private void awaitNextTick(Instant requestedWakeUp) throws InterruptedException {
      Duration wait = idleInterval;
      if (persistence != null) {
        wait = min(wait, persistence.leaseDuration().dividedBy(3)); // keep renewing the lease
      }
      if (requestedWakeUp != null) {
        Duration untilRequested = Duration.between(services.clock().instant(), requestedWakeUp);
        wait = min(wait, untilRequested.isNegative() ? Duration.ZERO : untilRequested);
      }
      Event<BB> event = mailbox.poll(wait.toNanos(), TimeUnit.NANOSECONDS);
      if (event == null) {
        eventsPending = true; // woke up without an event: recheck the store in case a notification was lost
      }
      while (event != null) {
        apply(event);
        event = mailbox.poll();
      }
    }

    private static Duration min(Duration a, Duration b) {
      return a.compareTo(b) <= 0 ? a : b;
    }

    private void apply(Event<BB> event) {
      if (event.change() == null) {
        return;
      }
      try {
        event.change().accept(blackboard);
        event.applied().complete(null);
      } catch (RuntimeException e) {
        event.applied().completeExceptionally(e);
      }
    }

    private void rejectPendingUpdates() {
      Event<BB> event;
      while ((event = mailbox.poll()) != null) {
        if (event.change() != null) {
          event.applied().completeExceptionally(
              new JabetException("run " + id() + " is not active in this runtime anymore"));
        }
      }
    }
  }
}
