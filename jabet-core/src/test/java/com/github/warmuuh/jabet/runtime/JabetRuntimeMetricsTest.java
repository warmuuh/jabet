package com.github.warmuuh.jabet.runtime;

import static com.github.warmuuh.jabet.metrics.JabetMetrics.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import com.github.warmuuh.jabet.support.FlakyRunStore;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class JabetRuntimeMetricsTest {

  private static final String TREE = "investigation";

  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults()
      .withTaskExecutor(executor).withMeterRegistry(registry);
  private final InMemoryRunStore store = new InMemoryRunStore();
  private final JabetCodec codec = new JavaSerializationCodec();
  private final List<JabetRuntime> runtimes = new ArrayList<>();

  private final JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
      .sequence(seq -> seq
          .action(bb -> bb.getLog().add("loaded"))
          .asyncAction(Investigation::getIncidentId, id -> "hypothesis for " + id,
              (bb, hypothesis) -> bb.getLog().add(hypothesis)).kind("llm")));
  private final TreeRef ref = new TreeRef(TREE, 1, JabetTrees.fingerprint(tree));

  @AfterEach
  void close() {
    runtimes.forEach(JabetRuntime::close);
  }

  @Test
  void reportsRunsTicksAndTasks() throws Exception {
    // given
    JabetRuntime runtime = local(tree);
    JabetRun<Investigation> run = runtime.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    double activeWhileRunning = registry.get(RUNS_ACTIVE).tags(treeTags(ref)).gauge().value();

    // when
    executor.completeAll();
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(activeWhileRunning).isEqualTo(1);
    assertThat(registry.get(RUNS_ACTIVE).tags(treeTags(ref)).gauge().value()).isZero();
    assertThat(registry.get(TREES_REGISTERED).tags(treeTags(ref)).tag(TAG_FINGERPRINT, ref.fingerprint())
        .gauge().value()).isEqualTo(1);
    assertThat(registry.get(RUNS_STARTED).tags(treeTags(ref)).counter().count()).isEqualTo(1);
    assertThat(registry.get(RUNS_FINISHED).tags(treeTags(ref)).tag(TAG_STATUS, "succeeded")
        .counter().count()).isEqualTo(1);
    assertThat(registry.get(RUN_DURATION).tags(treeTags(ref)).timer().count()).isEqualTo(1);
    assertThat(registry.get(TICK).tags(treeTags(ref)).tag(TAG_RESULT, "running").timer().count()).isEqualTo(1);
    assertThat(registry.get(TICK).tags(treeTags(ref)).tag(TAG_RESULT, "success").timer().count()).isEqualTo(1);
    assertThat(registry.get(WAKEUPS).tags(treeTags(ref)).tag(TAG_REASON, "task").counter().count()).isEqualTo(1);
    assertThat(registry.get(TASKS_SUBMITTED).tags(treeTags(ref)).tag(TAG_KIND, "llm").counter().count())
        .isEqualTo(1);
    assertThat(registry.get(TASK).tags(treeTags(ref)).tag(TAG_KIND, "llm").tag(TAG_OUTCOME, "success")
        .timer().count()).isEqualTo(1);
    assertThat(registry.get(TASKS_ACTIVE).tags(treeTags(ref)).longTaskTimer().activeTasks()).isZero();
  }

  @Test
  void countsFailuresWithKindExceptionAndNodeKind() throws Exception {
    // given
    JabetNode<Investigation, ?> failing = Jabet.tree(services, root -> root
        .action(bb -> {
          throw new IllegalStateException("tool down");
        }).kind("tool"));
    JabetRuntime runtime = local(failing);

    // when
    RunStatus status = runtime.start(TREE, new Investigation("INC-1")).awaitResult().get(5, TimeUnit.SECONDS)
        .status();

    // then
    assertThat(status).isEqualTo(RunStatus.FAILED);
    TreeRef failingRef = new TreeRef(TREE, 1, JabetTrees.fingerprint(failing));
    assertThat(registry.get(FAILURES).tags(treeTags(failingRef))
        .tag(TAG_KIND, "error").tag(TAG_EXCEPTION, IllegalStateException.class.getName())
        .tag(TAG_NODE_KIND, "tool").counter().count()).isEqualTo(1);
    assertThat(registry.get(RUNS_FINISHED).tags(treeTags(failingRef)).tag(TAG_STATUS, "failed")
        .counter().count()).isEqualTo(1);
  }

  @Test
  void countsSignalledReceivedAndConsumedEvents() throws Exception {
    // given
    JabetNode<Investigation, ?> waiting = Jabet.tree(services, root -> root
        .awaitEvent(String.class, (bb, answer) -> bb.getLog().add(answer)));
    JabetRuntime runtime = local(waiting);
    JabetRun<Investigation> run = runtime.start(TREE, new Investigation("INC-1"));
    TreeRef waitingRef = new TreeRef(TREE, 1, JabetTrees.fingerprint(waiting));
    await(() -> registry.find(TICK).tags(treeTags(waitingRef)).timer() != null); // waits for the event

    // when
    boolean accepted = runtime.signal(run.id(), "approved");
    boolean rejected = runtime.signal(RunId.random(), "approved");
    run.awaitResult().get(5, TimeUnit.SECONDS);

    // then
    assertThat(accepted).isTrue();
    assertThat(rejected).isFalse();
    assertThat(registry.get(EVENTS_SIGNALLED).tag(TAG_TYPE, String.class.getName()).tag(TAG_OUTCOME, "accepted")
        .counter().count()).isEqualTo(1);
    assertThat(registry.get(EVENTS_SIGNALLED).tag(TAG_TYPE, String.class.getName()).tag(TAG_OUTCOME, "rejected")
        .counter().count()).isEqualTo(1);
    assertThat(registry.get(EVENTS_RECEIVED).tags(treeTags(waitingRef)).counter().count()).isEqualTo(1);
    assertThat(registry.get(EVENTS_CONSUMED).tags(treeTags(waitingRef)).tag(TAG_TYPE, String.class.getName())
        .counter().count()).isEqualTo(1);
    assertThat(registry.get(WAKEUPS).tags(treeTags(waitingRef)).tag(TAG_REASON, "event").counter().count())
        .isEqualTo(1);
  }

  @Test
  void reportsSavesStateSizeAndUnchangedTicks() throws Exception {
    // given
    JabetRuntime pod = pod("pod-a", services);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);

    // when: a wake-up without anything new, then the task finishes
    executor.notifyWithoutCompleting(executor.pendingTasks().getFirst());
    await(() -> registry.find(TICKS_UNCHANGED).counter() != null);
    executor.completeAll();
    run.awaitResult().get(5, TimeUnit.SECONDS);
    // the result completes as soon as the store has the finished run, the save is timed right after
    await(() -> registry.get(STORE_SAVE).tags(treeTags(ref)).tag(TAG_OUTCOME, "success").timer().count() == 2);

    // then
    assertThat(registry.get(STORE_SAVE).tags(treeTags(ref)).tag(TAG_OUTCOME, "success").timer().count())
        .isEqualTo(2); // after the first and the last tick
    assertThat(registry.get(STATE_SIZE).tags(treeTags(ref)).tag(TAG_PART, "blackboard").summary().count())
        .isEqualTo(2);
    assertThat(registry.get(CODEC).tags(treeTags(ref)).tag(TAG_OPERATION, "encode").timer().count())
        .isEqualTo(3);
    assertThat(registry.get(TICKS_UNCHANGED).tags(treeTags(ref)).tag(TAG_REASON, "task").counter().count())
        .isEqualTo(1);
  }

  @Test
  void countsHandoversAndTakeovers() throws Exception {
    // given: two pods with their own registries
    SimpleMeterRegistry registryB = new SimpleMeterRegistry();
    JabetRuntime podA = pod("pod-a", services);
    JabetRuntime podB = pod("pod-b", services.withMeterRegistry(registryB));
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);

    // when
    podA.close();
    podB.recoverRuns();

    // then
    assertThat(podB.isLoaded(run.id())).isTrue();
    assertThat(registry.get(RUNS_HANDOVERS).tags(treeTags(ref)).counter().count()).isEqualTo(1);
    assertThat(registryB.get(RUNS_TAKEOVERS).tags(treeTags(ref)).tag(TAG_REASON, "recovered")
        .counter().count()).isEqualTo(1);
    assertThat(registryB.get(CODEC).tags(treeTags(ref)).tag(TAG_OPERATION, "decode").timer().count())
        .isEqualTo(1);
  }

  @Test
  void reportsClusterGaugesFromTheStore() {
    // given: a run of a pod that died, and one of this pod
    RunId orphan = RunId.random();
    store.create(new StoredRun(orphan, ref, codec.encodeState(new TreeState(orphan, ref)),
        codec.encodeBlackboard(new Investigation("INC-1")), 0, RunStatus.ACTIVE), "dead-pod", Duration.ZERO);
    JabetRuntime pod = pod("pod-a", services);
    pod.start(TREE, new Investigation("INC-2"));

    // when
    pod.refreshClusterMetrics();

    // then
    assertThat(registry.get(CLUSTER_RUNS_ACTIVE).tags(treeTags(ref)).gauge().value()).isEqualTo(2);
    assertThat(registry.get(CLUSTER_RUNS_UNOWNED).tags(treeTags(ref)).gauge().value()).isEqualTo(1);
  }

  @Test
  void removesItsGaugesOnClose() {
    // given
    JabetRuntime runtime = local(tree);

    // when
    runtime.close();

    // then
    assertThat(registry.find(TREES_REGISTERED).gauges()).isEmpty();
    assertThat(registry.find(RUNS_ACTIVE).gauges()).isEmpty();
  }

  @Test
  void reportsUnreachableStoreAndStuckRuns() throws Exception {
    // given: a tick that blocks while the clock passes the lease duration
    MutableClock clock = new MutableClock();
    JabetServices clocked = services.withClock(clock);
    CountDownLatch ticking = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    JabetNode<Investigation, ?> blocking = Jabet.tree(clocked, root -> root.action(bb -> {
      ticking.countDown();
      try {
        release.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }));
    FlakyRunStore flaky = new FlakyRunStore(store);
    JabetRuntime runtime = JabetRuntime.builder(clocked).persistence(flaky, codec).owner("pod-a")
        .idleInterval(Duration.ofMinutes(1)).leaseDuration(Duration.ofSeconds(30))
        .recoverAutomatically(false).build().register(TREE, blocking, Investigation.class);
    runtimes.add(runtime);
    RuntimeHealth healthy = runtime.health();
    runtime.start(TREE, new Investigation("INC-1"));
    assertThat(ticking.await(5, TimeUnit.SECONDS)).isTrue();

    // when
    clock.advance(Duration.ofSeconds(31));
    flaky.down(true);
    RuntimeHealth unhealthy = runtime.health();
    flaky.down(false);
    release.countDown();
    runtime.close();

    // then
    assertThat(healthy.healthy()).isTrue();
    assertThat(healthy.activeRuns()).isZero();
    assertThat(unhealthy.healthy()).isFalse();
    assertThat(unhealthy.storeError()).contains("store unavailable");
    assertThat(unhealthy.activeRuns()).isEqualTo(1);
    assertThat(unhealthy.stuckRuns()).isEqualTo(1);
    assertThat(runtime.health().running()).isFalse();
  }

  private JabetRuntime local(JabetNode<Investigation, ?> tree) {
    JabetRuntime runtime = new JabetRuntime(services, Duration.ofMinutes(1)).register(TREE, tree, Investigation.class);
    runtimes.add(runtime);
    return runtime;
  }

  private JabetRuntime pod(String name, JabetServices podServices) {
    JabetRuntime runtime = JabetRuntime.builder(podServices)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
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
