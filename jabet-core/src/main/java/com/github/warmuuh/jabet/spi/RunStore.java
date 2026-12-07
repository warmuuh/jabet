package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.RunConflictException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Persists runs and decides which runtime (pod) owns a run: only the holder of a run's lease ticks
 * it. A lease lasts {@code lease} from when the store grants or renews it; afterwards any runtime may
 * take the run over. Lease times are measured with the store's own time (e.g. the database clock),
 * so pods with skewed clocks still agree on who owns a run.
 *
 * <p>It also queues events signalled to runs: any pod appends them, the owner reads them with
 * {@link #pendingEvents} and deletes them atomically with the save that contains them.
 *
 * <p>Runs that only wait can be <em>parked</em> ({@link #park}): saved and without owner, but not up
 * for takeover. Runtimes load them again when something happens to them; {@link #findParkedRuns}
 * is the fallback for notifications that got lost or reached no pod that cares.
 *
 * <p>Finally it keeps a registry of live pods ({@link #heartbeat}, {@link #livePods}): which runtimes
 * are alive and which trees they have registered, so that runs and tasks of trees no pod has can be
 * told apart from a deployment where pods deliberately run different trees.
 *
 * <p>It also keeps the slots of semaphores ({@link #acquirePermit}): who holds a slot of a key and
 * who waits for one, in FIFO order.
 */
public interface RunStore extends AutoCloseable {

  /**
   * Event the store appends to a run whose semaphore node got a slot handed over
   * ({@link #releasePermit}). A fixed marker, not codec-encoded; it only wakes the run, which takes
   * the slot by calling {@link #acquirePermit} again. The runtime keeps it out of the inbox.
   */
  String PERMIT_GRANTED = "jabet:permit-granted";

  /** Stores a new run with version 0, leased to {@code owner} for {@code lease}. */
  void create(StoredRun run, String owner, Duration lease);

  Optional<StoredRun> load(RunId runId);

  /**
   * Saves a new state if the run still has {@code expectedVersion} and {@code owner} holds the lease,
   * and extends the lease by {@code lease}. A terminal status ends the lease and notifies the
   * listeners on all pods ({@link RunEventListener#runFinished}). In the same transaction, deletes the
   * events whose ids are in {@code consumedEventIds}, as the saved state now contains them.
   *
   * @return the new version
   * @throws RunConflictException if the version or the lease owner doesn't match
   */
  long save(RunId runId, long expectedVersion, String owner, String state, String blackboard,
      RunStatus status, Duration lease, Collection<Long> consumedEventIds) throws RunConflictException;

  /**
   * Takes the lease of an active run for {@code lease} if it is free, expired or already held by
   * {@code owner}. A parked run is not parked anymore afterwards.
   *
   * @return whether {@code owner} holds the lease now
   */
  boolean tryAcquire(RunId runId, String owner, Duration lease);

  /**
   * Gives up the lease so that another runtime can take the run over right away, and notifies the
   * listeners on all pods ({@link RunEventListener#leaseReleased}).
   */
  void release(RunId runId, String owner);

  /**
   * Parks a run that only waits: gives up {@code owner}'s lease like {@link #release}, but without
   * notifying anyone, and keeps the run out of {@link #findTakeoverCandidates} until a runtime
   * {@link #tryAcquire acquires} it again. Records what the run waits for, for
   * {@link #findParkedRuns}. Save the run's state before parking it.
   *
   * @param wakeAt when the run wants to tick again (e.g. a timeout), or null; compared with the
   *     store's own time
   * @param waitingTasks the tasks the run waits for
   * @return false if {@code owner} doesn't hold the lease (anymore)
   */
  boolean park(RunId runId, String owner, Instant wakeAt, Set<TaskId> waitingTasks);

  /**
   * Active runs of the given trees (same name and fingerprint) whose lease is free or expired. Runs
   * of other trees are left out, so they can't crowd out the ones the caller can resume.
   */
  List<RunId> findTakeoverCandidates(Collection<TreeRef> trees, int limit);

  /**
   * Parked runs of the given trees that may have to be loaded again: those whose wake-up time has
   * come or that have pending events ({@link ParkedRun#due}), and those that wait for tasks. Due
   * runs come first.
   */
  List<ParkedRun> findParkedRuns(Collection<TreeRef> trees, int limit);

  /**
   * Number of active runs per tree (name, version and fingerprint), e.g. to see when no run uses an
   * old tree version anymore and it can be removed.
   */
  Map<TreeRef, Long> countActiveRuns();

  /**
   * Number of active runs per tree whose lease is free or expired, i.e. runs that no runtime ticks
   * right now and that wait to be taken over; parked runs don't count. Runs show up here briefly while they move between
   * pods; a count that stays high means no pod can (or does) take them over.
   */
  Map<TreeRef, Long> countUnownedRuns();

  /**
   * Queues an event for an active run and notifies the listeners on all pods.
   *
   * @return false if the run doesn't exist or has finished
   */
  boolean appendEvent(RunId runId, String encodedEvent);

  /** Events of the run that are not consumed yet, oldest first. */
  List<StoredEvent> pendingEvents(RunId runId);

  /**
   * Deletes runs that finished (any status but {@link RunStatus#ACTIVE}) at least {@code retention}
   * ago, together with their leftover events. The finish time is measured with the store's own time.
   *
   * @return the ids of the deleted runs, so that their tasks can be deleted as well
   */
  List<RunId> deleteFinishedRuns(Duration retention);

  /**
   * Records that {@code owner} is alive and has {@code trees} registered, replacing its earlier
   * entry (trees it doesn't send anymore disappear). The time of the heartbeat is the store's own
   * time. Also deletes the entries of other pods not seen within {@code podTimeout}, so the
   * registry cleans itself up.
   */
  void heartbeat(String owner, Set<TreeRef> trees, Duration podTimeout);

  /** Removes the entry of {@code owner}, e.g. when its runtime closes; no-op if there is none. */
  void removePod(String owner);

  /** Pods whose last heartbeat is less than {@code podTimeout} ago (store time), with their trees. */
  List<LivePod> livePods(Duration podTimeout);

  /**
   * Takes a slot of the semaphore {@code name} for {@code key}, held by the node {@code nodeId} of
   * the run, or queues the node as waiter. Atomic for each {@code (name, key)}: two holders can
   * never both take the last slot. Idempotent for the same holder: a holder gets
   * {@link PermitAcquisition.Granted} again, a waiter its current position. A new holder only gets
   * a free slot if nobody waits (strict FIFO).
   *
   * <p>{@code limit} becomes the key's current limit (also for later handoffs). A raised limit
   * hands the new slots to the waiters right away; a lowered one never revokes a slot, it only takes
   * effect as slots are released.
   */
  PermitAcquisition acquirePermit(String name, String key, int limit, RunId runId, NodeId nodeId);

  /**
   * Frees the holder's slot or removes it from the queue (no-op if it has neither). A freed slot is
   * handed to the oldest waiter of the key in the same transaction, which gets a
   * {@link #PERMIT_GRANTED} event (and so a notification, like {@link #appendEvent}).
   *
   * <p>A {@link #save} with a terminal status and {@link #deleteFinishedRuns} release everything the
   * run holds or waits for in the same way.
   */
  void releasePermit(String name, String key, RunId runId, NodeId nodeId);

  /** Holders and waiters of every key of the semaphore {@code name} that has any, e.g. for a dashboard. */
  List<PermitStatus> permitStatus(String name);

  /** Held and waiting slots per semaphore name (only names that have any), e.g. for gauges. */
  Map<String, PermitCount> countPermits();

  void addEventListener(RunEventListener listener);

  void removeEventListener(RunEventListener listener);

  /** Releases resources such as notification connections. */
  @Override
  default void close() {
  }
}
