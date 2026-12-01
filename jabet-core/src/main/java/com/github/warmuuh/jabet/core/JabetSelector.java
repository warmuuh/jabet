package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetSelector.SelectorMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;

/**
 * Fallback: ticks children left to right until one succeeds (logical OR). Returns
 * {@link TickResult#FAILURE} only if all children fail. Remembers a {@link TickResult#RUNNING}
 * child and resumes it on the next tick without re-checking the children before it.
 */
public final class JabetSelector<BB> extends JabetAbstractNode<BB, SelectorMemory> {

  public record SelectorMemory(int index) implements NodeMemory {}

  private final List<JabetNode<BB, ?>> nodes;

  public JabetSelector(NodeId nodeId, List<JabetNode<BB, ?>> nodes) {
    super(nodeId, new SelectorMemory(0));
    this.nodes = List.copyOf(nodes);
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return nodes;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) throws JabetException {
    int index = getMemory(treeState).index();
    while (index < nodes.size()) {
      TickResult tickResult = nodes.get(index).onTick(blackboard, treeState);
      if (tickResult == TickResult.RUNNING) {
        setMemory(treeState, new SelectorMemory(index)); // resume here on next tick
        return TickResult.RUNNING;
      }
      if (tickResult == TickResult.SUCCESS) {
        resetMemory(treeState);
        return TickResult.SUCCESS;
      }
      index++; // child failed: fall back to the next one
    }

    resetMemory(treeState);
    return TickResult.FAILURE;
  }

  @Override
  public void cancel(TreeState treeState) {
    if (hasMemory(treeState)) {
      nodes.get(getMemory(treeState).index()).cancel(treeState);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    nodes.forEach(node -> node.reset(treeState));
    resetMemory(treeState);
  }
}
