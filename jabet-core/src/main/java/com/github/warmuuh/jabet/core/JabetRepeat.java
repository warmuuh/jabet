package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetRepeat.RepeatMemory;
import com.github.warmuuh.jabet.exception.JabetException;

/**
 * Runs the child {@code times} times in a row. Fails as soon as the child fails. The child's subtree
 * is reset between iterations. Iterations happen within the same tick unless the child returns
 * RUNNING. With a {@link Local} (named {@code repeat}), the child can read the 0-based iteration
 * through it; that local is read-only.
 */
public final class JabetRepeat<BB> extends JabetDecorator<BB, RepeatMemory>
    implements LocalScope {

  /** {@code iteration} is the 0-based number of the iteration currently in progress. */
  public record RepeatMemory(int iteration) implements NodeMemory {}

  private final int times;
  private final Local<Integer> local;

  public JabetRepeat(NodeId nodeId, int times, JabetNode<BB, ?> child) {
    this(nodeId, times, null, child);
  }

  /** {@code local} exposes the iteration to the child; null for a plain repeat. */
  public JabetRepeat(NodeId nodeId, int times, Local<Integer> local, JabetNode<BB, ?> child) {
    super(nodeId, new RepeatMemory(0), child);
    if (times < 1) {
      throw new JabetException("repeat " + nodeId + " needs at least 1 iteration, got " + times);
    }
    this.times = times;
    this.local = local;
  }

  /** The local exposing the iteration, or null for a plain repeat. */
  public Local<Integer> local() {
    return local;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    int iteration = getMemory(treeState).iteration();
    while (true) {
      TickResult result = local == null
          ? child.onTick(blackboard, treeState)
          : local.within(treeState, this, () -> child.onTick(blackboard, treeState));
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
      if (local != null) {
        // the child reads the iteration from memory, so it must be current before the next tick
        setMemory(treeState, new RepeatMemory(iteration));
      }
    }
  }

  @Override
  public Object read(TreeState treeState) {
    return getMemory(treeState).iteration();
  }

  @Override
  public void write(TreeState treeState, Object value) {
    throw new JabetException("local '" + local.name() + "' of repeat " + getNodeId()
        + " is read-only");
  }
}
