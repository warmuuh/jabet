package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetParallel.ParallelMemory;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Ticks all unfinished children on every tick and remembers which ones have finished, so they are
 * not ticked again. Children run concurrently when they are async; synchronous children simply run
 * one after the other. Once the {@link ParallelPolicy} decides the outcome, children that are still
 * running are cancelled.
 */
public final class JabetParallel<BB> extends JabetAbstractNode<BB, ParallelMemory> {

  /** Terminal results of the children that have finished, by child index. */
  public record ParallelMemory(Map<Integer, TickResult> finished) implements NodeMemory {
    public ParallelMemory {
      finished = Map.copyOf(finished);
    }
  }

  private final ParallelPolicy policy;
  private final List<JabetNode<BB, ?>> nodes;

  public JabetParallel(NodeId nodeId, ParallelPolicy policy, List<JabetNode<BB, ?>> nodes) {
    super(nodeId, new ParallelMemory(Map.of()));
    this.policy = policy;
    this.nodes = List.copyOf(nodes);
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return nodes;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    Map<Integer, TickResult> finished = new HashMap<>(getMemory(treeState).finished());
    for (int i = 0; i < nodes.size(); i++) {
      if (finished.containsKey(i)) {
        continue;
      }
      TickResult result = nodes.get(i).onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        continue;
      }
      finished.put(i, result);
      if (decides(result)) {
        cancelUnfinished(treeState, finished);
        resetMemory(treeState);
        return result;
      }
    }

    if (finished.size() == nodes.size()) {
      resetMemory(treeState);
      // nothing decided early: all succeeded (REQUIRE_ALL) or all failed (REQUIRE_ONE)
      return policy == ParallelPolicy.REQUIRE_ALL ? TickResult.SUCCESS : TickResult.FAILURE;
    }
    setMemory(treeState, new ParallelMemory(finished));
    return TickResult.RUNNING;
  }

  /** Whether a single child result decides the outcome of the whole parallel node. */
  private boolean decides(TickResult result) {
    return switch (policy) {
      case REQUIRE_ALL -> result == TickResult.FAILURE;
      case REQUIRE_ONE -> result == TickResult.SUCCESS;
    };
  }

  private void cancelUnfinished(TreeState treeState, Map<Integer, TickResult> finished) {
    for (int i = 0; i < nodes.size(); i++) {
      if (!finished.containsKey(i)) {
        nodes.get(i).cancel(treeState);
      }
    }
  }

  @Override
  public void cancel(TreeState treeState) {
    if (!hasMemory(treeState)) {
      return; // not running
    }
    cancelUnfinished(treeState, getMemory(treeState).finished());
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    nodes.forEach(node -> node.reset(treeState));
    resetMemory(treeState);
  }
}
