package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetCooldown.CooldownMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

/**
 * After the child finishes (with any result), fails without ticking the child until
 * {@code duration} has passed, e.g. to not poll Grafana or post to Slack more often than every
 * 30 seconds. Like {@link JabetOnce}, its memory outlives the terminal result and is only cleared
 * by a reset. Whenever it is ticked while cooling down, it asks the runtime to wake the run up when
 * the cooldown ends (via {@link TreeState#requestWakeUpAt}), so that a reactive parent re-ticks it
 * on time instead of after the next idle interval.
 */
public final class JabetCooldown<BB> extends JabetDecorator<BB, CooldownMemory> {

  /** {@code until} is null while the child is running or has never run. */
  public record CooldownMemory(Instant until) implements NodeMemory {}

  private final Duration duration;
  private final Clock clock;

  public JabetCooldown(NodeId nodeId, Duration duration, Clock clock, JabetNode<BB, ?> child) {
    super(nodeId, new CooldownMemory(null), child);
    if (duration.isNegative() || duration.isZero()) {
      throw new JabetException("cooldown " + nodeId + " needs a positive duration, got " + duration);
    }
    this.duration = duration;
    this.clock = clock;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    Instant until = getMemory(treeState).until();
    if (until != null) {
      if (clock.instant().isBefore(until)) {
        treeState.requestWakeUpAt(until);
        return TickResult.FAILURE;
      }
      resetMemory(treeState);
    }
    TickResult result = child.onTick(blackboard, treeState);
    if (result != TickResult.RUNNING) {
      Instant cooledDown = clock.instant().plus(duration);
      setMemory(treeState, new CooldownMemory(cooledDown));
      treeState.requestWakeUpAt(cooledDown);
    }
    return result;
  }

  @Override
  public void cancel(TreeState treeState) {
    child.cancel(treeState); // a running cooldown has no memory; a cooling one is not running
  }
}
