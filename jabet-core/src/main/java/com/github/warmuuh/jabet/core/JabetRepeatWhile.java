package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetRepeatWhile.RepeatWhileMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.function.BiPredicate;

/**
 * Runs the child as long as {@code condition} holds, checked before every iteration (so possibly
 * zero times). Succeeds as soon as the condition is false, fails if the child fails, the condition
 * throws, or the condition still holds after {@code maxIterations} iterations. The bound keeps a
 * loop whose child finishes synchronously from spinning forever inside one tick.
 *
 * <p>Like {@link JabetRepeat}, iterations happen within the same tick unless the child returns
 * RUNNING; a running iteration is resumed on the next tick without checking the condition again.
 * The child's subtree is reset between iterations. The condition gets the number of iterations
 * that already ran (0 before the first one).
 */
public final class JabetRepeatWhile<BB> extends JabetDecorator<BB, RepeatWhileMemory> {

  /** {@code iteration} is the 0-based number of the iteration that is running. */
  public record RepeatWhileMemory(int iteration) implements NodeMemory {}

  private final BiPredicate<BB, Integer> condition;
  private final int maxIterations;

  public JabetRepeatWhile(NodeId nodeId, BiPredicate<BB, Integer> condition, int maxIterations,
      JabetNode<BB, ?> child) {
    super(nodeId, new RepeatWhileMemory(0), child);
    if (maxIterations < 1) {
      throw new JabetException(
          "repeatWhile " + nodeId + " needs at least 1 iteration, got " + maxIterations);
    }
    this.condition = condition;
    this.maxIterations = maxIterations;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    boolean resuming = hasMemory(treeState);
    int iteration = getMemory(treeState).iteration();
    while (true) {
      if (!resuming) {
        TickResult check = check(blackboard, iteration, treeState);
        if (check != null) {
          resetMemory(treeState);
          return check;
        }
        if (iteration > 0) {
          child.reset(treeState);
        }
      }
      resuming = false;
      TickResult result = child.onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new RepeatWhileMemory(iteration));
        return TickResult.RUNNING;
      }
      if (result == TickResult.FAILURE) {
        resetMemory(treeState);
        return TickResult.FAILURE;
      }
      iteration++;
    }
  }

  /** The loop's result if it ends before {@code iteration}, {@code null} to run it. */
  private TickResult check(BB blackboard, int iteration, TreeState treeState) {
    try {
      if (!condition.test(blackboard, iteration)) {
        return TickResult.SUCCESS;
      }
    } catch (Exception e) {
      return fail(treeState, e);
    }
    return iteration >= maxIterations ? TickResult.FAILURE : null;
  }
}
