package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetTimeout.TimeoutMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * Fails and cancels the child if it is still running after {@code duration}, counted from the first
 * tick. The deadline is only checked when the node is ticked; the node asks the tick loop to wake
 * up at the deadline via {@link TreeState#requestWakeUpAt}.
 */
public final class JabetTimeout<BB> extends JabetDecorator<BB, TimeoutMemory> {

  public record TimeoutMemory(Instant deadline) implements NodeMemory {}

  private final Duration duration;
  private final Clock clock;

  public JabetTimeout(NodeId nodeId, Duration duration, Clock clock, JabetNode<BB, ?> child) {
    super(nodeId, new TimeoutMemory(null), child);
    if (duration.isNegative() || duration.isZero()) {
      throw new JabetException("timeout " + nodeId + " needs a positive duration, got " + duration);
    }
    this.duration = duration;
    this.clock = clock;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    Instant now = clock.instant();
    Instant deadline = getMemory(treeState).deadline();
    if (deadline == null) {
      deadline = now.plus(duration);
    } else if (!now.isBefore(deadline)) {
      cancel(treeState);
      return TickResult.FAILURE;
    }

    TickResult result = child.onTick(blackboard, treeState);
    if (result == TickResult.RUNNING) {
      setMemory(treeState, new TimeoutMemory(deadline));
      treeState.requestWakeUpAt(deadline);
    } else {
      resetMemory(treeState);
    }
    return result;
  }
}
