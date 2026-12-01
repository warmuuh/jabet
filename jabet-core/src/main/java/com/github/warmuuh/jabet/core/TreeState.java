package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * Per-run execution state of a behavior tree. Nodes are stateless; every node stores its
 * {@link NodeMemory} here under its {@link NodeId}, so a single tree instance can be shared
 * across many concurrent runs and the state can be persisted between ticks.
 *
 * <p>It also holds the run's event inbox: events signalled to the run (e.g. a human's answer) wait
 * here until an {@code awaitEvent} node consumes them. Events are persisted with the state.
 *
 * <p>Besides that, nodes can leave a wake-up request for the tick loop (e.g. a timeout deadline).
 * It is only a hint for the current tick and is not part of the persisted state.
 */
public class TreeState implements Serializable {

  private final RunId runId;
  private final String treeName;
  private final Map<NodeId, NodeMemory> memory = new HashMap<>();
  private final List<Object> events = new ArrayList<>();
  private transient Instant wakeUpAt;

  /** State for a new run of an unnamed tree with a random {@link RunId}, e.g. for manual ticking. */
  public TreeState() {
    this(RunId.random(), null);
  }

  /** @param treeName name under which the tree is registered in the runtime; may be null */
  public TreeState(RunId runId, String treeName) {
    this.runId = runId;
    this.treeName = treeName;
  }

  /** Recreates a state from its parts, e.g. when decoding a persisted run. */
  public static TreeState restore(RunId runId, String treeName, Map<NodeId, NodeMemory> memory) {
    return restore(runId, treeName, memory, List.of());
  }

  /** Recreates a state including its event inbox, e.g. when decoding a persisted run. */
  public static TreeState restore(RunId runId, String treeName, Map<NodeId, NodeMemory> memory,
      List<?> events) {
    TreeState state = new TreeState(runId, treeName);
    state.memory.putAll(memory);
    state.events.addAll(events);
    return state;
  }

  public RunId runId() {
    return runId;
  }

  public String treeName() {
    return treeName;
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

  /** Adds an event to the inbox. Events must be encodable by the run's codec. */
  public void addEvent(Object event) {
    events.add(event);
  }

  /** Removes and returns the oldest event of the given type that matches. */
  public <E> Optional<E> takeEvent(Class<E> type, Predicate<? super E> matches) {
    for (Iterator<Object> it = events.iterator(); it.hasNext(); ) {
      Object event = it.next();
      if (type.isInstance(event) && matches.test(type.cast(event))) {
        it.remove();
        return Optional.of(type.cast(event));
      }
    }
    return Optional.empty();
  }

  /** Copy of the event inbox, oldest first. */
  public List<Object> eventsSnapshot() {
    return List.copyOf(events);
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
}
