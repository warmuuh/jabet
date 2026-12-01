package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetRetry.RetryMemory;
import com.github.warmuuh.jabet.exception.JabetException;

/**
 * Runs the child up to {@code maxAttempts} times until it succeeds. The child's subtree is reset
 * between attempts. Fails if the last attempt fails. Retries happen within the same tick unless
 * the child returns RUNNING.
 */
public final class JabetRetry<BB> extends JabetDecorator<BB, RetryMemory> {

  /** {@code attempt} is the 0-based number of the attempt currently in progress. */
  public record RetryMemory(int attempt) implements NodeMemory {}

  private final int maxAttempts;

  public JabetRetry(NodeId nodeId, int maxAttempts, JabetNode<BB, ?> child) {
    super(nodeId, new RetryMemory(0), child);
    if (maxAttempts < 1) {
      throw new JabetException("retry " + nodeId + " needs at least 1 attempt, got " + maxAttempts);
    }
    this.maxAttempts = maxAttempts;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    int attempt = getMemory(treeState).attempt();
    while (true) {
      TickResult result = child.onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new RetryMemory(attempt));
        return TickResult.RUNNING;
      }
      if (result == TickResult.SUCCESS || attempt + 1 >= maxAttempts) {
        resetMemory(treeState);
        return result;
      }
      child.reset(treeState);
      attempt++;
    }
  }
}
