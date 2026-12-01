package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import java.util.List;

/**
 * Stateless leaf: runs the action on every tick. Wrap it in a {@code Once} decorator if the
 * side effect must not be repeated when a parent (e.g. a reactive composite) re-ticks it.
 */
public final class JabetAction<BB> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Runnable runnable;

  public JabetAction(NodeId nodeId, Runnable runnable) {
    super(nodeId, NodeMemory.empty());
    this.runnable = runnable;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) throws JabetExecutionException {
    try {
      runnable.run();
      return TickResult.SUCCESS;
    } catch (Exception e) {
      return TickResult.FAILURE;
    }
  }

  @Override
  public void cancel(TreeState treeState) {
    // synchronous and stateless: nothing to cancel
  }

  @Override
  public void reset(TreeState treeState) {
    // stateless: nothing to reset
  }
}
