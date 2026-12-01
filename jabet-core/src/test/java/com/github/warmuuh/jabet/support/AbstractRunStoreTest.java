package com.github.warmuuh.jabet.support;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.exception.RunConflictException;
import com.github.warmuuh.jabet.spi.RunEventListener;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredEvent;
import com.github.warmuuh.jabet.spi.StoredRun;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Contract every {@link RunStore} must fulfil; extend it in the backend's tests. */
public abstract class AbstractRunStoreTest {

  private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.MILLIS);
  private static final Instant LATER = NOW.plus(Duration.ofSeconds(30));
  private static final Instant EARLIER = NOW.minus(Duration.ofSeconds(30));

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
    StoredRun run = new StoredRun(runId, "investigation", "state-0", "bb-0", 0, RunStatus.ACTIVE);

    // when
    store.create(run, "pod-a", LATER);

    // then
    assertThat(store.load(runId)).contains(run);
    assertThat(store.load(RunId.random())).isEmpty();
  }

  @Test
  void saveStoresNewStateWithIncreasedVersion() {
    // given
    create("pod-a", LATER);

    // when
    long version = store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.ACTIVE, LATER, List.of());

    // then
    assertThat(version).isEqualTo(1);
    assertThat(store.load(runId)).contains(
        new StoredRun(runId, "investigation", "state-1", "bb-1", 1, RunStatus.ACTIVE));
  }

  @Test
  void saveFailsOnVersionMismatch() {
    // given
    create("pod-a", LATER);
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.ACTIVE, LATER, List.of());

    // when / then
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "stale", "stale", RunStatus.ACTIVE, LATER, List.of()))
        .isInstanceOf(RunConflictException.class);
    assertThat(store.load(runId).orElseThrow().state()).isEqualTo("state-1");
  }

  @Test
  void saveFailsForOtherOwner() {
    // given
    create("pod-a", LATER);

    // when / then
    assertThatThrownBy(() -> store.save(runId, 0, "pod-b", "state-1", "bb-1", RunStatus.ACTIVE, LATER, List.of()))
        .isInstanceOf(RunConflictException.class);
  }

  @Test
  void saveFailsForUnknownRun() {
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LATER, List.of()))
        .isInstanceOf(RunConflictException.class);
  }

  @Test
  void runWithExpiredLeaseCanBeTakenOver() {
    // given
    create("pod-a", EARLIER);

    // when
    boolean acquired = store.tryAcquire(runId, "pod-b", NOW, LATER);

    // then
    assertThat(store.findTakeoverCandidates(LATER.minusSeconds(1), 100)).doesNotContain(runId);
    assertThat(acquired).isTrue();
    assertThatThrownBy(() -> store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LATER, List.of()))
        .isInstanceOf(RunConflictException.class);
    assertThat(store.save(runId, 0, "pod-b", "state", "bb", RunStatus.ACTIVE, LATER, List.of())).isEqualTo(1);
  }

  @Test
  void runWithValidLeaseCannotBeTakenOver() {
    // given
    create("pod-a", LATER);

    // when
    boolean acquired = store.tryAcquire(runId, "pod-b", NOW, LATER);

    // then
    assertThat(acquired).isFalse();
    assertThat(store.findTakeoverCandidates(NOW, 100)).doesNotContain(runId);
  }

  @Test
  void ownerCanRenewItsLease() {
    // given
    create("pod-a", LATER);

    // when
    boolean acquired = store.tryAcquire(runId, "pod-a", NOW, LATER.plusSeconds(30));

    // then
    assertThat(acquired).isTrue();
  }

  @Test
  void listsRunsWithExpiredLeaseAsCandidates() {
    // given
    create("pod-a", EARLIER);

    // when / then
    assertThat(store.findTakeoverCandidates(NOW, 100)).contains(runId);
  }

  @Test
  void releasedRunCanBeTakenOverRightAway() {
    // given
    create("pod-a", LATER);

    // when
    store.release(runId, "pod-a");

    // then
    assertThat(store.findTakeoverCandidates(NOW, 100)).contains(runId);
    assertThat(store.tryAcquire(runId, "pod-b", NOW, LATER)).isTrue();
  }

  @Test
  void releaseByOtherOwnerHasNoEffect() {
    // given
    create("pod-a", LATER);

    // when
    store.release(runId, "pod-b");

    // then
    assertThat(store.findTakeoverCandidates(NOW, 100)).doesNotContain(runId);
  }

  @Test
  void finishedRunIsNeitherCandidateNorAcquirable() {
    // given
    create("pod-a", LATER);

    // when
    store.save(runId, 0, "pod-a", "state", "bb", RunStatus.SUCCEEDED, LATER, List.of());

    // then
    assertThat(store.load(runId).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(store.findTakeoverCandidates(LATER.plusSeconds(60), 100)).doesNotContain(runId);
    assertThat(store.tryAcquire(runId, "pod-b", LATER.plusSeconds(60), LATER.plusSeconds(90))).isFalse();
  }

  @Test
  void queuesEventsForActiveRunInOrder() {
    // given
    create("pod-a", LATER);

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
    create("pod-a", LATER);
    store.save(runId, 0, "pod-a", "state", "bb", RunStatus.SUCCEEDED, LATER, List.of());

    // when / then
    assertThat(store.appendEvent(runId, "late")).isFalse();
    assertThat(store.appendEvent(RunId.random(), "unknown")).isFalse();
    assertThat(store.pendingEvents(runId)).isEmpty();
  }

  @Test
  void saveDeletesConsumedEventsOnly() {
    // given
    create("pod-a", LATER);
    store.appendEvent(runId, "event-1");
    store.appendEvent(runId, "event-2");
    StoredEvent consumed = store.pendingEvents(runId).getFirst();

    // when
    store.save(runId, 0, "pod-a", "state", "bb", RunStatus.ACTIVE, LATER, List.of(consumed.id()));

    // then
    assertThat(store.pendingEvents(runId)).extracting(StoredEvent::event).containsExactly("event-2");
  }

  @Test
  void keepsEventsWhenSaveFails() {
    // given
    create("pod-a", LATER);
    store.appendEvent(runId, "event-1");
    StoredEvent event = store.pendingEvents(runId).getFirst();

    // when
    assertThatThrownBy(() -> store.save(runId, 5, "pod-a", "state", "bb", RunStatus.ACTIVE, LATER,
        List.of(event.id())))
        .isInstanceOf(RunConflictException.class);

    // then
    assertThat(store.pendingEvents(runId)).containsExactly(event);
  }

  @Test
  void notifiesListenersOfAppendedEvents() throws InterruptedException {
    // given
    create("pod-a", LATER);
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
    create("pod-a", LATER);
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
  void deletesFinishedRunsWithTheirEvents() {
    // given
    create("pod-a", LATER);
    store.appendEvent(runId, "never consumed");
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.SUCCEEDED, LATER, List.of());

    // when
    store.deleteFinishedRuns(Duration.ZERO);

    // then
    assertThat(store.load(runId)).isEmpty();
    assertThat(store.pendingEvents(runId)).isEmpty();
  }

  @Test
  void neverDeletesActiveRuns() {
    // given
    create("pod-a", LATER);

    // when
    store.deleteFinishedRuns(Duration.ZERO);

    // then
    assertThat(store.load(runId)).isPresent();
  }

  @Test
  void keepsFinishedRunWithinRetention() {
    // given
    create("pod-a", LATER);
    store.save(runId, 0, "pod-a", "state-1", "bb-1", RunStatus.CANCELLED, LATER, List.of());

    // when
    store.deleteFinishedRuns(Duration.ofHours(1));

    // then
    assertThat(store.load(runId)).isPresent();
  }

  private void create(String owner, Instant leaseUntil) {
    store.create(new StoredRun(runId, "investigation", "state-0", "bb-0", 0, RunStatus.ACTIVE),
        owner, leaseUntil);
  }
}
