package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;

/** Turns FAILURE into SUCCESS, e.g. for optional steps; RUNNING passes through. */
public final class JabetForceSuccess<BB> extends JabetDecorator<BB, EmptyNodeMemory> {

  public JabetForceSuccess(NodeId nodeId, JabetNode<BB, ?> child) {
    super(nodeId, NodeMemory.empty(), child);
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    return switch (child.onTick(blackboard, treeState)) {
      case SUCCESS, FAILURE -> TickResult.SUCCESS;
      case RUNNING -> TickResult.RUNNING;
    };
  }
}
