package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.exception.RunConflictException;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * Persists runs and decides which runtime (pod) owns a run: only the holder of a run's lease ticks
 * it. A lease expires at {@code leaseUntil}; afterwards any runtime may take the run over.
 */
public interface RunStore {

  /** Stores a new run with version 0, leased to {@code owner}. */
  void create(StoredRun run, String owner, Instant leaseUntil);

  Optional<StoredRun> load(RunId runId);

  /**
   * Saves a new state if the run still has {@code expectedVersion} and {@code owner} holds the lease,
   * and extends the lease. A terminal status ends the lease.
   *
   * @return the new version
   * @throws RunConflictException if the version or the lease owner doesn't match
   */
  long save(RunId runId, long expectedVersion, String owner, String state, String blackboard,
      RunStatus status, Instant leaseUntil) throws RunConflictException;

  /**
   * Takes the lease of an active run if it is free, expired or already held by {@code owner}.
   *
   * @return whether {@code owner} holds the lease now
   */
  boolean tryAcquire(RunId runId, String owner, Instant now, Instant leaseUntil);

  /** Gives up the lease so that another runtime can take the run over right away. */
  void release(RunId runId, String owner);

  /** Active runs whose lease is free or expired at {@code now}. */
  List<RunId> findTakeoverCandidates(Instant now, int limit);
}
