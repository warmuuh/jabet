package com.github.warmuuh.jabet.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Two "pods" (runtime + executor each) sharing one Postgres database. */
class PostgresMultiPodTest {

  private final DataSource dataSource = PostgresTestDatabase.dataSource();
  private final JabetCodec codec = new JacksonCodec();
  private final PostgresRunStore store = new PostgresRunStore(dataSource);
  private final String treeName = "investigation-" + UUID.randomUUID(); // isolates tests sharing the table
  private final List<AutoCloseable> closeables = new ArrayList<>();
  private final CountDownLatch releaseWork = new CountDownLatch(1);

  @AfterEach
  void close() throws Exception {
    releaseWork.countDown();
    for (AutoCloseable closeable : closeables.reversed()) {
      closeable.close();
    }
    store.close();
  }

  @Test
  void runsInvestigationWithTasksOnAnyPod() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a", false);
    pod("pod-b", false);

    // when
    JabetRun<Investigation> run = podA.start(treeName, new Investigation("INC-1"));
    RunStatus status = run.awaitResult().get(20, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
    StoredRun stored = store.load(run.id()).orElseThrow();
    assertThat(stored.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(codec.decodeBlackboard(stored.blackboard(), Investigation.class).getLog())
        .containsExactly("loaded INC-1", "hypothesis: bad deploy of INC-1 (0.8)");
  }

  @Test
  void anotherPodContinuesRunAfterShutdown() throws Exception {
    // given: the task blocks until released, so the run is in flight when pod A shuts down
    JabetRuntime podA = pod("pod-a", true);
    JabetRuntime podB = pod("pod-b", true);
    JabetRun<Investigation> runOnA = podA.start(treeName, new Investigation("INC-2"));
    awaitTaskRunning();

    // when
    podA.close();
    int recovered = podB.recoverRuns();
    JabetRun<Investigation> runOnB = podB.run(runOnA.id());
    releaseWork.countDown();

    // then
    assertThat(podA.isLoaded(runOnA.id())).isFalse();
    assertThat(podB.isLoaded(runOnA.id())).isTrue();
    assertThat(recovered).isEqualTo(1);
    assertThat(runOnB.awaitResult().get(20, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(codec.decodeBlackboard(store.load(runOnA.id()).orElseThrow().blackboard(),
        Investigation.class).getLog())
        .containsExactly("loaded INC-2", "hypothesis: bad deploy of INC-2 (0.8)");
  }

  @Test
  void deliversEventSignalledOnAnotherPod() throws Exception {
    // given: the run waits for a human answer on pod A
    JabetRuntime podA = pod("pod-a", false);
    JabetRuntime podB = pod("pod-b", false);
    String approvalTree = treeName + "-approval";
    for (JabetRuntime pod : List.of(podA, podB)) {
      pod.register(approvalTree, Jabet.<Investigation>tree(root -> root
          .awaitEvent(Hypothesis.class, (bb, h) -> bb.getLog().add("confirmed: " + h.summary()))),
          Investigation.class);
    }
    JabetRun<Investigation> run = podA.start(approvalTree, new Investigation("INC-3"));

    // when: the answer arrives on pod B (e.g. via a webhook)
    boolean delivered = podB.signal(run.id(), new Hypothesis("bad deploy", 1.0, List.of()));

    // then
    assertThat(delivered).isTrue();
    assertThat(run.awaitResult().get(20, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(codec.decodeBlackboard(store.load(run.id()).orElseThrow().blackboard(),
        Investigation.class).getLog()).containsExactly("confirmed: bad deploy");
    assertThat(store.pendingEvents(run.id())).isEmpty();
  }

  @Test
  void cancelsRunFromAnotherPod() throws Exception {
    // given: the run waits for a human answer on pod A
    JabetRuntime podA = pod("pod-a", false);
    JabetRuntime podB = pod("pod-b", false);
    String approvalTree = treeName + "-approval";
    for (JabetRuntime pod : List.of(podA, podB)) {
      pod.register(approvalTree, Jabet.<Investigation>tree(root -> root
          .awaitEvent(Hypothesis.class, (bb, h) -> bb.getLog().add("confirmed: " + h.summary()))),
          Investigation.class);
    }
    JabetRun<Investigation> run = podA.start(approvalTree, new Investigation("INC-4"));

    // when: e.g. a REST request hits pod B
    boolean cancelled = podB.run(run.id()).cancel();

    // then
    assertThat(cancelled).isTrue();
    assertThat(run.awaitResult().get(20, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(store.pendingEvents(run.id())).isEmpty();
    assertThat(podB.run(run.id()).cancel()).isFalse();
  }

  @Test
  void reportsWorkOfTreesNoLivePodHasAsOrphaned() {
    // given: a pending task and an active run of a tree that no pod has registered
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    PostgresTaskExecutor executor = PostgresTaskExecutor.builder(dataSource, codec)
        .workerName("pod-a").pollInterval(Duration.ofMillis(200)).build();
    closeables.add(executor);
    JabetServices services = JabetServices.defaults().withTaskExecutor(executor).withMeterRegistry(registry);
    JabetRuntime pod = JabetRuntime.builder(services).persistence(store, codec).owner("pod-a-" + treeName)
        .idleInterval(Duration.ofMinutes(1)).recoverAutomatically(false).build()
        .register(treeName, Jabet.<Investigation>tree(services, root -> root.action(bb -> {})),
            Investigation.class);
    closeables.add(pod);
    TreeRef gone = new TreeRef(treeName + "-gone", 1, "0123456789abcdef");
    RunId runId = RunId.random();
    store.create(new StoredRun(runId, gone, codec.encodeState(new TreeState(runId, gone)),
        codec.encodeBlackboard(new Investigation("INC-1")), 0, RunStatus.ACTIVE), "dead-pod", Duration.ZERO);
    executor.submit(new TaskRequest(runId, gone, NodeId.root(), "input"), input -> "result");

    // when
    pod.refreshClusterMetrics();

    // then
    Tags tags = JabetMetrics.treeTags(gone).and(JabetMetrics.TAG_FINGERPRINT, gone.fingerprint());
    assertThat(registry.get(JabetMetrics.CLUSTER_RUNS_ORPHANED).tags(tags).gauge().value()).isEqualTo(1);
    assertThat(registry.get(JabetMetrics.CLUSTER_TASKS_ORPHANED).tags(tags).gauge().value()).isEqualTo(1);
    assertThat(pod.health().orphanedTasks()).containsEntry(gone, 1L); // the table is shared with other tests
    assertThat(pod.livePods()).extracting(LivePod::owner).contains("pod-a-" + treeName);
  }

  private JabetRuntime pod(String name, boolean blockWork) {
    PostgresTaskExecutor executor = PostgresTaskExecutor.builder(dataSource, codec)
        .workerName(name)
        .pollInterval(Duration.ofMillis(200))
        .build();
    closeables.add(executor);
    JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .action(bb -> bb.getLog().add("loaded " + bb.getIncidentId()))
            .asyncAction(Investigation::getIncidentId,
                incidentId -> propose(incidentId, blockWork),
                (bb, hypothesis) -> bb.getLog().add(
                    "hypothesis: " + hypothesis.summary() + " (" + hypothesis.confidence() + ")"))));
    JabetRuntime runtime = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1)) // only event-driven wake-ups
        .recoverAutomatically(false)
        .build()
        .register(treeName, tree, Investigation.class);
    closeables.add(runtime);
    return runtime;
  }

  private Hypothesis propose(String incidentId, boolean block) {
    if (block) {
      try {
        releaseWork.await(20, TimeUnit.SECONDS);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
    return new Hypothesis("bad deploy of " + incidentId, 0.8, List.of());
  }

  @Test
  void releaseOnOnePodWakesTheParkedWaiterOnAnother() throws Exception {
    // given: one slot; pod A's run holds it until it gets an event, pod B's run waits and is unloaded
    String permit = "sandbox-" + UUID.randomUUID();
    String limitedTree = treeName + "-limited";
    List<JabetRuntime> pods = new ArrayList<>();
    for (String name : List.of("pod-a", "pod-b")) {
      JabetRuntime pod = JabetRuntime.builder(JabetServices.defaults()
              .withTaskExecutor(new com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor()))
          .persistence(store, codec)
          .owner(name)
          .idleInterval(Duration.ofMinutes(1))
          .unloadAfter(Duration.ofMillis(200))
          .recoverAutomatically(false)
          .build()
          .register(limitedTree, Jabet.<Investigation>tree(root -> root
              .semaphore(com.github.warmuuh.jabet.core.Permit.of(permit, bb -> "repo-1", 1), body -> body
                  .selector(steps -> steps
                      .condition(bb -> bb.getIncidentId().startsWith("quick"))
                      .awaitEvent(String.class, (bb, event) -> bb.getLog().add(event))))),
              Investigation.class);
      closeables.add(pod);
      pods.add(pod);
    }
    JabetRuntime podA = pods.get(0);
    JabetRuntime podB = pods.get(1);
    JabetRun<Investigation> holder = podA.start(limitedTree, new Investigation("INC-7"));
    awaitCondition(() -> !podA.permitStatus(permit).isEmpty());
    JabetRun<Investigation> waiter = podB.start(limitedTree, new Investigation("quick-8"));
    awaitCondition(() -> podB.permitStatus(permit).stream().anyMatch(status -> !status.waiters().isEmpty()));
    awaitCondition(() -> !podB.isLoaded(waiter.id()));

    // when
    holder.signal("done");

    // then
    assertThat(holder.awaitResult().get(20, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(waiter.awaitResult().get(20, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(podA.permitStatus(permit)).isEmpty();
  }

  private static void awaitCondition(java.util.function.BooleanSupplier condition) throws InterruptedException {
    for (int i = 0; i < 1000; i++) {
      if (condition.getAsBoolean()) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("condition not met within 20 seconds");
  }

  private void awaitTaskRunning() throws InterruptedException {
    Jdbc jdbc = new Jdbc(dataSource);
    for (int i = 0; i < 500; i++) {
      if (jdbc.queryOne("select 1 from jabet_task where tree_name = ? and status = 'RUNNING'",
          row -> 1, treeName).isPresent()) {
        return;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("task did not start");
  }
}
