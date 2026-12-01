package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;

/** Swaps SUCCESS and FAILURE; RUNNING passes through. */
public final class JabetInverter<BB> extends JabetDecorator<BB, EmptyNodeMemory> {

  public JabetInverter(NodeId nodeId, JabetNode<BB, ?> child) {
    super(nodeId, NodeMemory.empty(), child);
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    return switch (child.onTick(blackboard, treeState)) {
      case SUCCESS -> TickResult.FAILURE;
      case FAILURE -> TickResult.SUCCESS;
      case RUNNING -> TickResult.RUNNING;
    };
  }
}
