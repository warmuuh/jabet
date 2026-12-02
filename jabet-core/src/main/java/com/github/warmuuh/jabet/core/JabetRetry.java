package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetRetry.RetryMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;

/**
 * Runs the child up to {@code maxAttempts} times until it succeeds. The child's subtree is reset
 * between attempts. Fails if the last attempt fails, or at once if the {@link RetryPolicy} doesn't
 * retry the attempt's error. Without backoff, retries happen within the same tick unless the child
 * returns RUNNING; with backoff, the node is RUNNING until the next attempt is due and asks the
 * runtime to wake it up then.
 */
public final class JabetRetry<BB> extends JabetDecorator<BB, RetryMemory> {

  /**
   * @param attempt the 0-based number of the attempt in progress (or waited for)
   * @param retryAt when the next attempt starts; null while an attempt is running
   * @param failuresBefore {@link TreeState#failureCount()} when the running attempt started, to
   *     find the attempt's own failure
   */
  public record RetryMemory(int attempt, Instant retryAt, long failuresBefore) implements NodeMemory {

    public RetryMemory(int attempt) {
      this(attempt, null, 0);
    }
  }

  private final RetryPolicy policy;
  private final Clock clock;

  public JabetRetry(NodeId nodeId, int maxAttempts, JabetNode<BB, ?> child) {
    this(nodeId, RetryPolicy.attempts(maxAttempts), Clock.systemUTC(), child);
  }

  public JabetRetry(NodeId nodeId, RetryPolicy policy, Clock clock, JabetNode<BB, ?> child) {
    super(nodeId, new RetryMemory(0), child);
    if (policy.maxAttempts() < 1) {
      throw new JabetException("retry " + nodeId + " needs at least 1 attempt, got " + policy.maxAttempts());
    }
    this.policy = policy;
    this.clock = clock;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    RetryMemory memory = getMemory(treeState);
    int attempt = memory.attempt();
    long failuresBefore = memory.failuresBefore();
    if (memory.retryAt() != null) {
      if (clock.instant().isBefore(memory.retryAt())) {
        treeState.requestWakeUpAt(memory.retryAt());
        return TickResult.RUNNING;
      }
      failuresBefore = treeState.failureCount();
    } else if (!hasMemory(treeState)) {
      failuresBefore = treeState.failureCount();
    }
    while (true) {
      TickResult result = child.onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new RetryMemory(attempt, null, failuresBefore));
        return TickResult.RUNNING;
      }
      Optional<Failure> failure = treeState.failureSince(failuresBefore);
      if (result == TickResult.SUCCESS || attempt + 1 >= policy.maxAttempts()
          || !policy.shouldRetry(failure)) {
        resetMemory(treeState);
        return result;
      }
      child.reset(treeState);
      attempt++;
      Duration delay = policy.backoff().delay(attempt);
      if (delay.isPositive()) {
        Instant retryAt = clock.instant().plus(delay);
        setMemory(treeState, new RetryMemory(attempt, retryAt, 0));
        treeState.requestWakeUpAt(retryAt);
        return TickResult.RUNNING;
      }
      failuresBefore = treeState.failureCount();
    }
  }
}
