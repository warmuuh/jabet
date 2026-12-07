package com.github.warmuuh.jabet.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.Permit;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.PermitHolder;
import com.github.warmuuh.jabet.spi.PermitStatus;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Semaphores in the runtime: wake-ups by grant, release at the end of a run, unloading and
 * takeover. The idle interval is long, so every wake-up must be event-driven.
 */
class JabetRuntimeSemaphoreTest {

  private static final String TREE = "limited";
  private static final String SANDBOX = "sandbox";

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor)
      .withMeterRegistry(registry);
  private final InMemoryRunStore store = new InMemoryRunStore();
  private final JabetCodec codec = new JavaSerializationCodec();
  private final List<JabetRuntime> runtimes = new ArrayList<>();

  /** One slot for all runs; "quick" runs succeed right away, the others wait for an event. */
  private final JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
      .semaphore(Permit.of(SANDBOX, bb -> "all", 1), body -> body
          .selector(steps -> steps
              .condition(bb -> bb.getIncidentId().startsWith("quick"))
              .awaitEvent(String.class, (bb, event) -> bb.getLog().add(event)))));

  private static final String INTERRUPTED = "interrupted";
  private static final Duration LEASE = Duration.ofSeconds(30);

  /** Store that measures leases with a clock the test moves, so leases of interrupted runs expire. */
  private final MutableClock storeClock = new MutableClock();
  private final InMemoryRunStore clockedStore = new InMemoryRunStore(storeClock);
  private final AtomicBoolean interruptNextBody = new AtomicBoolean();

  /** Like {@link #tree}, but the body logs each start and can interrupt the run's thread once. */
  private final JabetNode<Investigation, ?> interruptible = Jabet.tree(services, root -> root
      .semaphore(Permit.of(SANDBOX, bb -> "all", 1), body -> body
          .sequence(steps -> steps
              .action(bb -> {
                bb.getLog().add("body started");
                if (interruptNextBody.getAndSet(false)) {
                  Thread.currentThread().interrupt();
                }
              })
              .awaitEvent(String.class, (bb, event) -> bb.getLog().add(event)))));

  @AfterEach
  void close() {
    runtimes.forEach(JabetRuntime::close);
  }

  @Test
  void withoutPersistenceWaitingRunStartsWhenTheHolderFinishes() throws Exception {
    // given
    JabetRuntime runtime = track(JabetRuntime.builder(services).idleInterval(Duration.ofMinutes(1)).build()
        .register(TREE, tree, Investigation.class));
    JabetRun<Investigation> first = runtime.start(TREE, new Investigation("INC-1"));
    await(() -> holders(runtime).contains(first.id()));
    JabetRun<Investigation> second = runtime.start(TREE, new Investigation("INC-2"));
    await(() -> waiters(runtime).contains(second.id()));
    second.signal("for second"); // stays in the inbox while it waits

    // when
    runtime.refreshClusterMetrics();
    double waiting = registry.get(JabetMetrics.CLUSTER_PERMITS_WAITING).tag(JabetMetrics.TAG_NAME, SANDBOX)
        .gauge().value();
    first.signal("for first");

    // then
    assertThat(first.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    FinishedRun<Investigation> finished = second.awaitResult().get(5, TimeUnit.SECONDS);
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("for second");
    assertThat(waiting).isEqualTo(1.0);
    assertThat(runtime.permitStatus(SANDBOX)).isEmpty();
  }

  @Test
  void cancellingTheHolderHandsTheSlotOn() throws Exception {
    // given
    JabetRuntime pod = pod("pod-a", null);
    JabetRun<Investigation> holder = pod.start(TREE, new Investigation("INC-1"));
    await(() -> holders(pod).contains(holder.id()));
    JabetRun<Investigation> waiter = pod.start(TREE, new Investigation("quick-2"));
    await(() -> waiters(pod).contains(waiter.id()));

    // when
    holder.cancel();

    // then
    assertThat(holder.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(waiter.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(pod.permitStatus(SANDBOX)).isEmpty();
  }

  @Test
  void parkedWaiterOnAnotherPodIsLoadedByTheGrant() throws Exception {
    // given: pod-a's run holds the slot, pod-b's run waits and gets unloaded
    JabetRuntime podA = pod("pod-a", null);
    JabetRuntime podB = pod("pod-b", Duration.ofMillis(100));
    JabetRun<Investigation> holder = podA.start(TREE, new Investigation("INC-1"));
    await(() -> holders(podA).contains(holder.id()));
    JabetRun<Investigation> waiter = podB.start(TREE, new Investigation("quick-2"));
    await(() -> waiters(podB).contains(waiter.id()));
    await(() -> !podB.isLoaded(waiter.id()));

    // when
    holder.signal("done");

    // then
    assertThat(holder.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(waiter.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(store.pendingEvents(waiter.id())).isEmpty();
  }

  @Test
  void theSlotMovesWithTheRunOnTakeover() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a", null);
    JabetRuntime podB = pod("pod-b", null);
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> holders(podA).contains(run.id()));

    // when: pod-a shuts down, pod-b takes the run over
    podA.close();
    podB.recoverRuns();
    await(() -> podB.isLoaded(run.id()));
    List<RunId> holdersAfterTakeover = holders(podB);
    JabetRun<Investigation> onB = podB.run(run.id());
    onB.signal("on pod-b");

    // then
    FinishedRun<Investigation> finished = onB.awaitResult().get(5, TimeUnit.SECONDS);
    assertThat(holdersAfterTakeover).containsExactly(run.id());
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("on pod-b");
    assertThat(podB.permitStatus(SANDBOX)).isEmpty();
  }

  @Test
  void runEndReleasesWhatTheTreeDidNotRelease() throws Exception {
    // given: the holder run also queues for a slot its tree never releases (like a release that
    // failed on cancel), ahead of another run
    JabetRuntime pod = pod("pod-a", null);
    JabetRun<Investigation> holder = pod.start(TREE, new Investigation("INC-1"));
    await(() -> holders(pod).contains(holder.id()));
    store.acquirePermit(SANDBOX, "all", 1, holder.id(), new NodeId("root/9"));
    JabetRun<Investigation> waiter = pod.start(TREE, new Investigation("quick-2"));
    await(() -> waiters(pod).contains(waiter.id()));

    // when: the node's release hands its slot to root/9, the terminal save frees that one
    holder.signal("done");

    // then
    assertThat(holder.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(waiter.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(pod.permitStatus(SANDBOX)).isEmpty();
  }

  @Test
  void interruptedRunKeepsItsSlotForTheNextOwner() throws Exception {
    // given: the run's thread is interrupted after the tick that took the slot was saved
    JabetRuntime podA = clockedPod("pod-a");
    JabetRuntime podB = clockedPod("pod-b");
    interruptNextBody.set(true);
    JabetRun<Investigation> run = podA.start(INTERRUPTED, new Investigation("INC-1"));
    await(() -> !podA.isLoaded(run.id()));
    List<RunId> holdersAfterInterrupt = holders(podA);

    // when: the lease expires and pod-b takes the run over
    storeClock.advance(LEASE.plusSeconds(1));
    int recovered = podB.recoverRuns();
    podB.run(run.id()).signal("on pod-b");

    // then
    FinishedRun<Investigation> finished = podB.<Investigation>run(run.id()).awaitResult()
        .get(5, TimeUnit.SECONDS);
    assertThat(holdersAfterInterrupt).containsExactly(run.id());
    assertThat(recovered).isEqualTo(1);
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("body started", "on pod-b");
    assertThat(registry.get(JabetMetrics.RUNS_LOST).tag(JabetMetrics.TAG_REASON, "interrupted")
        .counter().count()).isEqualTo(1.0);
    assertThat(registry.find(JabetMetrics.PERMIT_LOST).counter()).isNull();
    assertThat(podB.permitStatus(SANDBOX)).isEmpty();
  }

  @Test
  void bodyWaitsAgainWhenItsSlotWasLostUnderTheSavedState() throws Exception {
    // given: the saved state of an interrupted run holds the slot, but the store lost it, and
    // another run took it
    JabetRuntime podA = clockedPod("pod-a");
    JabetRuntime podB = clockedPod("pod-b");
    interruptNextBody.set(true);
    JabetRun<Investigation> first = podA.start(INTERRUPTED, new Investigation("INC-1"));
    await(() -> !podA.isLoaded(first.id()));
    clockedStore.releasePermit(SANDBOX, "all", first.id(), NodeId.root());
    storeClock.advance(LEASE.plusSeconds(1));
    JabetRun<Investigation> second = podA.start(INTERRUPTED, new Investigation("INC-2"));
    await(() -> holders(podA).contains(second.id()));

    // when: pod-b takes the first run over
    int recovered = podB.recoverRuns();
    await(() -> waiters(podB).contains(first.id()));
    List<RunId> holdersWhileWaiting = holders(podB);
    second.signal("for second");
    FinishedRun<Investigation> secondFinished = second.awaitResult().get(5, TimeUnit.SECONDS);
    await(() -> holders(podB).contains(first.id()));
    first.signal("for first");

    // then: the first body restarted from scratch once it had the slot again
    FinishedRun<Investigation> firstFinished = first.awaitResult().get(5, TimeUnit.SECONDS);
    assertThat(recovered).isEqualTo(1);
    assertThat(holdersWhileWaiting).containsExactly(second.id());
    assertThat(secondFinished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(firstFinished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(firstFinished.blackboard().getLog())
        .containsExactly("body started", "body started", "for first");
    assertThat(registry.get(JabetMetrics.PERMIT_LOST).tag(JabetMetrics.TAG_NAME, SANDBOX)
        .counter().count()).isEqualTo(1.0);
    assertThat(podB.permitStatus(SANDBOX)).isEmpty();
  }

  private JabetRuntime clockedPod(String name) {
    return track(JabetRuntime.builder(services)
        .persistence(clockedStore, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .leaseDuration(LEASE)
        .keepRunsLoaded()
        .recoverAutomatically(false)
        .build()
        .register(INTERRUPTED, interruptible, Investigation.class));
  }

  private List<RunId> holders(JabetRuntime runtime) {
    return runtime.permitStatus(SANDBOX).stream().flatMap(status -> status.holders().stream())
        .map(PermitHolder::runId).toList();
  }

  private List<RunId> waiters(JabetRuntime runtime) {
    return runtime.permitStatus(SANDBOX).stream().map(PermitStatus::waiters).flatMap(List::stream)
        .map(PermitHolder::runId).toList();
  }

  private JabetRuntime pod(String name, Duration unloadAfter) {
    JabetRuntime.Builder builder = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false);
    if (unloadAfter != null) {
      builder.unloadAfter(unloadAfter);
    } else {
      builder.keepRunsLoaded();
    }
    return track(builder.build().register(TREE, tree, Investigation.class));
  }

  private JabetRuntime track(JabetRuntime runtime) {
    runtimes.add(runtime);
    return runtime;
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(5);
    while (!condition.getAsBoolean()) {
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError("condition not met within 5 seconds");
      }
      Thread.sleep(1);
    }
  }
}
