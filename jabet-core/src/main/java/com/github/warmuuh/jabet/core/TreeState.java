package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Per-run execution state of a behavior tree. Nodes are stateless; every node stores its
 * {@link NodeMemory} here under its {@link NodeId}, so a single tree instance can be shared
 * across many concurrent runs and the state can be persisted between ticks.
 *
 * <p>It also holds the run's event inbox: events signalled to the run (e.g. a human's answer) wait
 * here until an {@code awaitEvent} node consumes them, or until they expire (see
 * {@link #expireEvents}). Events are persisted with the state.
 *
 * <p>It also keeps the run's most recent {@link Failure} (an error a node failed with), see
 * {@link #recordFailure}.
 *
 * <p>Besides that, nodes can leave a wake-up request for the tick loop (e.g. a timeout deadline).
 * It is only a hint for the current tick and is not part of the persisted state, just like the
 * failures recorded during the tick, which the runtime takes for its metrics
 * ({@link #takeRecordedFailures}). The {@link #permits() permit handle} of semaphore nodes is
 * transient too: the runtime sets it for every run it loads. So is the set of semaphore nodes that
 * have checked their slots since the state was loaded.
 */
public class TreeState implements Serializable {

  /**
   * An event in the inbox with the time it was received; {@code receivedAt} is null for events added
   * without a time, which never expire.
   */
  public record InboxEvent(Object event, Instant receivedAt) implements Serializable {}

  private static final int MAX_RECORDED_FAILURES = 100;

  private final RunId runId;
  private final TreeRef tree;
  private final Map<NodeId, NodeMemory> memory = new HashMap<>();
  private final List<InboxEvent> events = new ArrayList<>();
  private Failure lastFailure;
  private long failureCount;
  private Instant startedAt;
  private transient Instant wakeUpAt;
  private transient boolean polling;
  private transient List<Failure> recordedFailures;
  private transient Permits permits;
  private transient Set<NodeId> permitsChecked;

  /** State for a new run of an unregistered tree with a random {@link RunId}, e.g. for manual ticking. */
  public TreeState() {
    this(RunId.random(), null);
  }

  /** @param tree the registered tree the run belongs to; null for trees not registered in a runtime */
  public TreeState(RunId runId, TreeRef tree) {
    this.runId = runId;
    this.tree = tree;
  }

  /** Recreates a state from its parts, e.g. when decoding a persisted run. */
  public static TreeState restore(RunId runId, TreeRef tree, Map<NodeId, NodeMemory> memory) {
    return restore(runId, tree, memory, List.of());
  }

  /** Recreates a state including its event inbox (events without receive time). */
  public static TreeState restore(RunId runId, TreeRef tree, Map<NodeId, NodeMemory> memory,
      List<?> events) {
    return restoreWithInbox(runId, tree, memory,
        events.stream().map(event -> new InboxEvent(event, null)).toList());
  }

  /** Recreates a state including its event inbox, e.g. when decoding a persisted run. */
  public static TreeState restoreWithInbox(RunId runId, TreeRef tree,
      Map<NodeId, NodeMemory> memory, List<InboxEvent> inbox) {
    TreeState state = new TreeState(runId, tree);
    state.memory.putAll(memory);
    state.events.addAll(inbox);
    return state;
  }

  public RunId runId() {
    return runId;
  }

  /** When the run started, if known (set by the runtime; missing in states from older versions). */
  public Optional<Instant> startedAt() {
    return Optional.ofNullable(startedAt);
  }

  /** Sets the start time, e.g. when the run starts or when decoding a persisted run. */
  public void startedAt(Instant startedAt) {
    this.startedAt = startedAt;
  }

  /** The registered tree the run belongs to, or null for trees not registered in a runtime. */
  public TreeRef tree() {
    return tree;
  }

  /** Name of {@link #tree()}, or null. */
  public String treeName() {
    return tree == null ? null : tree.name();
  }

  /** Copy of all node memory, e.g. for encoding. */
  public Map<NodeId, NodeMemory> memorySnapshot() {
    return Map.copyOf(memory);
  }

  @SuppressWarnings("unchecked")
  public <M extends NodeMemory> M get(NodeId nodeId, M defaultMemory) {
    return (M) memory.getOrDefault(nodeId, defaultMemory);
  }

  public boolean contains(NodeId nodeId) {
    return memory.containsKey(nodeId);
  }

  /** Whether no node has memory; the event inbox is not considered. */
  public boolean isEmpty() {
    return memory.isEmpty();
  }

  /** Adds an event that never expires to the inbox. Events must be encodable by the run's codec. */
  public void addEvent(Object event) {
    addEvent(event, null);
  }

  /** Adds an event received at {@code receivedAt} to the inbox. */
  public void addEvent(Object event, Instant receivedAt) {
    events.add(new InboxEvent(event, receivedAt));
  }

  /** Removes and returns the oldest event of the given type that matches. */
  public <E> Optional<E> takeEvent(Class<E> type, Predicate<? super E> matches) {
    for (Iterator<InboxEvent> it = events.iterator(); it.hasNext(); ) {
      Object event = it.next().event();
      if (type.isInstance(event) && matches.test(type.cast(event))) {
        it.remove();
        return Optional.of(type.cast(event));
      }
    }
    return Optional.empty();
  }

  /**
   * Removes events received before {@code receivedBefore}, e.g. answers nobody waits for anymore.
   *
   * @return the number of removed events
   */
  public int expireEvents(Instant receivedBefore) {
    int before = events.size();
    events.removeIf(entry -> entry.receivedAt() != null && entry.receivedAt().isBefore(receivedBefore));
    return before - events.size();
  }

  /** Copy of the events in the inbox, oldest first. */
  public List<Object> eventsSnapshot() {
    return events.stream().map(InboxEvent::event).toList();
  }

  /** Copy of the inbox with receive times, oldest first, e.g. for encoding. */
  public List<InboxEvent> inboxSnapshot() {
    return List.copyOf(events);
  }

  /**
   * Records that a node failed with an error. It replaces the previous failure: the state keeps the
   * most recent one, which is usually (but not necessarily, e.g. after a selector recovered) the
   * reason why the run fails. It is only cleared when an {@code onFailure} handler recovers.
   */
  public void recordFailure(Failure failure) {
    lastFailure = failure;
    failureCount++;
    if (recordedFailures == null) {
      recordedFailures = new ArrayList<>();
    }
    if (recordedFailures.size() < MAX_RECORDED_FAILURES) { // nobody takes them when ticking manually
      recordedFailures.add(failure);
    }
  }

  /** Returns and clears the failures recorded since the last call (at most 100), e.g. for metrics. */
  public List<Failure> takeRecordedFailures() {
    if (recordedFailures == null || recordedFailures.isEmpty()) {
      return List.of();
    }
    List<Failure> result = List.copyOf(recordedFailures);
    recordedFailures.clear();
    return result;
  }

  /** The most recent failure, see {@link #recordFailure}. */
  public Optional<Failure> lastFailure() {
    return Optional.ofNullable(lastFailure);
  }

  /**
   * Number of failures recorded in this run so far. A node compares it before and after ticking a
   * child to know whether {@link #lastFailure} came from that child.
   */
  public long failureCount() {
    return failureCount;
  }

  /** The most recent failure if it was recorded after the count was {@code since}. */
  public Optional<Failure> failureSince(long since) {
    return failureCount > since ? lastFailure() : Optional.empty();
  }

  /** Forgets the most recent failure, e.g. because a handler recovered from it; keeps the count. */
  public void clearFailure() {
    lastFailure = null;
  }

  /** Restores the failure bookkeeping, e.g. when decoding a persisted run. */
  public void restoreFailures(Failure lastFailure, long failureCount) {
    this.lastFailure = lastFailure;
    this.failureCount = failureCount;
  }

  public void put(NodeId nodeId, NodeMemory nodeMemory) {
    memory.put(nodeId, nodeMemory);
  }

  public void clear(NodeId nodeId) {
    memory.remove(nodeId);
  }

  /**
   * Asks the tick loop to tick again at {@code instant} at the latest, e.g. because a deadline
   * expires then. With several requests in one tick, the earliest wins.
   */
  public void requestWakeUpAt(Instant instant) {
    if (wakeUpAt == null || instant.isBefore(wakeUpAt)) {
      wakeUpAt = instant;
    }
  }

  /** Returns and clears the earliest wake-up requested during the last tick, or {@code null}. */
  public Instant takeWakeUpRequest() {
    Instant result = wakeUpAt;
    wakeUpAt = null;
    return result;
  }

  /**
   * Tells the tick loop that a leaf returned RUNNING without waiting for a task, an event or a
   * deadline, so it only makes progress through the runtime's idle ticks (the run must stay loaded).
   */
  public void requestPolling() {
    polling = true;
  }

  /** Returns and clears whether a leaf {@link #requestPolling polled} during the last tick. */
  public boolean takePollingRequest() {
    boolean result = polling;
    polling = false;
    return result;
  }

  /**
   * Where semaphore nodes take their slots; set by the runtime (backed by its {@code RunStore} or
   * its in-process table). Not persisted.
   */
  public void usePermits(Permits permits) {
    this.permits = permits;
  }

  /**
   * The permit handle set with {@link #usePermits}; without one (a tree ticked without runtime) an
   * own in-memory table, which only limits the semaphores of this run. Share one
   * {@link InMemoryPermits} via {@code usePermits} to limit several manually ticked runs.
   */
  public Permits permits() {
    if (permits == null) {
      permits = new InMemoryPermits().handle(runId -> {});
    }
    return permits;
  }

  /** Whether the semaphore node checked its slots since this state was created or loaded. */
  boolean permitsChecked(NodeId nodeId) {
    return permitsChecked != null && permitsChecked.contains(nodeId);
  }

  /**
   * Notes that the semaphore node checked its slots (or took them itself) in this load. Not
   * persisted, so every loaded state starts unchecked.
   */
  void markPermitsChecked(NodeId nodeId) {
    if (permitsChecked == null) {
      permitsChecked = new HashSet<>();
    }
    permitsChecked.add(nodeId);
  }
}
