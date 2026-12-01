package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetReactiveSelector.ReactiveSelectorMemory;
import java.util.List;

/**
 * Selector that re-checks all children from the first (highest-priority) one on every tick. If an
 * earlier child succeeds or starts running while a later one is running, the later one is
 * cancelled. Use it to let guards preempt long-running work, e.g. abort an investigation as soon
 * as someone posts "false alarm".
 *
 * <p>Children before the running one are ticked again on every tick. That is intended for
 * conditions; wrap actions there in {@code once(...)} so their side effects don't repeat.
 */
public final class JabetReactiveSelector<BB> extends JabetAbstractNode<BB, ReactiveSelectorMemory> {

  /** Index of the child that returned RUNNING on the previous tick. */
  public record ReactiveSelectorMemory(int runningIndex) implements NodeMemory {}

  private final List<JabetNode<BB, ?>> nodes;

  public JabetReactiveSelector(NodeId nodeId, List<JabetNode<BB, ?>> nodes) {
    super(nodeId, new ReactiveSelectorMemory(-1));
    this.nodes = List.copyOf(nodes);
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return nodes;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    int previouslyRunning = getMemory(treeState).runningIndex();
    for (int i = 0; i < nodes.size(); i++) {
      TickResult result = nodes.get(i).onTick(blackboard, treeState);
      if (result == TickResult.FAILURE) {
        continue;
      }
      if (previouslyRunning > i) {
        // an earlier child took over while a later one was running: preempt it
        nodes.get(previouslyRunning).cancel(treeState);
      }
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new ReactiveSelectorMemory(i));
      } else {
        resetMemory(treeState);
      }
      return result;
    }
    resetMemory(treeState);
    return TickResult.FAILURE;
  }

  @Override
  public void cancel(TreeState treeState) {
    int running = getMemory(treeState).runningIndex();
    if (running != -1) {
      nodes.get(running).cancel(treeState);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    nodes.forEach(node -> node.reset(treeState));
    resetMemory(treeState);
  }
}
