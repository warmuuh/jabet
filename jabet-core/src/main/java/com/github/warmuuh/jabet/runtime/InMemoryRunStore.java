package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * {@link RunStore} in this JVM; several runtimes sharing one instance behave like several pods. Its
 * {@link Clock} measures leases and when runs finished (for {@link #deleteFinishedRuns}).
 */
public final class InMemoryRunStore implements RunStore {

  private record Entry(StoredRun run, String owner, Instant leaseUntil, Instant updatedAt) {
    Entry(StoredRun run, String owner, Instant leaseUntil) {
      this(run, owner, leaseUntil, null);
    }
  }

  private final Map<RunId, Entry> runs = new LinkedHashMap<>();
  private final Map<RunId, List<StoredEvent>> events = new HashMap<>();
  private final List<RunEventListener> listeners = new CopyOnWriteArrayList<>();
  private final Clock clock;
  private long nextEventId = 1;

  public InMemoryRunStore() {
    this(Clock.systemUTC());
  }

  public InMemoryRunStore(Clock clock) {
    this.clock = clock;
  }

  @Override
  public synchronized void create(StoredRun run, String owner, Duration lease) {
    Instant leaseUntil = clock.instant().plus(lease);
    if (runs.containsKey(run.runId())) {
      throw new JabetException("run " + run.runId() + " already exists");
    }
    runs.put(run.runId(), new Entry(run, owner, leaseUntil, clock.instant()));
  }

  @Override
  public synchronized Optional<StoredRun> load(RunId runId) {
    return Optional.ofNullable(runs.get(runId)).map(Entry::run);
  }

  @Override
  public long save(RunId runId, long expectedVersion, String owner, String state,
      String blackboard, RunStatus status, Duration lease, Collection<Long> consumedEventIds) {
    long version = saveLocked(runId, expectedVersion, owner, state, blackboard, status, lease,
        consumedEventIds);
    if (status != RunStatus.ACTIVE) {
      listeners.forEach(listener -> listener.runFinished(runId)); // outside the lock
    }
    return version;
  }

  private synchronized long saveLocked(RunId runId, long expectedVersion, String owner, String state,
      String blackboard, RunStatus status, Duration lease, Collection<Long> consumedEventIds) {
    Instant leaseUntil = clock.instant().plus(lease);
    Entry entry = runs.get(runId);
    if (entry == null || entry.run().version() != expectedVersion
        || !Objects.equals(entry.owner(), owner)) {
      throw new RunConflictException("run " + runId + " was changed or taken over");
    }
    long version = expectedVersion + 1;
    StoredRun saved = new StoredRun(runId, entry.run().tree(), state, blackboard, version, status);
    boolean active = status == RunStatus.ACTIVE;
    runs.put(runId, new Entry(saved, active ? owner : null, active ? leaseUntil : null, clock.instant()));
    List<StoredEvent> pending = events.get(runId);
    if (pending != null) {
      pending.removeIf(event -> consumedEventIds.contains(event.id()));
    }
    return version;
  }

  @Override
  public synchronized boolean tryAcquire(RunId runId, String owner, Duration lease) {
    Instant now = clock.instant();
    Instant leaseUntil = now.plus(lease);
    Entry entry = runs.get(runId);
    if (entry == null || entry.run().status() != RunStatus.ACTIVE) {
      return false;
    }
    if (!isFree(entry, now) && !owner.equals(entry.owner())) {
      return false;
    }
    runs.put(runId, new Entry(entry.run(), owner, leaseUntil, entry.updatedAt()));
    return true;
  }

  @Override
  public void release(RunId runId, String owner) {
    synchronized (this) {
      Entry entry = runs.get(runId);
      if (entry == null || !owner.equals(entry.owner())) {
        return;
      }
      runs.put(runId, new Entry(entry.run(), null, null, entry.updatedAt()));
    }
    listeners.forEach(listener -> listener.leaseReleased(runId)); // outside the lock
  }

  @Override
  public synchronized List<RunId> findTakeoverCandidates(Collection<TreeRef> trees, int limit) {
    Instant now = clock.instant();
    return runs.values().stream()
        .filter(entry -> entry.run().status() == RunStatus.ACTIVE && isFree(entry, now))
        .filter(entry -> trees.contains(entry.run().tree()))
        .map(entry -> entry.run().runId())
        .limit(limit)
        .toList();
  }

  @Override
  public synchronized Map<TreeRef, Long> countActiveRuns() {
    return runs.values().stream()
        .filter(entry -> entry.run().status() == RunStatus.ACTIVE)
        .collect(Collectors.groupingBy(entry -> entry.run().tree(), Collectors.counting()));
  }

  @Override
  public synchronized Map<TreeRef, Long> countUnownedRuns() {
    Instant now = clock.instant();
    return runs.values().stream()
        .filter(entry -> entry.run().status() == RunStatus.ACTIVE && isFree(entry, now))
        .collect(Collectors.groupingBy(entry -> entry.run().tree(), Collectors.counting()));
  }

  @Override
  public boolean appendEvent(RunId runId, String encodedEvent) {
    synchronized (this) {
      Entry entry = runs.get(runId);
      if (entry == null || entry.run().status() != RunStatus.ACTIVE) {
        return false;
      }
      events.computeIfAbsent(runId, id -> new ArrayList<>())
          .add(new StoredEvent(nextEventId++, encodedEvent));
    }
    listeners.forEach(listener -> listener.eventAppended(runId)); // outside the lock
    return true;
  }

  @Override
  public synchronized List<StoredEvent> pendingEvents(RunId runId) {
    return List.copyOf(events.getOrDefault(runId, List.of()));
  }

  @Override
  public synchronized int deleteFinishedRuns(Duration retention) {
    Instant cutoff = clock.instant().minus(retention);
    List<RunId> finished = runs.values().stream()
        .filter(entry -> entry.run().status() != RunStatus.ACTIVE && !entry.updatedAt().isAfter(cutoff))
        .map(entry -> entry.run().runId())
        .toList();
    finished.forEach(runId -> {
      runs.remove(runId);
      events.remove(runId);
    });
    return finished.size();
  }

  @Override
  public void addEventListener(RunEventListener listener) {
    listeners.add(listener);
  }

  @Override
  public void removeEventListener(RunEventListener listener) {
    listeners.remove(listener);
  }

  private static boolean isFree(Entry entry, Instant now) {
    return entry.owner() == null || entry.leaseUntil() == null || !entry.leaseUntil().isAfter(now);
  }
}
