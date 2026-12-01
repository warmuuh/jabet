package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetRepeat.RepeatMemory;
import com.github.warmuuh.jabet.exception.JabetException;

/**
 * Runs the child {@code times} times in a row. Fails as soon as the child fails. The child's subtree
 * is reset between iterations. Iterations happen within the same tick unless the child returns
 * RUNNING.
 */
public final class JabetRepeat<BB> extends JabetDecorator<BB, RepeatMemory> {

  /** {@code iteration} is the 0-based number of the iteration currently in progress. */
  public record RepeatMemory(int iteration) implements NodeMemory {}

  private final int times;

  public JabetRepeat(NodeId nodeId, int times, JabetNode<BB, ?> child) {
    super(nodeId, new RepeatMemory(0), child);
    if (times < 1) {
      throw new JabetException("repeat " + nodeId + " needs at least 1 iteration, got " + times);
    }
    this.times = times;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    int iteration = getMemory(treeState).iteration();
    while (true) {
      TickResult result = child.onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new RepeatMemory(iteration));
        return TickResult.RUNNING;
      }
      if (result == TickResult.FAILURE || iteration + 1 >= times) {
        resetMemory(treeState);
        return result;
      }
      child.reset(treeState);
      iteration++;
    }
  }
}
