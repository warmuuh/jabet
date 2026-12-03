package com.github.warmuuh.jabet.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import java.time.Duration;
import java.util.List;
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
    store.deleteFinishedRuns(Duration.ZERO);

    // then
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
    store.deleteFinishedRuns(Duration.ofHours(1));

    // then
    assertThat(store.load(runId)).isPresent();
  }

  private void create(String owner, Duration lease) {
    store.create(new StoredRun(runId, TREE, "state-0", "bb-0", 0, RunStatus.ACTIVE),
        owner, lease);
  }
}
