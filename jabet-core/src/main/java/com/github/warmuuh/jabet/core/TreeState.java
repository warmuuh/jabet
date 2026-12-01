package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-run execution state of a behavior tree. Nodes are stateless; every node stores its
 * {@link NodeMemory} here under its {@link NodeId}, so a single tree instance can be shared
 * across many concurrent runs and the state can be persisted between ticks.
 *
 * <p>Besides node memory, nodes can leave a wake-up request for the tick loop (e.g. a timeout
 * deadline). It is only a hint for the current tick and is not part of the persisted state.
 */
public class TreeState implements Serializable {

  private final RunId runId;
  private final String treeName;
  private final Map<NodeId, NodeMemory> memory = new HashMap<>();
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
    TreeState state = new TreeState(runId, treeName);
    state.memory.putAll(memory);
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

  public boolean isEmpty() {
    return memory.isEmpty();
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
