package com.github.warmuuh.jabet.support;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.ParkedRun;
import com.github.warmuuh.jabet.spi.PermitAcquisition;
import com.github.warmuuh.jabet.spi.PermitCount;
import com.github.warmuuh.jabet.spi.PermitStatus;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskId;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Delegates to another store, but lets tests make saves and event reads fail, like a database outage. */
public final class FlakyRunStore implements RunStore {

  private final RunStore delegate;
  private final AtomicInteger failingSaves = new AtomicInteger();
  private final AtomicInteger failedSaves = new AtomicInteger();
  private final AtomicBoolean down = new AtomicBoolean();

  public FlakyRunStore(RunStore delegate) {
    this.delegate = delegate;
  }

  /** The next {@code count} saves fail. */
  public void failNextSaves(int count) {
    failingSaves.set(count);
  }

  /** Saves, loads, event reads, heartbeats and permit changes fail until {@code down(false)}. */
  public void down(boolean down) {
    this.down.set(down);
  }

  /** Number of saves that failed so far. */
  public int failedSaves() {
    return failedSaves.get();
  }

  @Override
  public long save(RunId runId, long expectedVersion, String owner, String state, String blackboard,
      RunStatus status, Duration lease, Collection<Long> consumedEvents) {
    if (down.get() || failingSaves.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
      failedSaves.incrementAndGet();
      throw new IllegalStateException("store unavailable");
    }
    return delegate.save(runId, expectedVersion, owner, state, blackboard, status, lease, consumedEvents);
  }

  @Override
  public List<StoredEvent> pendingEvents(RunId runId) {
    if (down.get()) {
      throw new IllegalStateException("store unavailable");
    }
    return delegate.pendingEvents(runId);
  }

  @Override
  public void create(StoredRun run, String owner, Duration lease) {
    delegate.create(run, owner, lease);
  }

  @Override
  public Optional<StoredRun> load(RunId runId) {
    if (down.get()) {
      throw new IllegalStateException("store unavailable");
    }
    return delegate.load(runId);
  }

  @Override
  public boolean tryAcquire(RunId runId, String owner, Duration lease) {
    return delegate.tryAcquire(runId, owner, lease);
  }

  @Override
  public void release(RunId runId, String owner) {
    delegate.release(runId, owner);
  }

  @Override
  public boolean park(RunId runId, String owner, Instant wakeAt, Set<TaskId> waitingTasks) {
    return delegate.park(runId, owner, wakeAt, waitingTasks);
  }

  @Override
  public List<RunId> findTakeoverCandidates(Collection<TreeRef> trees, int limit) {
    return delegate.findTakeoverCandidates(trees, limit);
  }

  @Override
  public List<ParkedRun> findParkedRuns(Collection<TreeRef> trees, int limit) {
    return delegate.findParkedRuns(trees, limit);
  }

  @Override
  public Map<TreeRef, Long> countActiveRuns() {
    return delegate.countActiveRuns();
  }

  @Override
  public Map<TreeRef, Long> countUnownedRuns() {
    return delegate.countUnownedRuns();
  }

  @Override
  public boolean appendEvent(RunId runId, String encodedEvent) {
    return delegate.appendEvent(runId, encodedEvent);
  }

  @Override
  public List<RunId> deleteFinishedRuns(Duration retention) {
    return delegate.deleteFinishedRuns(retention);
  }

  @Override
  public void heartbeat(String owner, Set<TreeRef> trees, Duration podTimeout) {
    if (down.get()) {
      throw new IllegalStateException("store unavailable");
    }
    delegate.heartbeat(owner, trees, podTimeout);
  }

  @Override
  public void removePod(String owner) {
    delegate.removePod(owner);
  }

  @Override
  public List<LivePod> livePods(Duration podTimeout) {
    return delegate.livePods(podTimeout);
  }

  @Override
  public PermitAcquisition acquirePermit(String name, String key, int limit, RunId runId, NodeId nodeId) {
    if (down.get()) {
      throw new IllegalStateException("store unavailable");
    }
    return delegate.acquirePermit(name, key, limit, runId, nodeId);
  }

  @Override
  public void releasePermit(String name, String key, RunId runId, NodeId nodeId) {
    if (down.get()) {
      throw new IllegalStateException("store unavailable");
    }
    delegate.releasePermit(name, key, runId, nodeId);
  }

  @Override
  public List<PermitStatus> permitStatus(String name) {
    return delegate.permitStatus(name);
  }

  @Override
  public Map<String, PermitCount> countPermits() {
    return delegate.countPermits();
  }

  @Override
  public void addEventListener(RunEventListener listener) {
    delegate.addEventListener(listener);
  }

  @Override
  public void removeEventListener(RunEventListener listener) {
    delegate.removeEventListener(listener);
  }
}
