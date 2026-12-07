package com.github.warmuuh.jabet.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.tuple;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.ParkedRun;
import com.github.warmuuh.jabet.spi.PermitAcquisition;
import com.github.warmuuh.jabet.spi.PermitCount;
import com.github.warmuuh.jabet.spi.PermitHolder;
import com.github.warmuuh.jabet.spi.PermitStatus;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskId;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Contract every {@link RunStore} must fulfil; extend it in the backend's tests. */
public abstract class AbstractRunStoreTest {

  private static final Duration LEASE = Duration.ofSeconds(30);
  private static final Duration EXPIRED = Duration.ZERO; // expired as soon as it is granted
  private static final TreeRef TREE = new TreeRef("investigation", 1, "0123456789abcdef");

  private RunStore store;
  private RunId runId;

  /** A store without runs from other tests (or at least without the runs of this test). */
  protected abstract RunStore createStore();

  @BeforeEach
  void setUp() {
    store = createStore();
    runId = RunId.random();
  }

  @AfterEach
  void tearDown() {
    store.close();
  }

  @Test
  void loadsCreatedRun() {
    // given
    StoredRun run = new StoredRun(runId, TREE, "state-0", "bb-0", 0, RunStatus.ACTIVE);

    // when
    store.create(run, "pod-a", LEASE);

    // then
    assertThat(store.load(runId)).contains(run);
    assertThat(store.load(RunId.random())).isEmpty();
  }

  @Test
  void saveStoresNewStateWithIncreasedVersion() {
    // given
    create("pod-a", LEASE);

    // when
    long version = store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.ACTIVE, LEASE, List.of());

    // then
    assertThat(version).isEqualTo(1);
    assertThat(store.load(runId)).contains(
        new StoredRun(runId, TREE, "state-1", "bb-1", 1, RunStatus.ACTIVE));
  }

  @Test
  void saveFailsOnVersionMismatch() {
    // given
    create("pod-a", LEASE);
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.ACTIVE, LEASE, List.of());

    // when / then
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "stale", "stale", RunStatus.ACTIVE, LEASE, List.of()))
        .isInstanceOf(RunConflictException.class);
    assertThat(store.load(runId).orElseThrow().state()).isEqualTo("state-1");
  }

  @Test
  void saveFailsForOtherOwner() {
    // given
    create("pod-a", LEASE);

    // when / then
    assertThatThrownBy(() -> store.save(runId, 0, "pod-b", "state-1", "bb-1", RunStatus.ACTIVE, LEASE, List.of()))
        .isInstanceOf(RunConflictException.class);
  }

  @Test
  void saveFailsForUnknownRun() {
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LEASE, List.of()))
        .isInstanceOf(RunConflictException.class);
  }

  @Test
  void runWithExpiredLeaseCanBeTakenOver() {
    // given
    create("pod-a", EXPIRED);

    // when
    boolean acquired = store.tryAcquire(runId, "pod-b", LEASE);

    // then
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).doesNotContain(runId);
    assertThat(acquired).isTrue();
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LEASE, List.of()))
        .isInstanceOf(RunConflictException.class);
    assertThat(store.save(runId, 0, "pod-b", "state", "bb", RunStatus.ACTIVE, LEASE, List.of())).isEqualTo(1);
  }

  @Test
  void runWithValidLeaseCannotBeTakenOver() {
    // given
    create("pod-a", LEASE);

    // when
    boolean acquired = store.tryAcquire(runId, "pod-b", LEASE);

    // then
    assertThat(acquired).isFalse();
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).doesNotContain(runId);
  }

  @Test
  void ownerCanRenewItsLease() {
    // given
    create("pod-a", LEASE);

    // when
    boolean acquired = store.tryAcquire(runId, "pod-a", LEASE);

    // then
    assertThat(acquired).isTrue();
  }

  @Test
  void listsRunsWithExpiredLeaseAsCandidates() {
    // given
    create("pod-a", EXPIRED);

    // when / then
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).contains(runId);
  }

  @Test
  void listsCandidatesOfTheGivenTreesOnly() {
    // given: same name, but another structure
    create("pod-a", EXPIRED);

    // when / then
    assertThat(store.findTakeoverCandidates(List.of(new TreeRef("investigation", 1, "fedcba9876543210")), 100))
        .doesNotContain(runId);
    assertThat(store.findTakeoverCandidates(List.of(new TreeRef("other", 1, TREE.fingerprint())), 100))
        .doesNotContain(runId);
    assertThat(store.findTakeoverCandidates(List.of(new TreeRef("investigation", 2, TREE.fingerprint())), 100))
        .doesNotContain(runId);
    assertThat(store.findTakeoverCandidates(List.of(), 100)).isEmpty();
  }

  @Test
  void countsActiveRunsPerTreeVersion() {
    // given: a tree name of its own, as other tests' runs may share the store
    String name = "count-" + runId;
    TreeRef v1 = new TreeRef(name, 1, "0123456789abcdef");
    TreeRef v2 = new TreeRef(name, 2, "fedcba9876543210");
    store.create(new StoredRun(runId, v1, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);
    store.create(new StoredRun(RunId.random(), v1, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);
    RunId finished = RunId.random();
    store.create(new StoredRun(finished, v2, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);
    store.create(new StoredRun(RunId.random(), v2, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);

    // when
    store.save(finished, 0, "pod-a", "state-1", "bb-1", RunStatus.SUCCEEDED, LEASE, List.of());

    // then
    assertThat(store.countActiveRuns()).containsEntry(v1, 2L).containsEntry(v2, 1L);
  }

  @Test
  void countsActiveRunsWithoutOwnerPerTreeVersion() {
    // given: a tree name of its own, as other tests' runs may share the store
    TreeRef tree = new TreeRef("unowned-" + runId, 1, "0123456789abcdef");
    store.create(new StoredRun(runId, tree, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);
    RunId expired = RunId.random();
    store.create(new StoredRun(expired, tree, "state-0", "bb-0", 0, RunStatus.ACTIVE), "dead-pod", Duration.ZERO);
    RunId released = RunId.random();
    store.create(new StoredRun(released, tree, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);
    RunId finished = RunId.random();
    store.create(new StoredRun(finished, tree, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);

    // when
    store.release(released, "pod-a");
    store.save(finished, 0, "pod-a", "state-1", "bb-1", RunStatus.SUCCEEDED, LEASE, List.of());

    // then
    assertThat(store.countUnownedRuns()).containsEntry(tree, 2L);
    assertThat(store.countActiveRuns()).containsEntry(tree, 3L);
  }

  @Test
  void releasedRunCanBeTakenOverRightAway() {
    // given
    create("pod-a", LEASE);

    // when
    store.release(runId, "pod-a");

    // then
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).contains(runId);
    assertThat(store.tryAcquire(runId, "pod-b", LEASE)).isTrue();
  }

  @Test
  void releaseByOtherOwnerHasNoEffect() {
    // given
    create("pod-a", LEASE);

    // when
    store.release(runId, "pod-b");

    // then
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).doesNotContain(runId);
  }

  @Test
  void finishedRunIsNeitherCandidateNorAcquirable() {
    // given
    create("pod-a", LEASE);

    // when
    store.save(runId, 0, "pod-a", "state", "bb", RunStatus.SUCCEEDED, LEASE, List.of());

    // then
    assertThat(store.load(runId).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).doesNotContain(runId);
    assertThat(store.tryAcquire(runId, "pod-b", LEASE)).isFalse();
  }

  @Test
  void parkedRunIsNeitherTakeoverCandidateNorUnowned() {
    // given: a tree of its own, as stores may be shared between tests
    TreeRef tree = new TreeRef("parked-" + runId, 1, TREE.fingerprint());
    store.create(new StoredRun(runId, tree, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);

    // when
    boolean parked = store.park(runId, "pod-a", null, Set.of());

    // then
    assertThat(parked).isTrue();
    assertThat(store.findTakeoverCandidates(List.of(tree), 100)).doesNotContain(runId);
    assertThat(store.countUnownedRuns()).doesNotContainKey(tree);
    assertThat(store.countActiveRuns()).containsEntry(tree, 1L);
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LEASE, List.of()))
        .isInstanceOf(RunConflictException.class);
  }

  @Test
  void onlyTheLeaseOwnerCanPark() {
    // given
    create("pod-a", LEASE);
    RunId expired = RunId.random();
    store.create(new StoredRun(expired, TREE, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", EXPIRED);

    // when
    boolean byOther = store.park(runId, "pod-b", null, Set.of());
    boolean afterExpiry = store.park(expired, "pod-a", null, Set.of());

    // then
    assertThat(byOther).isFalse();
    assertThat(afterExpiry).isFalse();
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).contains(expired);
  }

  @Test
  void listsParkedRunsThatAreDueOrWaitForTasks() {
    // given
    RunId later = runId;
    create("pod-a", LEASE);
    RunId due = createRun();
    RunId withEvent = createRun();
    RunId withTask = createRun();
    TaskId task = TaskId.random();
    store.park(later, "pod-a", Instant.now().plus(Duration.ofHours(1)), Set.of());
    store.park(due, "pod-a", Instant.now().minus(Duration.ofMinutes(1)), Set.of());
    store.park(withEvent, "pod-a", null, Set.of());
    store.appendEvent(withEvent, "answer");
    store.park(withTask, "pod-a", Instant.now().plus(Duration.ofHours(1)), Set.of(task));

    // when
    List<ParkedRun> parked = store.findParkedRuns(List.of(TREE), 100).stream()
        .filter(run -> List.of(later, due, withEvent, withTask).contains(run.runId()))
        .toList();

    // then
    assertThat(parked).containsExactlyInAnyOrder(new ParkedRun(due, true, Set.of()), new ParkedRun(withEvent, true, Set.of()),
            new ParkedRun(withTask, false, Set.of(task)));
    assertThat(parked.getLast()).isEqualTo(new ParkedRun(withTask, false, Set.of(task))); // due ones first
    assertThat(store.findParkedRuns(List.of(new TreeRef("other", 1, TREE.fingerprint())), 100)).isEmpty();
  }

  @Test
  void acquiringParkedRunUnparksIt() {
    // given
    create("pod-a", LEASE);
    store.park(runId, "pod-a", Instant.now().minus(Duration.ofMinutes(1)), Set.of());

    // when
    boolean acquired = store.tryAcquire(runId, "pod-b", EXPIRED);

    // then: not parked anymore, so a takeover candidate once its lease expired
    assertThat(acquired).isTrue();
    assertThat(store.findParkedRuns(List.of(TREE), 100)).extracting(ParkedRun::runId).doesNotContain(runId);
    assertThat(store.findTakeoverCandidates(List.of(TREE), 100)).contains(runId);
  }

  @Test
  void queuesEventsForActiveRunInOrder() {
    // given
    create("pod-a", LEASE);

    // when
    boolean first = store.appendEvent(runId, "event-1");
    boolean second = store.appendEvent(runId, "event-2");

    // then
    assertThat(first).isTrue();
    assertThat(second).isTrue();
    assertThat(store.pendingEvents(runId)).extracting(StoredEvent::event)
        .containsExactly("event-1", "event-2");
  }

  @Test
  void rejectsEventsForUnknownOrFinishedRuns() {
    // given
    create("pod-a", LEASE);
    store.save(runId, 0, "pod-a", "state", "bb", RunStatus.SUCCEEDED, LEASE, List.of());

    // when / then
    assertThat(store.appendEvent(runId, "late")).isFalse();
    assertThat(store.appendEvent(RunId.random(), "unknown")).isFalse();
    assertThat(store.pendingEvents(runId)).isEmpty();
  }

  @Test
  void saveDeletesConsumedEventsOnly() {
    // given
    create("pod-a", LEASE);
    store.appendEvent(runId, "event-1");
    store.appendEvent(runId, "event-2");
    StoredEvent consumed = store.pendingEvents(runId).getFirst();

    // when
    store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LEASE, List.of(consumed.id()));

    // then
    assertThat(store.pendingEvents(runId)).extracting(StoredEvent::event).containsExactly("event-2");
  }

  @Test
  void keepsEventsWhenSaveFails() {
    // given
    create("pod-a", LEASE);
    store.appendEvent(runId, "event-1");
    StoredEvent event = store.pendingEvents(runId).getFirst();

    // when
    assertThatThrownBy(() -> store.save(runId, 5, "pod-a", "state", "bb", RunStatus.ACTIVE, LEASE,
        List.of(event.id())))
        .isInstanceOf(RunConflictException.class);

    // then
    assertThat(store.pendingEvents(runId)).containsExactly(event);
  }

  @Test
  void notifiesListenersOfAppendedEvents() throws InterruptedException {
    // given
    create("pod-a", LEASE);
    List<RunId> notified = new CopyOnWriteArrayList<>();
    store.addEventListener(notified::add);

    // when
    store.appendEvent(runId, "event-1");

    // then: listeners may be called asynchronously (e.g. via database notifications)
    for (int i = 0; i < 250 && !notified.contains(runId); i++) {
      Thread.sleep(20);
    }
    assertThat(notified).contains(runId);
  }

  @Test
  void notifiesListenersOfReleasedLeases() throws InterruptedException {
    // given
    create("pod-a", LEASE);
    List<RunId> released = new CopyOnWriteArrayList<>();
    store.addEventListener(new RunEventListener() {
      @Override
      public void eventAppended(RunId run) {
      }

      @Override
      public void leaseReleased(RunId run) {
        released.add(run);
      }
    });

    // when
    store.release(runId, "pod-b"); // not the owner: no notification
    store.release(runId, "pod-a");

    // then
    for (int i = 0; i < 250 && !released.contains(runId); i++) {
      Thread.sleep(20);
    }
    Thread.sleep(100); // a wrong notification for pod-b's release would have arrived by now
    assertThat(released).containsExactly(runId);
  }

  @Test
  void notifiesListenersOfFinishedRuns() throws InterruptedException {
    // given
    create("pod-a", LEASE);
    List<RunId> finished = new CopyOnWriteArrayList<>();
    store.addEventListener(new RunEventListener() {
      @Override
      public void eventAppended(RunId run) {
      }

      @Override
      public void runFinished(RunId run) {
        finished.add(run);
      }
    });

    // when
    long version = store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.ACTIVE, LEASE, List.of());
    store.save(runId, version, "pod-a", "state-2", "bb-2", RunStatus.FAILED, LEASE, List.of());

    // then
    for (int i = 0; i < 250 && !finished.contains(runId); i++) {
      Thread.sleep(20);
    }
    assertThat(finished).containsExactly(runId);
  }

  @Test
  void deletesFinishedRunsWithTheirEvents() {
    // given
    create("pod-a", LEASE);
    store.appendEvent(runId, "never consumed");
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.SUCCEEDED, LEASE, List.of());

    // when
    List<RunId> deleted = store.deleteFinishedRuns(Duration.ZERO);

    // then
    assertThat(deleted).contains(runId); // backends may share tables with other tests
    assertThat(store.load(runId)).isEmpty();
    assertThat(store.pendingEvents(runId)).isEmpty();
  }

  @Test
  void neverDeletesActiveRuns() {
    // given
    create("pod-a", LEASE);

    // when
    store.deleteFinishedRuns(Duration.ZERO);

    // then
    assertThat(store.load(runId)).isPresent();
  }

  @Test
  void keepsFinishedRunWithinRetention() {
    // given
    create("pod-a", LEASE);
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.CANCELLED, LEASE, List.of());

    // when
    List<RunId> deleted = store.deleteFinishedRuns(Duration.ofHours(1));

    // then
    assertThat(deleted).doesNotContain(runId);
    assertThat(store.load(runId)).isPresent();
  }

  @Test
  void listsPodsWithTheirTrees() {
    // given
    String pod = "pod-" + runId.id();
    TreeRef v2 = new TreeRef("investigation", 2, "fedcba9876543210");

    // when
    store.heartbeat(pod, Set.of(TREE, v2), LEASE);

    // then
    assertThat(livePod(pod)).hasValueSatisfying(live -> {
      assertThat(live.trees()).containsExactlyInAnyOrder(TREE, v2);
      assertThat(live.lastSeen()).isNotNull();
    });
  }

  @Test
  void heartbeatReplacesTheTreesOfThePod() {
    // given
    String pod = "pod-" + runId.id();
    TreeRef v2 = new TreeRef("investigation", 2, "fedcba9876543210");
    store.heartbeat(pod, Set.of(TREE), LEASE);

    // when
    store.heartbeat(pod, Set.of(v2), LEASE);

    // then
    assertThat(livePod(pod)).map(LivePod::trees).hasValue(Set.of(v2));
  }

  @Test
  void listsPodWithoutTrees() {
    // given
    String pod = "pod-" + runId.id();

    // when
    store.heartbeat(pod, Set.of(), LEASE);

    // then
    assertThat(livePod(pod)).map(LivePod::trees).hasValue(Set.of());
  }

  @Test
  void podsExpireAfterThePodTimeout() {
    // given
    String pod = "pod-" + runId.id();
    String other = "other-" + runId.id();
    store.heartbeat(pod, Set.of(TREE), LEASE);

    // when: another pod's heartbeat cleans up pods not seen within its (zero) timeout
    List<LivePod> expired = store.livePods(EXPIRED);
    store.heartbeat(other, Set.of(TREE), EXPIRED);

    // then
    assertThat(expired).extracting(LivePod::owner).doesNotContain(pod);
    assertThat(livePod(pod)).isEmpty();
    assertThat(livePod(other)).isPresent();
  }

  @Test
  void removesPod() {
    // given
    String pod = "pod-" + runId.id();
    store.heartbeat(pod, Set.of(TREE), LEASE);

    // when
    store.removePod(pod);
    store.removePod("unknown-" + runId.id());

    // then
    assertThat(livePod(pod)).isEmpty();
  }

  private Optional<LivePod> livePod(String owner) {
    return store.livePods(LEASE).stream().filter(pod -> pod.owner().equals(owner)).findFirst();
  }

  // --- semaphores

  private static final NodeId NODE = new NodeId("root/0");

  private static String permitName() {
    return "sem-" + UUID.randomUUID();
  }

  private List<String> events(RunId run) {
    return store.pendingEvents(run).stream().map(StoredEvent::event).toList();
  }

  @Test
  void grantsPermitsUpToTheLimitThenQueues() {
    // given
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    RunId c = createRun();

    // when
    PermitAcquisition first = store.acquirePermit(name, "team-1", 1, a, NODE);
    PermitAcquisition second = store.acquirePermit(name, "team-1", 1, b, NODE);
    PermitAcquisition third = store.acquirePermit(name, "team-1", 1, c, NODE);
    PermitAcquisition otherKey = store.acquirePermit(name, "team-2", 1, c, NODE);

    // then
    assertThat(first).isEqualTo(PermitAcquisition.granted());
    assertThat(second).isEqualTo(PermitAcquisition.waiting(1));
    assertThat(third).isEqualTo(PermitAcquisition.waiting(2));
    assertThat(otherKey).isEqualTo(PermitAcquisition.granted());
  }

  @Test
  void acquireIsIdempotentForTheSameHolder() {
    // given
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    store.acquirePermit(name, "k", 1, a, NODE);
    store.acquirePermit(name, "k", 1, b, NODE);

    // when / then
    assertThat(store.acquirePermit(name, "k", 1, a, NODE)).isEqualTo(PermitAcquisition.granted());
    assertThat(store.acquirePermit(name, "k", 1, b, NODE)).isEqualTo(PermitAcquisition.waiting(1));
    assertThat(store.acquirePermit(name, "k", 1, a, new NodeId("root/1")))
        .as("another node of the same run takes another slot")
        .isEqualTo(PermitAcquisition.waiting(2));
  }

  @Test
  void releaseHandsTheSlotToTheOldestWaiter() throws InterruptedException {
    // given
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    RunId c = createRun();
    store.acquirePermit(name, "k", 1, a, NODE);
    store.acquirePermit(name, "k", 1, b, NODE);
    store.acquirePermit(name, "k", 1, c, NODE);
    List<RunId> notified = new CopyOnWriteArrayList<>();
    store.addEventListener(notified::add);

    // when
    store.releasePermit(name, "k", a, NODE);

    // then
    assertThat(events(b)).containsExactly(RunStore.PERMIT_GRANTED);
    assertThat(events(c)).isEmpty();
    assertThat(store.acquirePermit(name, "k", 1, b, NODE)).isEqualTo(PermitAcquisition.granted());
    assertThat(store.acquirePermit(name, "k", 1, c, NODE)).isEqualTo(PermitAcquisition.waiting(1));
    for (int i = 0; i < 250 && !notified.contains(b); i++) {
      Thread.sleep(20);
    }
    assertThat(notified).contains(b);
  }

  @Test
  void newHolderDoesNotJumpTheQueue() {
    // given: limit 1 taken, b waits
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    RunId c = createRun();
    store.acquirePermit(name, "k", 1, a, NODE);
    store.acquirePermit(name, "k", 1, b, NODE);

    // when: a releases, then c tries before b ticks again
    store.releasePermit(name, "k", a, NODE);
    PermitAcquisition late = store.acquirePermit(name, "k", 1, c, NODE);

    // then
    assertThat(late).isEqualTo(PermitAcquisition.waiting(1));
    assertThat(store.acquirePermit(name, "k", 1, b, NODE)).isEqualTo(PermitAcquisition.granted());
  }

  @Test
  void releasingAWaiterLeavesTheQueue() {
    // given
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    RunId c = createRun();
    store.acquirePermit(name, "k", 1, a, NODE);
    store.acquirePermit(name, "k", 1, b, NODE);
    store.acquirePermit(name, "k", 1, c, NODE);

    // when
    store.releasePermit(name, "k", b, NODE);
    store.releasePermit(name, "k", RunId.random(), NODE); // neither holds nor waits: no-op

    // then
    assertThat(store.acquirePermit(name, "k", 1, c, NODE)).isEqualTo(PermitAcquisition.waiting(1));
    assertThat(events(b)).isEmpty();
  }

  @Test
  void raisedLimitGrantsWaitersAndLoweredLimitRevokesNothing() {
    // given: limit 1, a holds, b and c wait
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    RunId c = createRun();
    store.acquirePermit(name, "k", 1, a, NODE);
    store.acquirePermit(name, "k", 1, b, NODE);
    store.acquirePermit(name, "k", 1, c, NODE);

    // when: c acquires again with limit 3
    PermitAcquisition raised = store.acquirePermit(name, "k", 3, c, NODE);

    // then: b got a slot (woken by an event), c too (it learns it from the result)
    assertThat(raised).isEqualTo(PermitAcquisition.granted());
    assertThat(events(b)).containsExactly(RunStore.PERMIT_GRANTED);
    assertThat(events(c)).isEmpty();

    // when: limit lowered to 1, a releases
    RunId d = createRun();
    assertThat(store.acquirePermit(name, "k", 1, d, NODE)).isEqualTo(PermitAcquisition.waiting(1));
    store.releasePermit(name, "k", a, NODE);

    // then: b and c keep their slots, d still waits
    assertThat(store.acquirePermit(name, "k", 1, d, NODE)).isEqualTo(PermitAcquisition.waiting(1));
    assertThat(store.permitStatus(name)).singleElement()
        .satisfies(status -> assertThat(status.holders()).extracting(PermitHolder::runId)
            .containsExactlyInAnyOrder(b, c));
  }

  @Test
  void terminalSaveReleasesAllPermitsOfTheRun() {
    // given: the run holds k1 and waits for k2
    String name = permitName();
    RunId other = createRun();
    RunId waiter = createRun();
    create("pod-a", LEASE);
    store.acquirePermit(name, "k1", 1, runId, NODE);
    store.acquirePermit(name, "k2", 1, other, NODE);
    store.acquirePermit(name, "k2", 1, runId, NODE);
    store.acquirePermit(name, "k1", 1, waiter, NODE);

    // when
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.SUCCEEDED, LEASE, List.of());

    // then
    assertThat(events(waiter)).containsExactly(RunStore.PERMIT_GRANTED);
    assertThat(store.acquirePermit(name, "k1", 1, waiter, NODE)).isEqualTo(PermitAcquisition.granted());
    assertThat(store.permitStatus(name))
        .allSatisfy(status -> {
          assertThat(status.holders()).extracting(PermitHolder::runId).doesNotContain(runId);
          assertThat(status.waiters()).extracting(PermitHolder::runId).doesNotContain(runId);
        });
  }

  @Test
  void reportsHoldersAndWaiters() {
    // given
    String name = permitName();
    RunId a = createRun();
    RunId b = createRun();
    store.acquirePermit(name, "k", 1, a, NODE);
    store.acquirePermit(name, "k", 1, b, NODE);

    // when
    List<PermitStatus> status = store.permitStatus(name);
    Map<String, PermitCount> counts = store.countPermits();

    // then
    assertThat(status).singleElement().satisfies(s -> {
      assertThat(s.key()).isEqualTo("k");
      assertThat(s.limit()).isEqualTo(1);
      assertThat(s.holders()).extracting(PermitHolder::runId, PermitHolder::nodeId).containsExactly(tuple(a, NODE));
      assertThat(s.waiters()).extracting(PermitHolder::runId).containsExactly(b);
      assertThat(s.holders().getFirst().since()).isNotNull();
    });
    assertThat(counts).containsEntry(name, new PermitCount(1, 1));
  }

  @Test
  void neverGrantsTheLastSlotTwice() throws Exception {
    // given
    String name = permitName();
    List<RunId> runs = new java.util.ArrayList<>();
    for (int i = 0; i < 8; i++) {
      runs.add(createRun());
    }

    // when: all acquire at once
    List<PermitAcquisition> results;
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(8)) {
      var start = new java.util.concurrent.CountDownLatch(1);
      List<java.util.concurrent.Future<PermitAcquisition>> futures = runs.stream()
          .map(run -> pool.submit(() -> {
            start.await();
            return store.acquirePermit(name, "k", 2, run, NODE);
          }))
          .toList();
      start.countDown();
      results = new java.util.ArrayList<>();
      for (var future : futures) {
        results.add(future.get());
      }
    }

    // then
    assertThat(results).filteredOn(PermitAcquisition.Granted.class::isInstance).hasSize(2);
    assertThat(results).filteredOn(PermitAcquisition.Waiting.class::isInstance)
        .extracting(result -> ((PermitAcquisition.Waiting) result).position())
        .containsExactlyInAnyOrder(1, 2, 3, 4, 5, 6);
  }

  private RunId createRun() {
    RunId other = RunId.random();
    store.create(new StoredRun(other, TREE, "state-0", "bb-0", 0, RunStatus.ACTIVE), "pod-a", LEASE);
    return other;
  }

  private void create(String owner, Duration lease) {
    store.create(new StoredRun(runId, TREE, "state-0", "bb-0", 0, RunStatus.ACTIVE),
        owner, lease);
  }
}
