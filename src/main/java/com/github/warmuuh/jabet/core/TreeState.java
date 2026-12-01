package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.util.HashMap;
import java.util.Map;

/**
 * Per-run execution state of a behavior tree. Nodes are stateless; every node stores its
 * {@link NodeMemory} here under its {@link NodeId}, so a single tree instance can be shared
 * across many concurrent runs and the state can be persisted between ticks.
 */
public class TreeState implements Serializable {

  private final Map<NodeId, NodeMemory> memory = new HashMap<>();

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
}
