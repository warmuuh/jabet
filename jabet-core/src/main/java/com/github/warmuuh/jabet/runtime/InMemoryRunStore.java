package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.InMemoryPermits;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.RunConflictException;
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
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.Collectors;

/**
 * {@link RunStore} in this JVM; several runtimes sharing one instance behave like several pods. Its
 * {@link Clock} measures leases, when runs finished (for {@link #deleteFinishedRuns}) and pod
 * heartbeats. Semaphore slots live in an {@link InMemoryPermits}.
 */
public final class InMemoryRunStore implements RunStore {

  /** {@code parking} is null unless the run is parked. */
  private record Entry(StoredRun run, String owner, Instant leaseUntil, Instant updatedAt, Parking parking) {
    Entry(StoredRun run, String owner, Instant leaseUntil, Instant updatedAt) {
      this(run, owner, leaseUntil, updatedAt, null);
    }
  }

  private record Parking(Instant wakeAt, Set<TaskId> waitingTasks) {}

  private final Map<RunId, Entry> runs = new LinkedHashMap<>();
  private final Map<RunId, List<StoredEvent>> events = new HashMap<>();
  private final Map<String, LivePod> pods = new HashMap<>();
  private final List<RunEventListener> listeners = new CopyOnWriteArrayList<>();
  private final Clock clock;
  private final InMemoryPermits permits;
  private long nextEventId = 1;

  public InMemoryRunStore() {
    this(Clock.systemUTC());
  }

  public InMemoryRunStore(Clock clock) {
    this.clock = clock;
    this.permits = new InMemoryPermits(clock);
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
      List<RunId> granted;
      synchronized (this) {
        granted = appendGrants(permits.releaseAll(runId));
      }
      notifyAppended(granted); // outside the lock
      listeners.forEach(listener -> listener.runFinished(runId));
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
  public synchronized boolean park(RunId runId, String owner, Instant wakeAt, Set<TaskId> waitingTasks) {
    Entry entry = runs.get(runId);
    if (entry == null || entry.run().status() != RunStatus.ACTIVE || !owner.equals(entry.owner())
        || isFree(entry, clock.instant())) {
      return false;
    }
    runs.put(runId, new Entry(entry.run(), null, null, entry.updatedAt(),
        new Parking(wakeAt, Set.copyOf(waitingTasks))));
    return true;
  }

  @Override
  public synchronized List<ParkedRun> findParkedRuns(Collection<TreeRef> trees, int limit) {
    Instant now = clock.instant();
    return runs.values().stream()
        .filter(entry -> entry.parking() != null && entry.run().status() == RunStatus.ACTIVE)
        .filter(entry -> trees.contains(entry.run().tree()))
        .map(entry -> {
          Parking parking = entry.parking();
          RunId runId = entry.run().runId();
          boolean due = parking.wakeAt() != null && !parking.wakeAt().isAfter(now)
              || !events.getOrDefault(runId, List.of()).isEmpty();
          return new ParkedRun(runId, due, parking.waitingTasks());
        })
        .filter(parked -> parked.due() || !parked.waitingTasks().isEmpty())
        .sorted(Comparator.comparing(parked -> !parked.due()))
        .limit(limit)
        .toList();
  }

  @Override
  public synchronized List<RunId> findTakeoverCandidates(Collection<TreeRef> trees, int limit) {
    Instant now = clock.instant();
    return runs.values().stream()
        .filter(entry -> entry.run().status() == RunStatus.ACTIVE && isFree(entry, now))
        .filter(entry -> entry.parking() == null)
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
        .filter(entry -> entry.parking() == null)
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
  public List<RunId> deleteFinishedRuns(Duration retention) {
    List<RunId> finished;
    List<RunId> granted = new ArrayList<>();
    synchronized (this) {
      Instant cutoff = clock.instant().minus(retention);
      finished = runs.values().stream()
          .filter(entry -> entry.run().status() != RunStatus.ACTIVE && !entry.updatedAt().isAfter(cutoff))
          .map(entry -> entry.run().runId())
          .toList();
      finished.forEach(runId -> {
        runs.remove(runId);
        events.remove(runId);
        granted.addAll(appendGrants(permits.releaseAll(runId)));
      });
    }
    notifyAppended(granted);
    return finished;
  }

  @Override
  public PermitAcquisition acquirePermit(String name, String key, int limit, RunId runId, NodeId nodeId) {
    InMemoryPermits.Outcome outcome;
    List<RunId> granted;
    synchronized (this) {
      outcome = permits.acquire(name, key, limit, runId, nodeId);
      granted = appendGrants(outcome.granted());
    }
    notifyAppended(granted);
    return outcome.acquisition();
  }

  @Override
  public void releasePermit(String name, String key, RunId runId, NodeId nodeId) {
    List<RunId> granted;
    synchronized (this) {
      granted = appendGrants(permits.release(name, key, runId, nodeId));
    }
    notifyAppended(granted);
  }

  @Override
  public List<PermitStatus> permitStatus(String name) {
    return permits.status(name);
  }

  @Override
  public Map<String, PermitCount> countPermits() {
    return permits.counts();
  }

  /** Appends {@link #PERMIT_GRANTED} to the active runs among {@code runIds}; call with the lock held. */
  private List<RunId> appendGrants(List<RunId> runIds) {
    List<RunId> appended = new ArrayList<>();
    for (RunId runId : runIds) {
      Entry entry = runs.get(runId);
      if (entry != null && entry.run().status() == RunStatus.ACTIVE) {
        events.computeIfAbsent(runId, id -> new ArrayList<>())
            .add(new StoredEvent(nextEventId++, PERMIT_GRANTED));
        appended.add(runId);
      }
    }
    return appended;
  }

  private void notifyAppended(List<RunId> runIds) {
    runIds.forEach(runId -> listeners.forEach(listener -> listener.eventAppended(runId)));
  }

  @Override
  public synchronized void heartbeat(String owner, Set<TreeRef> trees, Duration podTimeout) {
    Instant now = clock.instant();
    pods.put(owner, new LivePod(owner, trees, now));
    pods.values().removeIf(pod -> !pod.owner().equals(owner) && !isLive(pod, now, podTimeout));
  }

  @Override
  public synchronized void removePod(String owner) {
    pods.remove(owner);
  }

  @Override
  public synchronized List<LivePod> livePods(Duration podTimeout) {
    Instant now = clock.instant();
    return pods.values().stream().filter(pod -> isLive(pod, now, podTimeout)).toList();
  }

  private static boolean isLive(LivePod pod, Instant now, Duration podTimeout) {
    return pod.lastSeen().isAfter(now.minus(podTimeout));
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
