package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetSemaphore.SemaphoreMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.PermitTimeoutException;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.PermitAcquisition;
import com.github.warmuuh.jabet.spi.PermitHolder;
import com.github.warmuuh.jabet.spi.PermitStatus;
import com.github.warmuuh.jabet.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class JabetSemaphoreTest {

  static final class Job {
    String team = "team-1";
    String repo = "repo-1";
    int limit = 1;
    boolean abort;
    TickResult result = TickResult.RUNNING;
    int bodyTicks;
    int bodyStarts;
  }

  private final MutableClock clock = new MutableClock();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final JabetServices services = JabetServices.defaults().withClock(clock).withMeterRegistry(registry);
  private final InMemoryPermits permits = new InMemoryPermits(clock);
  private final List<RunId> granted = new ArrayList<>();

  private JabetNode<Job, ?> perTeam(Permit<Job> permit) {
    return Jabet.tree(services, root -> root.semaphore("per team", permit, body -> body
        .actionWithResult(bb -> {
          bb.bodyTicks++;
          return bb.result;
        })));
  }

  private final JabetNode<Job, ?> tree = perTeam(Permit.of("sandbox", bb -> bb.team, 1));

  private TreeState newRun() {
    TreeState treeState = new TreeState();
    treeState.usePermits(permits.handle(granted::add));
    return treeState;
  }

  private PermitStatus status(String name, String key) {
    return permits.status(name).stream().filter(s -> s.key().equals(key)).findFirst()
        .orElse(new PermitStatus(name, key, 0, List.of(), List.of()));
  }

  @Test
  void holdsTheSlotWhileTheBodyRunsAndReleasesIt() {
    // given
    Job job = new Job();
    TreeState run = newRun();

    // when
    TickResult running = tree.onTick(job, run);
    PermitStatus holding = status("sandbox", "team-1");
    job.result = TickResult.SUCCESS;
    TickResult result = tree.onTick(job, run);

    // then
    assertThat(running).isEqualTo(TickResult.RUNNING);
    assertThat(holding.holders()).extracting(PermitHolder::runId).containsExactly(run.runId());
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(permits.status("sandbox")).isEmpty();
    assertThat(run.isEmpty()).isTrue();
  }

  @Test
  void secondRunWaitsUntilTheFirstReleases() {
    // given
    Job first = new Job();
    Job second = new Job();
    TreeState firstRun = newRun();
    TreeState secondRun = newRun();
    tree.onTick(first, firstRun);

    // when
    TickResult waiting = tree.onTick(second, secondRun);
    SemaphoreMemory memory = secondRun.get(NodeId.root(), (SemaphoreMemory) null);
    first.result = TickResult.SUCCESS;
    tree.onTick(first, firstRun);
    second.result = TickResult.SUCCESS;
    TickResult result = tree.onTick(second, secondRun);

    // then
    assertThat(waiting).isEqualTo(TickResult.RUNNING);
    assertThat(memory).hasToString("waiting for slot sandbox=team-1, position 1");
    assertThat(secondRun.takeWakeUpRequest()).as("waits for the grant, not for a deadline").isNull();
    assertThat(secondRun.takePollingRequest()).isFalse();
    assertThat(granted).containsExactly(secondRun.runId());
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(second.bodyTicks).isEqualTo(1);
    assertThat(secondRun.isEmpty()).isTrue();
  }

  @Test
  void otherKeysDoNotWait() {
    // given
    Job first = new Job();
    Job other = new Job();
    other.team = "team-2";
    tree.onTick(first, newRun());

    // when
    tree.onTick(other, newRun());

    // then
    assertThat(other.bodyTicks).isEqualTo(1);
  }

  @Test
  void releasesWhenTheBodyFails() {
    // given
    Job job = new Job();
    job.result = TickResult.FAILURE;
    TreeState run = newRun();

    // when
    TickResult result = tree.onTick(job, run);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(permits.status("sandbox")).isEmpty();
    assertThat(run.isEmpty()).isTrue();
  }

  @Test
  void cancelWhileHoldingReleasesTheSlot() {
    // given
    Job job = new Job();
    TreeState run = newRun();
    tree.onTick(job, run);

    // when
    tree.cancel(run);

    // then
    assertThat(permits.status("sandbox")).isEmpty();
    assertThat(run.isEmpty()).isTrue();
  }

  @Test
  void cancelWhileWaitingLeavesTheQueue() {
    // given: first holds, second and third wait
    TreeState firstRun = newRun();
    TreeState secondRun = newRun();
    TreeState thirdRun = newRun();
    Job first = new Job();
    tree.onTick(first, firstRun);
    tree.onTick(new Job(), secondRun);
    tree.onTick(new Job(), thirdRun);

    // when
    tree.cancel(secondRun);
    first.result = TickResult.SUCCESS;
    tree.onTick(first, firstRun);

    // then
    assertThat(granted).containsExactly(thirdRun.runId());
    assertThat(secondRun.isEmpty()).isTrue();
  }

  @Test
  void reactiveGuardPreemptsAndReleases() {
    // given
    JabetNode<Job, ?> guarded = Jabet.tree(services, root -> root.reactiveSequence(steps -> steps
        .condition(bb -> !bb.abort)
        .semaphore(Permit.of("sandbox", bb -> bb.team, 1), body -> body.actionWithResult(bb -> bb.result))));
    Job job = new Job();
    TreeState run = newRun();
    guarded.onTick(job, run);

    // when
    job.abort = true;
    TickResult result = guarded.onTick(job, run);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(permits.status("sandbox")).isEmpty();
    assertThat(run.isEmpty()).isTrue();
  }

  @Test
  void timeoutAboveCancelsTheWait() {
    // given
    JabetNode<Job, ?> limited = Jabet.tree(services, root -> root.timeout(Duration.ofMinutes(1), t -> t
        .semaphore(Permit.of("sandbox", bb -> bb.team, 1), body -> body.actionWithResult(bb -> bb.result))));
    limited.onTick(new Job(), newRun());
    TreeState waiting = newRun();
    limited.onTick(new Job(), waiting);

    // when
    clock.advance(Duration.ofMinutes(2));
    TickResult result = limited.onTick(new Job(), waiting);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(status("sandbox", "team-1").waiters()).isEmpty();
    assertThat(waiting.isEmpty()).isTrue();
  }

  @Test
  void failsAfterTheAcquireTimeout() {
    // given
    JabetNode<Job, ?> impatient = perTeam(
        Permit.<Job>of("sandbox", bb -> bb.team, 1).acquireTimeout(Duration.ofSeconds(30)));
    impatient.onTick(new Job(), newRun());
    TreeState waiting = newRun();
    impatient.onTick(new Job(), waiting);
    var deadline = waiting.takeWakeUpRequest();

    // when
    clock.advance(Duration.ofSeconds(10));
    TickResult stillWaiting = impatient.onTick(new Job(), waiting);
    clock.advance(Duration.ofSeconds(20));
    TickResult result = impatient.onTick(new Job(), waiting);

    // then
    assertThat(deadline).isEqualTo(clock.instant());
    assertThat(stillWaiting).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(waiting.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.type()).isEqualTo(PermitTimeoutException.class.getName());
      assertThat(failure.nodeId()).isEqualTo(NodeId.root());
    });
    assertThat(status("sandbox", "team-1").waiters()).isEmpty();
    assertThat(waiting.isEmpty()).isTrue();
  }

  @Test
  void takesSeveralPermitsSortedByNameAndKey() {
    // given: declared as team, repo; the repo slot is taken by another run
    JabetNode<Job, ?> both = Jabet.tree(services, root -> root.semaphore(List.of(
            Permit.of("team", bb -> bb.team, 1),
            Permit.of("repo", bb -> bb.repo, 1)),
        body -> body.actionWithResult(bb -> {
          bb.bodyTicks++;
          return bb.result;
        })));
    TreeState other = newRun();
    permits.acquire("repo", "repo-1", 1, other.runId(), NodeId.root());
    Job job = new Job();
    TreeState run = newRun();

    // when
    both.onTick(job, run);
    SemaphoreMemory waiting = run.get(NodeId.root(), (SemaphoreMemory) null);
    permits.release("repo", "repo-1", other.runId(), NodeId.root());
    both.onTick(job, run);

    // then: "repo" comes first, so the team slot isn't held while waiting for it
    assertThat(waiting.waitingFor().name()).isEqualTo("repo");
    assertThat(waiting.acquired()).isZero();
    assertThat(job.bodyTicks).isEqualTo(1);
    assertThat(status("team", "team-1").holders()).extracting(PermitHolder::runId).containsExactly(run.runId());
    assertThat(status("repo", "repo-1").holders()).extracting(PermitHolder::runId).containsExactly(run.runId());
  }

  @Test
  void keepsEarlierSlotsWhileWaitingForLaterOnes() {
    // given: the team slot is free, the repo slot is taken
    JabetNode<Job, ?> both = Jabet.tree(services, root -> root.semaphore(List.of(
            Permit.of("a-team", bb -> bb.team, 1),
            Permit.of("b-repo", bb -> bb.repo, 1)),
        body -> body.actionWithResult(bb -> bb.result)));
    permits.acquire("b-repo", "repo-1", 1, RunId.random(), NodeId.root());
    TreeState run = newRun();

    // when
    both.onTick(new Job(), run);
    List<PermitHolder> heldWhileWaiting = status("a-team", "team-1").holders();
    both.cancel(run);

    // then
    assertThat(heldWhileWaiting).extracting(PermitHolder::runId).containsExactly(run.runId());
    assertThat(status("a-team", "team-1").holders()).isEmpty();
    assertThat(status("b-repo", "repo-1").waiters()).isEmpty();
  }

  @Test
  void readsTheLimitFromTheBlackboardWhenStarting() {
    // given
    JabetNode<Job, ?> configured = perTeam(Permit.of("sandbox", bb -> bb.team, bb -> bb.limit));
    Job first = new Job();
    first.limit = 2;
    Job second = new Job();
    second.limit = 2;

    // when
    configured.onTick(first, newRun());
    configured.onTick(second, newRun());

    // then
    assertThat(second.bodyTicks).isEqualTo(1);
    assertThat(status("sandbox", "team-1").limit()).isEqualTo(2);
  }

  @Test
  void retriesLaterWhenTheStoreFails() {
    // given
    AtomicBoolean down = new AtomicBoolean(true);
    Permits flaky = new Permits() {
      private final Permits delegate = permits.handle(id -> {});

      @Override
      public PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
        if (down.get()) {
          throw new IllegalStateException("store unavailable");
        }
        return delegate.acquire(name, key, limit, runId, nodeId);
      }

      @Override
      public void release(String name, String key, RunId runId, NodeId nodeId) {
        if (down.get()) {
          throw new IllegalStateException("store unavailable");
        }
        delegate.release(name, key, runId, nodeId);
      }
    };
    TreeState run = new TreeState();
    run.usePermits(flaky);
    Job job = new Job();
    job.result = TickResult.SUCCESS;

    // when
    TickResult first = tree.onTick(job, run);
    var retryAt = run.takeWakeUpRequest();
    down.set(false);
    tree.onTick(job, run); // acquires, runs the body, releases
    down.set(true);
    TickResult unchanged = tree.onTick(job, run);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(retryAt).isEqualTo(clock.instant().plus(JabetSemaphore.STORE_RETRY));
    assertThat(run.lastFailure()).isEmpty();
    assertThat(job.bodyTicks).isEqualTo(1);
    assertThat(unchanged).as("a new start fails to acquire again").isEqualTo(TickResult.RUNNING);
  }

  @Test
  void retriesTheReleaseAndThenReturnsTheBodyResult() {
    // given
    AtomicBoolean releaseFails = new AtomicBoolean(true);
    Permits delegate = permits.handle(id -> {});
    Permits flaky = new Permits() {
      @Override
      public PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
        return delegate.acquire(name, key, limit, runId, nodeId);
      }

      @Override
      public void release(String name, String key, RunId runId, NodeId nodeId) {
        if (releaseFails.get()) {
          throw new IllegalStateException("store unavailable");
        }
        delegate.release(name, key, runId, nodeId);
      }
    };
    TreeState run = new TreeState();
    run.usePermits(flaky);
    Job job = new Job();
    job.result = TickResult.SUCCESS;

    // when
    TickResult releasing = tree.onTick(job, run);
    releaseFails.set(false);
    TickResult result = tree.onTick(job, run);

    // then
    assertThat(releasing).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(job.bodyTicks).as("the body isn't ticked again").isEqualTo(1);
    assertThat(permits.status("sandbox")).isEmpty();
    assertThat(run.isEmpty()).isTrue();
  }

  @Test
  void nullKeyFailsTheNode() {
    // given
    Job job = new Job();
    job.team = null;
    TreeState run = newRun();

    // when
    TickResult result = tree.onTick(job, run);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(run.lastFailure()).hasValueSatisfying(failure -> assertThat(failure.message()).contains("null"));
    assertThat(job.bodyTicks).isZero();
    assertThat(run.isEmpty()).isTrue();
  }

  @Test
  void recordsTheWaitTime() {
    // given
    Job first = new Job();
    TreeState firstRun = newRun();
    TreeState secondRun = newRun();
    tree.onTick(first, firstRun);
    tree.onTick(new Job(), secondRun);

    // when
    clock.advance(Duration.ofSeconds(5));
    first.result = TickResult.SUCCESS;
    tree.onTick(first, firstRun);
    tree.onTick(new Job(), secondRun);

    // then
    var timer = registry.get(JabetMetrics.PERMIT_WAIT).tag(JabetMetrics.TAG_NAME, "sandbox").timer();
    assertThat(timer.count()).isEqualTo(2);
    assertThat(timer.max(java.util.concurrent.TimeUnit.SECONDS)).isEqualTo(5.0);
  }

  /** A body with memory: a step that counts starts, then one that returns {@code bb.result}. */
  private final JabetNode<Job, ?> restartable = Jabet.tree(services, root -> root.semaphore(
      Permit.of("sandbox", (Job bb) -> bb.team, 1).acquireTimeout(Duration.ofMinutes(1)),
      body -> body.sequence(steps -> steps
          .action(bb -> bb.bodyStarts++)
          .actionWithResult(bb -> {
            bb.bodyTicks++;
            return bb.result;
          }))));

  /** The state as a new owner loads it: same memory, transient parts reset. */
  private TreeState reload(TreeState run, Permits handle) {
    TreeState loaded = TreeState.restore(run.runId(), run.tree(), run.memorySnapshot());
    loaded.usePermits(handle);
    return loaded;
  }

  /** Counts the acquire calls on top of the shared table. */
  private Permits counting(AtomicInteger acquires) {
    Permits delegate = permits.handle(granted::add);
    return new Permits() {
      @Override
      public PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
        acquires.incrementAndGet();
        return delegate.acquire(name, key, limit, runId, nodeId);
      }

      @Override
      public void release(String name, String key, RunId runId, NodeId nodeId) {
        delegate.release(name, key, runId, nodeId);
      }
    };
  }

  @Test
  void checksTheHeldSlotOnceAfterALoad() {
    // given
    Job job = new Job();
    TreeState run = newRun();
    AtomicInteger acquires = new AtomicInteger();
    tree.onTick(job, run);
    TreeState loaded = reload(run, counting(acquires));

    // when
    TickResult first = tree.onTick(job, loaded);
    TickResult second = tree.onTick(job, loaded);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.RUNNING);
    assertThat(acquires).as("one check per load, not per tick").hasValue(1);
    assertThat(job.bodyTicks).isEqualTo(3);
    assertThat(status("sandbox", "team-1").holders()).extracting(PermitHolder::runId)
        .containsExactly(run.runId());
    assertThat(registry.find(JabetMetrics.PERMIT_LOST).counter()).isNull();
  }

  @Test
  void doesNotCheckSlotsItTookInTheSameLoad() {
    // given
    Job job = new Job();
    AtomicInteger acquires = new AtomicInteger();
    TreeState run = new TreeState();
    run.usePermits(counting(acquires));

    // when
    tree.onTick(job, run);
    tree.onTick(job, run);

    // then
    assertThat(acquires).hasValue(1);
    assertThat(job.bodyTicks).isEqualTo(2);
  }

  @Test
  void lostSlotCancelsTheBodyAndWaitsForTheSlotAgain() {
    // given: the saved state holds the slot, but the store gave it to another run
    Job job = new Job();
    TreeState run = newRun();
    restartable.onTick(job, run);
    permits.release("sandbox", "team-1", run.runId(), NodeId.root());
    Job other = new Job();
    TreeState otherRun = newRun();
    restartable.onTick(other, otherRun);
    clock.advance(Duration.ofMinutes(5));
    TreeState loaded = reload(run, permits.handle(granted::add));

    // when
    TickResult waiting = restartable.onTick(job, loaded);
    var memoryWhileWaiting = loaded.memorySnapshot();
    var wakeUp = loaded.takeWakeUpRequest();
    int startsWhileWaiting = job.bodyStarts;
    other.result = TickResult.SUCCESS;
    restartable.onTick(other, otherRun);
    TickResult restarted = restartable.onTick(job, loaded);

    // then
    assertThat(waiting).isEqualTo(TickResult.RUNNING);
    assertThat(memoryWhileWaiting).as("the body's memory is gone").containsOnlyKeys(NodeId.root());
    assertThat(memoryWhileWaiting.get(NodeId.root()))
        .hasToString("waiting for slot sandbox=team-1, position 1");
    assertThat(wakeUp).as("a new acquire timeout").isEqualTo(clock.instant().plus(Duration.ofMinutes(1)));
    assertThat(startsWhileWaiting).isEqualTo(1);
    assertThat(restarted).isEqualTo(TickResult.RUNNING);
    assertThat(job.bodyStarts).as("the body starts from scratch").isEqualTo(2);
    assertThat(status("sandbox", "team-1").holders()).extracting(PermitHolder::runId)
        .containsExactly(run.runId());
    assertThat(registry.get(JabetMetrics.PERMIT_LOST).tag(JabetMetrics.TAG_NAME, "sandbox").counter()
        .count()).isEqualTo(1.0);
  }

  @Test
  void lostEarlierSlotWhileWaitingFallsBackToIt() {
    // given: the node holds the team slot and waits for the repo slot; then it loses the team slot
    JabetNode<Job, ?> both = Jabet.tree(services, root -> root.semaphore(List.of(
            Permit.of("a-team", bb -> bb.team, 1),
            Permit.of("b-repo", bb -> bb.repo, 1)),
        body -> body.actionWithResult(bb -> bb.result)));
    permits.acquire("b-repo", "repo-1", 1, RunId.random(), NodeId.root());
    TreeState run = newRun();
    both.onTick(new Job(), run);
    permits.release("a-team", "team-1", run.runId(), NodeId.root());
    permits.acquire("a-team", "team-1", 1, RunId.random(), NodeId.root());
    TreeState loaded = reload(run, permits.handle(granted::add));

    // when
    TickResult result = both.onTick(new Job(), loaded);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(loaded.get(NodeId.root(), (SemaphoreMemory) null))
        .hasToString("waiting for slot a-team=team-1, position 1");
    assertThat(status("a-team", "team-1").waiters()).extracting(PermitHolder::runId)
        .containsExactly(run.runId());
    assertThat(status("b-repo", "repo-1").waiters()).as("left the later queue").isEmpty();
  }

  @Test
  void checksAgainOnTheNextTickWhenTheStoreFails() {
    // given
    Job job = new Job();
    TreeState run = newRun();
    tree.onTick(job, run);
    AtomicBoolean down = new AtomicBoolean(true);
    Permits delegate = permits.handle(granted::add);
    TreeState loaded = reload(run, new Permits() {
      @Override
      public PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId) {
        if (down.get()) {
          throw new IllegalStateException("store unavailable");
        }
        return delegate.acquire(name, key, limit, runId, nodeId);
      }

      @Override
      public void release(String name, String key, RunId runId, NodeId nodeId) {
        delegate.release(name, key, runId, nodeId);
      }
    });

    // when
    TickResult failing = tree.onTick(job, loaded);
    var retryAt = loaded.takeWakeUpRequest();
    int bodyTicksWhileDown = job.bodyTicks;
    down.set(false);
    TickResult checked = tree.onTick(job, loaded);

    // then
    assertThat(failing).isEqualTo(TickResult.RUNNING);
    assertThat(retryAt).isEqualTo(clock.instant().plus(JabetSemaphore.STORE_RETRY));
    assertThat(bodyTicksWhileDown).as("the body waits for the check").isEqualTo(1);
    assertThat(checked).isEqualTo(TickResult.RUNNING);
    assertThat(job.bodyTicks).isEqualTo(2);
  }

  @Test
  void validatesTheDefinition() {
    assertThatThrownBy(() -> Permit.of("sandbox", (Job bb) -> bb.team, 0))
        .isInstanceOf(JabetException.class).hasMessageContaining("at least 1");
    assertThatThrownBy(() -> Permit.of(" ", (Job bb) -> bb.team, 1))
        .isInstanceOf(JabetException.class);
    assertThatThrownBy(() -> Permit.of("sandbox", (Job bb) -> bb.team, 1).acquireTimeout(Duration.ZERO))
        .isInstanceOf(JabetException.class);
    assertThatThrownBy(() -> Jabet.<Job>tree(root -> root.semaphore(List.of(), body -> body.action(bb -> {}))))
        .isInstanceOf(JabetException.class).hasMessageContaining("root");
  }
}
