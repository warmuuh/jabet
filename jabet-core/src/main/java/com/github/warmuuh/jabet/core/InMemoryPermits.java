package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.spi.PermitAcquisition;
import com.github.warmuuh.jabet.spi.PermitCount;
import com.github.warmuuh.jabet.spi.PermitHolder;
import com.github.warmuuh.jabet.spi.PermitStatus;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Semaphore slots in this JVM, with the semantics of
 * {@link com.github.warmuuh.jabet.spi.RunStore#acquirePermit}: FIFO queue per key, a released slot
 * goes straight to the oldest waiter. Thread-safe. Used by the {@code InMemoryRunStore}, by runtimes
 * without persistence and as default of a {@link TreeState} that is ticked without runtime.
 *
 * <p>Methods that hand slots to waiters report the runs that got one, so that the caller can wake
 * them (the store with a {@code PERMIT_GRANTED} event, a runtime directly).
 */
public final class InMemoryPermits {

  /** Result of {@link #acquire}: the caller's outcome and the runs that got a slot handed over. */
  public record Outcome(PermitAcquisition acquisition, List<RunId> granted) {}

  private record Key(String name, String key) {}

  private record Holder(RunId runId, NodeId nodeId) {}

  private static final class Slots {
    int limit;
    final Map<Holder, Instant> holders = new LinkedHashMap<>();
    final Map<Holder, Instant> waiters = new LinkedHashMap<>(); // insertion order = FIFO
  }

  private final Clock clock;
  private final Map<Key, Slots> slots = new HashMap<>();

  public InMemoryPermits() {
    this(Clock.systemUTC());
  }

  public InMemoryPermits(Clock clock) {
    this.clock = clock;
  }

  /** A {@link Permits} handle that calls {@code onGranted} (outside the lock) for every handoff. */
  public Permits handle(Consumer<RunId> onGranted) {
    return new Permits() {
      @Override
      public PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
        Outcome outcome = InMemoryPermits.this.acquire(name, key, limit, runId, nodeId);
        outcome.granted().forEach(onGranted);
        return outcome.acquisition();
      }

      @Override
      public void release(String name, String key, RunId runId, NodeId nodeId) {
        InMemoryPermits.this.release(name, key, runId, nodeId).forEach(onGranted);
      }
    };
  }

  public synchronized Outcome acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
    Slots entry = slots.computeIfAbsent(new Key(name, key), k -> new Slots());
    entry.limit = limit;
    Holder holder = new Holder(runId, nodeId);
    List<RunId> granted = promote(entry, holder);
    if (entry.holders.containsKey(holder)) {
      return new Outcome(PermitAcquisition.granted(), granted);
    }
    if (!entry.waiters.containsKey(holder)) {
      if (entry.waiters.isEmpty() && entry.holders.size() < limit) {
        entry.holders.put(holder, clock.instant());
        return new Outcome(PermitAcquisition.granted(), granted);
      }
      entry.waiters.put(holder, clock.instant());
    }
    return new Outcome(PermitAcquisition.waiting(position(entry, holder)), granted);
  }

  /** @return the runs that got the freed slot */
  public synchronized List<RunId> release(String name, String key, RunId runId, NodeId nodeId) {
    Key k = new Key(name, key);
    Slots entry = slots.get(k);
    if (entry == null) {
      return List.of();
    }
    Holder holder = new Holder(runId, nodeId);
    entry.holders.remove(holder);
    entry.waiters.remove(holder);
    return promoteAndClean(k, entry);
  }

  /** Releases everything the run holds or waits for, e.g. when it ended. */
  public synchronized List<RunId> releaseAll(RunId runId) {
    List<RunId> granted = new ArrayList<>();
    new ArrayList<>(slots.entrySet()).forEach(e -> {
      Slots entry = e.getValue();
      boolean removed = entry.holders.keySet().removeIf(holder -> holder.runId().equals(runId));
      removed |= entry.waiters.keySet().removeIf(holder -> holder.runId().equals(runId));
      if (removed) {
        granted.addAll(promoteAndClean(e.getKey(), entry));
      }
    });
    return granted;
  }

  public synchronized List<PermitStatus> status(String name) {
    return slots.entrySet().stream()
        .filter(e -> e.getKey().name().equals(name))
        .map(e -> new PermitStatus(name, e.getKey().key(), e.getValue().limit,
            holders(e.getValue().holders), holders(e.getValue().waiters)))
        .toList();
  }

  public synchronized Map<String, PermitCount> counts() {
    Map<String, PermitCount> counts = new HashMap<>();
    slots.forEach((k, entry) -> counts.merge(k.name(),
        new PermitCount(entry.holders.size(), entry.waiters.size()),
        (a, b) -> new PermitCount(a.held() + b.held(), a.waiting() + b.waiting())));
    return counts;
  }

  private List<RunId> promoteAndClean(Key k, Slots entry) {
    List<RunId> granted = promote(entry, null);
    if (entry.holders.isEmpty() && entry.waiters.isEmpty()) {
      slots.remove(k);
    }
    return granted;
  }

  /** Hands free slots to the oldest waiters; {@code caller} isn't reported (it learns it from its result). */
  private List<RunId> promote(Slots entry, Holder caller) {
    List<RunId> granted = new ArrayList<>();
    var it = entry.waiters.keySet().iterator();
    while (entry.holders.size() < entry.limit && it.hasNext()) {
      Holder next = it.next();
      it.remove();
      entry.holders.put(next, clock.instant());
      if (!next.equals(caller)) {
        granted.add(next.runId());
      }
    }
    return granted;
  }

  private static int position(Slots entry, Holder holder) {
    int position = 1;
    for (Holder waiter : entry.waiters.keySet()) {
      if (waiter.equals(holder)) {
        return position;
      }
      position++;
    }
    throw new IllegalStateException("not waiting: " + holder);
  }

  private static List<PermitHolder> holders(Map<Holder, Instant> holders) {
    return holders.entrySet().stream()
        .map(e -> new PermitHolder(e.getKey().runId(), e.getKey().nodeId(), e.getValue()))
        .toList();
  }
}
