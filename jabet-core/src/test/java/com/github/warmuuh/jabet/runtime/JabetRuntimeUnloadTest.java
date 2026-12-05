package com.github.warmuuh.jabet.runtime;

import static com.github.warmuuh.jabet.metrics.JabetMetrics.RUNS_RELOADED;
import static com.github.warmuuh.jabet.metrics.JabetMetrics.RUNS_UNLOADED;
import static com.github.warmuuh.jabet.metrics.JabetMetrics.TAG_REASON;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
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
 * Unloading of waiting runs ({@code unloadAfter}). Unloading is time-based, so these tests use short
 * real durations; the idle interval is long, so every reload must be event-driven.
 */
class JabetRuntimeUnloadTest {

  private static final String TREE = "waiting";
  private static final Duration UNLOAD_AFTER = Duration.ofMillis(100);

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final JabetServices meteredServices = services.withMeterRegistry(registry);
  private final InMemoryRunStore store = new InMemoryRunStore();
  private final JabetCodec codec = new JavaSerializationCodec();
  private final List<JabetRuntime> runtimes = new ArrayList<>();

  @AfterEach
  void close() {
    runtimes.forEach(JabetRuntime::close);
  }

  @Test
  void unloadsWaitingRunAndLoadsItAgainOnSignal() throws Exception {
    // given
    JabetRuntime pod = pod("pod-a", meteredServices, approvalTree(meteredServices));
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));

    // when: through the handle, which keeps working
    await(() -> !pod.isLoaded(run.id()));
    boolean delivered = run.signal("approved by alice");

    // then
    assertThat(delivered).isTrue();
    FinishedRun<Investigation> finished = run.awaitResult().get(5, TimeUnit.SECONDS);
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("approved by alice");
    assertThat(registry.get(RUNS_UNLOADED).counter().count()).isEqualTo(1);
    assertThat(registry.get(RUNS_RELOADED).tag(TAG_REASON, "event").counter().count()).isEqualTo(1);
  }

  @Test
  void loadsUnloadedRunAgainWhenItsTaskFinishes() throws Exception {
    // given
    JabetRuntime pod = pod("pod-a", services, taskTree(services));
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-2"));
    await(() -> executor.pendingTasks().size() == 1);

    // when
    await(() -> !pod.isLoaded(run.id()));
    executor.completeAll();

    // then
    FinishedRun<Investigation> finished = pod.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("hypothesis for INC-2");
  }

  @Test
  void loadsUnloadedRunAgainAtItsDeadline() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(meteredServices, root -> root
        .sequence(seq -> seq
            .delay(Duration.ofSeconds(1))
            .action(bb -> bb.getLog().add("waited"))));
    JabetRuntime pod = pod("pod-a", meteredServices, tree);

    // when
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-3"));
    await(() -> !pod.isLoaded(run.id()));

    // then
    FinishedRun<Investigation> finished = pod.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);
    assertThat(finished.blackboard().getLog()).containsExactly("waited");
    assertThat(registry.get(RUNS_RELOADED).tag(TAG_REASON, "deadline").counter().count()).isEqualTo(1);
  }

  @Test
  void keepsRunLoadedWhoseDeadlineIsClose() throws Exception {
    // given: the delay ends before unloading would pay off
    JabetNode<Investigation, ?> tree = Jabet.tree(meteredServices, root -> root
        .sequence(seq -> seq
            .delay(Duration.ofMillis(150))
            .action(bb -> bb.getLog().add("waited"))));
    JabetRuntime pod = runtime("pod-a", meteredServices, tree, Duration.ofSeconds(1));

    // when
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-4"));

    // then
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(registry.find(RUNS_UNLOADED).counter()).isNull();
  }

  @Test
  void keepsPollingRunLoaded() throws Exception {
    // given: an action that only finishes on a later idle tick
    AtomicBoolean done = new AtomicBoolean();
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .actionWithResult(bb -> done.get() ? TickResult.SUCCESS : TickResult.RUNNING));
    JabetRuntime pod = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner("pod-a")
        .idleInterval(Duration.ofMillis(20))
        .unloadAfter(UNLOAD_AFTER)
        .recoverAutomatically(false)
        .build()
        .register(TREE, tree, Investigation.class);
    runtimes.add(pod);

    // when
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-5"));
    Thread.sleep(UNLOAD_AFTER.multipliedBy(3).toMillis()); // long enough to unload it
    done.set(true);

    // then: it noticed on an idle tick, without being unloaded
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
  }

  @Test
  void sweepLoadsRunWithEventThatTheParkingPodMissed() throws Exception {
    // given: pod A parked the run and is gone
    JabetRuntime podA = pod("pod-a", services, approvalTree(services));
    JabetRuntime podB = pod("pod-b", services, approvalTree(services));
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-6"));
    await(() -> !podA.isLoaded(run.id()));
    podA.close();
    podB.signal(run.id(), "approved by bob"); // pod B didn't park it, so it ignores the notification

    // when
    int reloaded = podB.reloadParkedRuns();

    // then
    assertThat(reloaded).isEqualTo(1);
    FinishedRun<Investigation> finished = podB.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);
    assertThat(finished.blackboard().getLog()).containsExactly("approved by bob");
  }

  @Test
  void sweepLoadsRunWhoseTaskFinishedWhileNoPodCared() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a", services, taskTree(services));
    JabetRuntime podB = pod("pod-b", services, taskTree(services));
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-7"));
    await(() -> executor.pendingTasks().size() == 1);
    await(() -> !podA.isLoaded(run.id()));
    podA.close();
    int beforeTaskFinished = podB.reloadParkedRuns();
    executor.completeAll();

    // when
    int reloaded = podB.reloadParkedRuns();

    // then
    assertThat(beforeTaskFinished).isZero();
    assertThat(reloaded).isEqualTo(1);
    FinishedRun<Investigation> finished = podB.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);
    assertThat(finished.blackboard().getLog()).containsExactly("hypothesis for INC-7");
  }

  @Test
  void parkedRunIsNotTakenOver() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a", services, approvalTree(services));
    JabetRuntime podB = pod("pod-b", services, approvalTree(services));
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-8"));
    await(() -> !podA.isLoaded(run.id()));

    // when
    int recovered = podB.recoverRuns();
    int reloaded = podB.reloadParkedRuns();

    // then
    assertThat(recovered).isZero();
    assertThat(reloaded).isZero();
    assertThat(podB.isLoaded(run.id())).isFalse();
  }

  @Test
  void unloadsAfterThreeLeaseDurationsByDefault() throws Exception {
    // given
    JabetRuntime pod = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner("pod-a")
        .idleInterval(Duration.ofMinutes(1))
        .leaseDuration(Duration.ofMillis(100))
        .recoverAutomatically(false)
        .build()
        .register(TREE, approvalTree(services), Investigation.class);
    runtimes.add(pod);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-9"));
    Instant started = Instant.now();

    // when
    await(() -> !pod.isLoaded(run.id()));

    // then
    assertThat(Duration.between(started, Instant.now())).isGreaterThanOrEqualTo(Duration.ofMillis(300));
  }

  @Test
  void keepsRunsLoadedWhenTurnedOff() throws Exception {
    // given
    JabetRuntime pod = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner("pod-a")
        .idleInterval(Duration.ofMillis(20))
        .leaseDuration(Duration.ofMillis(50))
        .keepRunsLoaded()
        .recoverAutomatically(false)
        .build()
        .register(TREE, approvalTree(services), Investigation.class);
    runtimes.add(pod);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-10"));

    // when
    Thread.sleep(500); // more than 3 lease durations
    boolean loaded = pod.isLoaded(run.id());
    pod.signal(run.id(), "approved by carol");

    // then
    assertThat(loaded).isTrue();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
  }

  @Test
  void cancelsUnloadedRun() throws Exception {
    // given
    JabetRuntime pod = pod("pod-a", meteredServices, approvalTree(meteredServices));
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-11"));
    await(() -> !pod.isLoaded(run.id()));

    // when
    boolean cancelled = run.cancel();

    // then
    assertThat(cancelled).isTrue();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(store.pendingEvents(run.id())).isEmpty();
    assertThat(registry.get(RUNS_RELOADED).tag(TAG_REASON, "event").counter().count()).isEqualTo(1);
  }

  @Test
  void sweepCancelsParkedRunOfAPodThatIsGone() throws Exception {
    // given: pod A parked the run and is gone
    JabetRuntime podA = pod("pod-a", services, taskTree(services));
    JabetRuntime podB = pod("pod-b", services, taskTree(services));
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-12"));
    await(() -> executor.pendingTasks().size() == 1);
    await(() -> !podA.isLoaded(run.id()));
    podA.close();

    // when
    boolean cancelled = podB.cancel(run.id());
    int reloaded = podB.reloadParkedRuns();

    // then
    assertThat(cancelled).isTrue();
    assertThat(reloaded).isEqualTo(1);
    assertThat(podB.awaitResult(run.id()).get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(executor.pendingTasks()).isEmpty(); // the task was cancelled with the run
  }

  @Test
  void needsPersistence() {
    assertThatThrownBy(() -> JabetRuntime.builder(services).unloadAfter(UNLOAD_AFTER).build())
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("persistence");
  }

  private JabetNode<Investigation, ?> approvalTree(JabetServices services) {
    return Jabet.tree(services, root -> root
        .awaitEvent(String.class, (bb, approval) -> bb.getLog().add(approval)));
  }

  private JabetNode<Investigation, ?> taskTree(JabetServices services) {
    return Jabet.tree(services, root -> root
        .asyncAction(Investigation::getIncidentId, incident -> "hypothesis for " + incident,
            (bb, hypothesis) -> bb.getLog().add(hypothesis)));
  }

  private JabetRuntime pod(String name, JabetServices services, JabetNode<Investigation, ?> tree) {
    return runtime(name, services, tree, UNLOAD_AFTER);
  }

  private JabetRuntime runtime(String name, JabetServices services, JabetNode<Investigation, ?> tree,
      Duration unloadAfter) {
    JabetRuntime runtime = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .unloadAfter(unloadAfter)
        .recoverAutomatically(false)
        .build()
        .register(TREE, tree, Investigation.class);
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
