package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import java.util.List;
import java.util.function.Function;

/**
 * Stateless leaf: runs the action on every tick and returns its result. An exception thrown by the
 * action results in {@link TickResult#FAILURE} and is recorded as {@link Failure}. Wrap it in a {@code Once} decorator if the side
 * effect must not be repeated when a parent (e.g. a reactive composite) re-ticks it. An action that
 * returns RUNNING polls: it is ticked again after the runtime's idle interval, and its run is never
 * unloaded meanwhile.
 */
public final class JabetAction<BB> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Function<BB, TickResult> action;

  public JabetAction(NodeId nodeId, Function<BB, TickResult> action) {
    super(nodeId, NodeMemory.empty());
    this.action = action;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) throws JabetExecutionException {
    TickResult result;
    try {
      result = action.apply(blackboard);
    } catch (Exception e) {
      return fail(treeState, e);
    }
    if (result == null) {
      throw new JabetExecutionException("action " + getNodeId() + " returned null");
    }
    if (result == TickResult.RUNNING) {
      treeState.requestPolling(); // only idle ticks tell when it is done
    }
    return result;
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
