package com.github.warmuuh.jabet.postgres;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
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
  }

  @Test
  void runsInvestigationWithTasksOnAnyPod() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a", false);
    pod("pod-b", false);

    // when
    JabetRun<Investigation> run = podA.start(treeName, new Investigation("INC-1"));
    TickResult result = run.result().get(20, TimeUnit.SECONDS);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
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
    JabetRun<Investigation> runOnB = podB.<Investigation>find(runOnA.id()).orElseThrow();
    releaseWork.countDown();

    // then
    assertThatThrownBy(() -> runOnA.result().get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasMessageContaining("handed over");
    assertThat(recovered).isEqualTo(1);
    assertThat(runOnB.result().get(20, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(codec.decodeBlackboard(store.load(runOnA.id()).orElseThrow().blackboard(),
        Investigation.class).getLog())
        .containsExactly("loaded INC-2", "hypothesis: bad deploy of INC-2 (0.8)");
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
