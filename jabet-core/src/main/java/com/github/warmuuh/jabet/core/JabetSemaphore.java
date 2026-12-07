package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetSemaphore.SemaphoreMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import com.github.warmuuh.jabet.exception.PermitTimeoutException;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.PermitAcquisition;
import io.micrometer.core.instrument.MeterRegistry;
import java.io.Serializable;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Holds a slot of one or more semaphores ({@link Permit}s) while its child runs: at most
 * {@code limit} runs per semaphore name and key run the child at the same time.
 *
 * <ul>
 *   <li><b>Acquire:</b> keys and limits are read once, when the node starts, and the permits are
 *       taken one by one, sorted by {@code (name, key)}, so trees that list them in different orders
 *       can't deadlock. Slots already taken stay held while the node waits for the next one. A
 *       waiting node returns {@code RUNNING} and waits for the {@code PERMIT_GRANTED} event the store
 *       appends when a slot is handed to it (FIFO per key), so the run can be unloaded meanwhile.</li>
 *   <li><b>Release</b> on every path: after the body finished (the node returns the body's result
 *       once all slots are freed), and on cancel. The run's end (finished, failed, cancelled,
 *       deleted) releases everything the run still holds in the store as well.</li>
 *   <li><b>Acquire timeout</b> (per permit): measured from when the node started to wait for that
 *       permit; then the node frees its slots and fails with a recorded
 *       {@link PermitTimeoutException}.</li>
 *   <li><b>Resume:</b> on its first tick after the run was loaded, the node acquires the slots
 *       it holds once more, as the saved state may claim a slot the store no longer gives it. If a
 *       slot is lost, the limit wins: the node cancels the body, frees the later slots, waits for
 *       the lost one again (with a new acquire timeout) and then starts the body from scratch;
 *       {@code jabet.permit.lost} counts this.</li>
 *   <li><b>Store errors</b> are transient: the node stays {@code RUNNING} and tries again after
 *       {@link #STORE_RETRY}. A release that fails on cancel is left to the run's end.</li>
 * </ul>
 *
 * <p>The holder is the node in the run ({@code runId}, {@code nodeId}): after a takeover the new
 * owner gets the same slots. A nested semaphore on the same key in the same run takes a second slot.
 */
public final class JabetSemaphore<BB> extends JabetDecorator<BB, SemaphoreMemory> {

  /** Delay before the node tries again after the store failed. */
  static final Duration STORE_RETRY = Duration.ofSeconds(1);

  /** A permit with its key and limit read from the blackboard; {@code index} in the node's permits. */
  public record ResolvedPermit(int index, String name, String key, int limit) implements Serializable {}

  /**
   * @param permits sorted by name and key
   * @param acquired number of permits held; the body runs once all are
   * @param waitingSince when the node started to wait for {@code permits[acquired]}, or null
   * @param deadline end of that permit's acquire timeout, or null
   * @param position the place in the queue as of the last acquire, while waiting
   * @param bodyResult the result to return once the slots are released, while releasing
   * @param failure the failure to record once the slots are released (acquire timeout), or null
   */
  public record SemaphoreMemory(List<ResolvedPermit> permits, int acquired, Instant waitingSince,
      Instant deadline, int position, TickResult bodyResult, Failure failure) implements NodeMemory {

    public SemaphoreMemory {
      permits = permits == null ? null : List.copyOf(permits);
    }

    /** The permit the node waits for, or null if it doesn't wait. */
    public ResolvedPermit waitingFor() {
      return waitingSince == null ? null : permits.get(acquired);
    }

    @Override
    public String toString() {
      ResolvedPermit waiting = waitingFor();
      if (waiting != null) {
        return "waiting for slot " + waiting.name() + "=" + waiting.key() + ", position " + position;
      }
      return bodyResult != null ? "releasing slots" : "holding " + acquired + " slot(s)";
    }

    SemaphoreMemory acquiredOne() {
      return new SemaphoreMemory(permits, acquired + 1, null, null, 0, null, null);
    }

    SemaphoreMemory waiting(Instant since, Instant deadline, int position) {
      return new SemaphoreMemory(permits, acquired, since, deadline, position, null, null);
    }

    SemaphoreMemory releasing(TickResult result, Failure failure) {
      return new SemaphoreMemory(permits, acquired, waitingSince, deadline, position, result, failure);
    }

    /** The permits the node holds or waits for. */
    List<ResolvedPermit> taken() {
      return permits.subList(0, Math.min(acquired + 1, permits.size()));
    }
  }

  private final List<Permit<BB>> permits;
  private final Clock clock;
  private final MeterRegistry meterRegistry;

  public JabetSemaphore(NodeId nodeId, List<Permit<BB>> permits, Clock clock,
      MeterRegistry meterRegistry, JabetNode<BB, ?> child) {
    super(nodeId, new SemaphoreMemory(null, 0, null, null, 0, null, null), child);
    if (permits == null || permits.isEmpty()) {
      throw new JabetException("semaphore " + nodeId + " needs at least one permit");
    }
    this.permits = List.copyOf(permits);
    this.clock = clock;
    this.meterRegistry = meterRegistry;
  }

  /** The permits as declared (not sorted). */
  public List<Permit<BB>> getPermits() {
    return permits;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    Instant now = clock.instant();
    SemaphoreMemory memory;
    if (hasMemory(treeState)) {
      memory = getMemory(treeState);
    } else {
      try {
        memory = new SemaphoreMemory(resolve(blackboard), 0, null, null, 0, null, null);
      } catch (Exception e) {
        return fail(treeState, e);
      }
      treeState.markPermitsChecked(getNodeId()); // it takes its slots now
    }
    if (memory.bodyResult() != null) {
      return release(memory, treeState, now);
    }
    if (!treeState.permitsChecked(getNodeId())) {
      boolean lost;
      try {
        lost = checkHeld(memory, treeState, now);
      } catch (RuntimeException e) {
        return retryLater(memory, treeState, now); // checks again on the next tick
      }
      treeState.markPermitsChecked(getNodeId());
      if (lost) {
        return TickResult.RUNNING; // waits for the lost slot again
      }
    }
    while (memory.acquired() < memory.permits().size()) {
      ResolvedPermit permit = memory.permits().get(memory.acquired());
      PermitAcquisition acquisition;
      try {
        acquisition = treeState.permits().acquire(permit.name(), permit.key(), permit.limit(),
            treeState.runId(), getNodeId());
      } catch (RuntimeException e) {
        return retryLater(memory, treeState, now); // store errors are transient
      }
      if (acquisition instanceof PermitAcquisition.Waiting waiting) {
        Instant since = memory.waitingSince() != null ? memory.waitingSince() : now;
        Duration timeout = permits.get(permit.index()).acquireTimeout();
        Instant deadline = timeout == null ? null : since.plus(timeout);
        if (deadline != null && !now.isBefore(deadline)) {
          Failure failure = Failure.of(getNodeId(), new PermitTimeoutException(
              "no slot of " + permit.name() + "=" + permit.key() + " within " + timeout));
          return release(memory.releasing(TickResult.FAILURE, failure), treeState, now);
        }
        setMemory(treeState, memory.waiting(since, deadline, waiting.position()));
        if (deadline != null) {
          treeState.requestWakeUpAt(deadline);
        }
        return TickResult.RUNNING;
      }
      recordWait(permit, memory.waitingSince() == null ? Duration.ZERO
          : Duration.between(memory.waitingSince(), now), treeState);
      memory = memory.acquiredOne();
    }
    TickResult result = child.onTick(blackboard, treeState);
    if (result == TickResult.RUNNING) {
      setMemory(treeState, memory);
      return TickResult.RUNNING;
    }
    return release(memory.releasing(result, null), treeState, now);
  }

  /**
   * Checks after a load that the node still holds the slots its memory says it holds (acquire is
   * idempotent). A slot can be lost under a saved state, e.g. when the run was cancelled locally or
   * crashed after its body released but before the terminal save. On the first lost slot the node
   * cancels the body if it ran, frees the later slots (so permits stay taken in sorted order) and
   * waits for the lost one again; the body starts from scratch once it has all slots.
   *
   * @return whether a slot was lost; the memory is updated then
   */
  private boolean checkHeld(SemaphoreMemory memory, TreeState treeState, Instant now) {
    List<ResolvedPermit> sorted = memory.permits();
    for (int i = 0; i < memory.acquired(); i++) {
      ResolvedPermit permit = sorted.get(i);
      PermitAcquisition acquisition = treeState.permits().acquire(permit.name(), permit.key(),
          permit.limit(), treeState.runId(), getNodeId());
      if (acquisition instanceof PermitAcquisition.Waiting waiting) {
        List<ResolvedPermit> taken = memory.taken();
        for (ResolvedPermit later : taken.subList(i + 1, taken.size())) {
          treeState.permits().release(later.name(), later.key(), treeState.runId(), getNodeId());
        }
        if (memory.acquired() == sorted.size()) {
          child.cancel(treeState);
        }
        Duration timeout = permits.get(permit.index()).acquireTimeout();
        Instant deadline = timeout == null ? null : now.plus(timeout);
        setMemory(treeState, new SemaphoreMemory(sorted, i, null, null, 0, null, null)
            .waiting(now, deadline, waiting.position()));
        if (deadline != null) {
          treeState.requestWakeUpAt(deadline);
        }
        meterRegistry.counter(JabetMetrics.PERMIT_LOST, JabetMetrics.treeTags(treeState.tree())
            .and(JabetMetrics.TAG_NAME, permit.name())).increment();
        return true;
      }
    }
    return false;
  }

  private List<ResolvedPermit> resolve(BB blackboard) {
    List<ResolvedPermit> resolved = new ArrayList<>();
    for (int i = 0; i < permits.size(); i++) {
      Permit<BB> permit = permits.get(i);
      String key = permit.keyOf(blackboard);
      if (key == null) {
        throw new JabetExecutionException("semaphore " + getNodeId() + ": the key of permit "
            + permit.name() + " is null");
      }
      int limit = permit.limitOf(blackboard);
      if (limit < 1) {
        throw new JabetExecutionException("semaphore " + getNodeId() + ": permit " + permit.name()
            + " needs a limit of at least 1, got " + limit);
      }
      resolved.add(new ResolvedPermit(i, permit.name(), key, limit));
    }
    resolved.sort(Comparator.comparing(ResolvedPermit::name).thenComparing(ResolvedPermit::key));
    return resolved;
  }

  /** Frees all slots, then returns the body's result (or records the pending failure). */
  private TickResult release(SemaphoreMemory memory, TreeState treeState, Instant now) {
    try {
      releaseAll(memory, treeState);
    } catch (RuntimeException e) {
      return retryLater(memory, treeState, now);
    }
    resetMemory(treeState);
    return memory.failure() != null ? fail(treeState, memory.failure()) : memory.bodyResult();
  }

  private void releaseAll(SemaphoreMemory memory, TreeState treeState) {
    for (ResolvedPermit permit : memory.taken()) {
      treeState.permits().release(permit.name(), permit.key(), treeState.runId(), getNodeId());
    }
  }

  private TickResult retryLater(SemaphoreMemory memory, TreeState treeState, Instant now) {
    setMemory(treeState, memory);
    treeState.requestWakeUpAt(now.plus(STORE_RETRY));
    return TickResult.RUNNING;
  }

  private void recordWait(ResolvedPermit permit, Duration waited, TreeState treeState) {
    meterRegistry.timer(JabetMetrics.PERMIT_WAIT, JabetMetrics.treeTags(treeState.tree())
        .and(JabetMetrics.TAG_NAME, permit.name())).record(waited);
  }

  @Override
  public void cancel(TreeState treeState) {
    if (!hasMemory(treeState)) {
      return; // not running
    }
    SemaphoreMemory memory = getMemory(treeState);
    if (memory.bodyResult() == null && memory.acquired() == memory.permits().size()) {
      child.cancel(treeState);
    }
    resetMemory(treeState);
    try {
      releaseAll(memory, treeState);
    } catch (RuntimeException e) {
      // cancel can't wait or retry: the slots are released when the run ends
    }
  }
}
