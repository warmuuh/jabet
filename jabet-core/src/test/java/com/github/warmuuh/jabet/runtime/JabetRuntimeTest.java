package com.github.warmuuh.jabet.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Uses real threads. The idle interval is one minute, so a test only finishes within its 5 second
 * limit if the run is woken up by an event.
 */
class JabetRuntimeTest {

  static final class Investigation {
    boolean abortRequested;
    final List<String> log = new ArrayList<>();
  }

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final JabetRuntime runtime = new JabetRuntime(services, Duration.ofMinutes(1));
  private final Investigation investigation = new Investigation();
  private final CountDownLatch started = new CountDownLatch(1);
  private final CountDownLatch interrupted = new CountDownLatch(1);

  @AfterEach
  void close() {
    runtime.close();
    executor.close();
  }

  @Test
  void runsTreeToCompletion() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .action(bb -> bb.log.add("load"))
            .asyncAction(bb -> "incident", i -> "hypothesis for " + i, (bb, h) -> bb.log.add(h))
            .asyncAction(bb -> "hypothesis", h -> "evidence", (bb, e) -> bb.log.add(e))));

    // when
    TickResult result = start(tree).result().get(5, TimeUnit.SECONDS);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("load", "hypothesis for incident", "evidence");
  }

  @Test
  void awaitsResultOfLocalRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "incident", i -> "hypothesis for " + i, (bb, h) -> bb.log.add(h)));
    JabetRun<Investigation> run = start(tree);

    // when
    FinishedRun<Investigation> finished = runtime.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);

    // then
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().log).containsExactly("hypothesis for incident");
  }

  @Test
  void awaitsResultOfRunThatAlreadyFinished() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .action(bb -> bb.log.add("done")));
    JabetRun<Investigation> run = start(tree);
    run.result().get(5, TimeUnit.SECONDS);

    // when
    FinishedRun<Investigation> finished = runtime.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);

    // then
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().log).containsExactly("done");
  }

  @Test
  void handleAwaitsResultOfRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "incident", i -> "hypothesis for " + i, (bb, h) -> bb.log.add(h)));
    JabetRun<Investigation> run = start(tree);

    // when
    FinishedRun<Investigation> finished = run.awaitResult().get(5, TimeUnit.SECONDS);

    // then
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().log).containsExactly("hypothesis for incident");
  }

  @Test
  void reportsCancelledRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces")));
    JabetRun<Investigation> run = start(tree);

    // when
    run.cancel();

    // then
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(runtime.awaitResult(run.id()).get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
  }

  @Test
  void forgetsFinishedRunsAfterTheRetention() throws Exception {
    // given
    MutableClock clock = new MutableClock();
    JabetServices timed = services.withClock(clock);
    JabetRuntime retaining = JabetRuntime.builder(timed)
        .idleInterval(Duration.ofMinutes(1))
        .retention(Duration.ofMinutes(5))
        .build();
    try {
      retaining.register("investigation", Jabet.tree(timed, root -> root.action(bb -> bb.log.add("done"))),
          Investigation.class);
      JabetRun<Investigation> run = retaining.start("investigation", investigation);
      run.result().get(5, TimeUnit.SECONDS);

      // when
      int purgedEarly = retaining.purgeFinished();
      clock.advance(Duration.ofMinutes(5));
      int purged = retaining.purgeFinished();

      // then
      assertThat(purgedEarly).isZero();
      assertThat(purged).isEqualTo(1);
      assertThatThrownBy(() -> retaining.awaitResult(run.id()).get(5, TimeUnit.SECONDS))
          .isInstanceOf(ExecutionException.class)
          .hasCauseInstanceOf(JabetException.class);
    } finally {
      retaining.close();
    }
  }

  @Test
  void failsToAwaitUnknownRun() {
    assertThatThrownBy(() -> runtime.awaitResult(RunId.random()).get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(JabetException.class);
  }

  @Test
  void reportsFailureOfFailedRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .<String, String>asyncAction(bb -> "incident", i -> {
          throw new IllegalStateException("LLM down");
        }, (bb, h) -> bb.log.add(h)));
    JabetRun<Investigation> run = start(tree);

    // when
    FinishedRun<Investigation> finished = runtime.<Investigation>awaitResult(run.id()).get(5, TimeUnit.SECONDS);

    // then
    assertThat(finished.status()).isEqualTo(RunStatus.FAILED);
    assertThat(finished.failure()).contains(new Failure(NodeId.root(), FailureKind.ERROR,
        IllegalStateException.class.getName(), "LLM down"));
  }

  @Test
  void updatePreemptsRunningWork() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSelector(sel -> sel
            .sequence(abort -> abort
                .condition(bb -> bb.abortRequested)
                .action(bb -> bb.log.add("aborted")))
            .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces"))));
    JabetRun<Investigation> run = start(tree);
    started.await(5, TimeUnit.SECONDS);

    // when: e.g. a Slack webhook
    run.update(bb -> bb.abortRequested = true).get(5, TimeUnit.SECONDS);
    TickResult result = run.result().get(5, TimeUnit.SECONDS);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("aborted");
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void wakesUpAtTimeoutDeadline() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .timeout(Duration.ofMillis(100), t -> t
            .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces"))));

    // when
    TickResult result = start(tree).result().get(5, TimeUnit.SECONDS);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void cancelStopsRunningWork() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces")));
    JabetRun<Investigation> run = start(tree);
    started.await(5, TimeUnit.SECONDS);

    // when
    run.cancel();

    // then
    assertThatThrownBy(() -> run.result().get(5, TimeUnit.SECONDS))
        .isInstanceOf(CancellationException.class);
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
  }

  @Test
  void cancelReleasesResourceOfEnsure() throws Exception {
    // given
    CountDownLatch released = new CountDownLatch(1);
    List<String> releasedClaims = new java.util.concurrent.CopyOnWriteArrayList<>();
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .ensure(bb -> "claim-1",
            body -> body.asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces")),
            claim -> {
              releasedClaims.add(claim);
              released.countDown();
            }));
    JabetRun<Investigation> run = start(tree);
    started.await(5, TimeUnit.SECONDS);

    // when
    run.cancel();

    // then
    assertThat(released.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(releasedClaims).containsExactly("claim-1");
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
  }

  @Test
  void findsActiveRunsOnly() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces")));
    JabetRun<Investigation> run = start(tree);

    // when
    boolean foundWhileRunning = runtime.find(run.id()).isPresent();
    run.cancel();
    run.result().handle((r, e) -> null).get(5, TimeUnit.SECONDS);

    // then
    assertThat(foundWhileRunning).isTrue();
    assertThat(runtime.find(run.id())).isEmpty();
  }

  @Test
  void rejectsUpdateAfterRunFinished() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root.action(bb -> {}));
    JabetRun<Investigation> run = start(tree);
    run.result().get(5, TimeUnit.SECONDS);

    // when / then
    assertThatThrownBy(() -> run.update(bb -> bb.log.add("late")).get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(JabetException.class);
    assertThat(investigation.log).isEmpty();
  }

  @Test
  void signalDeliversEventToWaitingRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .awaitEvent(String.class, (bb, answer) -> bb.log.add("human said " + answer)));
    JabetRun<Investigation> run = start(tree);

    // when
    boolean delivered = runtime.signal(run.id(), "go ahead");

    // then
    assertThat(delivered).isTrue();
    assertThat(run.result().get(5, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("human said go ahead");
    assertThat(runtime.signal(run.id(), "too late")).isFalse();
  }

  @Test
  void rejectsUnknownTree() {
    assertThatThrownBy(() -> runtime.start("unknown", investigation))
        .isInstanceOf(JabetException.class)
        .hasMessage("no tree registered under unknown");
  }

  @Test
  void rejectsRegisteringTwice() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root.action(bb -> {}));
    runtime.register("investigation", tree, Investigation.class);

    // when / then
    assertThatThrownBy(() -> runtime.register("investigation", tree, Investigation.class))
        .isInstanceOf(JabetException.class)
        .hasMessage("version 1 of tree investigation is already registered");
    assertThatThrownBy(() -> runtime.register("investigation", 0, tree, Investigation.class))
        .isInstanceOf(IllegalArgumentException.class);
  }

  @Test
  void startsRunsWithTheLatestVersion() throws Exception {
    // given: registered out of order
    runtime.register("investigation", 2, Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .action(bb -> bb.log.add("v2"))
            .awaitEvent(String.class, (bb, event) -> bb.log.add(event)))), Investigation.class);
    runtime.register("investigation", 1, Jabet.tree(services, root -> root
        .action(bb -> bb.log.add("v1"))), Investigation.class);

    // when
    JabetRun<Investigation> run = runtime.start("investigation", investigation);
    Map<TreeRef, Long> activeRuns = runtime.countActiveRuns();
    runtime.signal(run.id(), "done");

    // then
    assertThat(run.result().get(5, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("v2", "done");
    assertThat(activeRuns).containsOnlyKeys(runtime.registeredTrees().stream()
        .filter(tree -> tree.version() == 2).toList());
  }

  @Test
  void completesExceptionallyOnMisuse() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root.actionWithResult(bb -> null));

    // when / then
    assertThatThrownBy(() -> start(tree).result().get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(JabetExecutionException.class);
  }

  private JabetRun<Investigation> start(JabetNode<Investigation, ?> tree) {
    runtime.register("investigation", tree, Investigation.class);
    return runtime.start("investigation", investigation);
  }

  private String slowQuery(String query) {
    started.countDown();
    try {
      Thread.sleep(Duration.ofSeconds(30));
      return query;
    } catch (InterruptedException e) {
      interrupted.countDown();
      throw new IllegalStateException("interrupted", e);
    }
  }
}
