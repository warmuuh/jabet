package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;

/** Turns SUCCESS into FAILURE; RUNNING passes through. */
public final class JabetForceFailure<BB> extends JabetDecorator<BB, EmptyNodeMemory> {

  public JabetForceFailure(NodeId nodeId, JabetNode<BB, ?> child) {
    super(nodeId, NodeMemory.empty(), child);
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    return switch (child.onTick(blackboard, treeState)) {
      case SUCCESS, FAILURE -> TickResult.FAILURE;
      case RUNNING -> TickResult.RUNNING;
    };
  }
}
