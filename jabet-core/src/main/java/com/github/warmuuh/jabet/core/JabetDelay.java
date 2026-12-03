package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetDelay.DelayMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

/**
 * Waits: RUNNING until {@code duration} has passed since its first tick, then SUCCESS, e.g. "wait a
 * minute, then post a heartbeat". The due time is kept in its memory (an absolute instant, so the
 * wait survives a takeover), and every tick before it asks the runtime to wake the run up then
 * (via {@link TreeState#requestWakeUpAt}). Unlike {@link JabetCooldown} it is a step of its own,
 * not a guard.
 */
public final class JabetDelay<BB> extends JabetAbstractNode<BB, DelayMemory> {

  /** {@code until} is null before the first tick. */
  public record DelayMemory(Instant until) implements NodeMemory {}

  private final Duration duration;
  private final Clock clock;

  public JabetDelay(NodeId nodeId, Duration duration, Clock clock) {
    super(nodeId, new DelayMemory(null));
    if (duration.isNegative() || duration.isZero()) {
      throw new JabetException("delay " + nodeId + " needs a positive duration, got " + duration);
    }
    this.duration = duration;
    this.clock = clock;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    Instant now = clock.instant();
    Instant until = getMemory(treeState).until();
    if (until == null) {
      until = now.plus(duration);
      setMemory(treeState, new DelayMemory(until));
    }
    if (now.isBefore(until)) {
      treeState.requestWakeUpAt(until);
      return TickResult.RUNNING;
    }
    resetMemory(treeState);
    return TickResult.SUCCESS;
  }

  @Override
  public void cancel(TreeState treeState) {
    resetMemory(treeState); // no work to stop; a delay that isn't running has no memory
  }

  @Override
  public void reset(TreeState treeState) {
    resetMemory(treeState);
  }
}
