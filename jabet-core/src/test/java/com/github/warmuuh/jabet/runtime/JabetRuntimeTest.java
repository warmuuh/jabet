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
import java.util.concurrent.CompletableFuture;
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
    RunStatus status = start(tree).awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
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
    run.awaitResult().get(5, TimeUnit.SECONDS);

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
  void failsToAwaitResultAfterClose() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .action(bb -> bb.log.add("done")));
    JabetRun<Investigation> run = start(tree);
    run.awaitResult().get(5, TimeUnit.SECONDS);
    runtime.close();

    // when
    CompletableFuture<FinishedRun<Investigation>> result = runtime.awaitResult(run.id());

    // then
    assertThatThrownBy(() -> result.get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause().isInstanceOf(JabetException.class).hasMessage("runtime closed");
  }

  @Test
  void reportsCancelledRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces")));
    JabetRun<Investigation> run = start(tree);

    // when
    boolean cancelled = run.cancel();

    // then
    assertThat(cancelled).isTrue();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(run.cancel()).isFalse();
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
      run.awaitResult().get(5, TimeUnit.SECONDS);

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
  void signalPreemptsRunningWork() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSelector(sel -> sel
            .sequence(abort -> abort
                .pollEvent(String.class, (bb, event) -> {
                  bb.abortRequested = true;
                  return TickResult.SUCCESS;
                })
                .action(bb -> bb.log.add("aborted")))
            .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces"))));
    JabetRun<Investigation> run = start(tree);
    started.await(5, TimeUnit.SECONDS);

    // when: e.g. a Slack webhook
    run.signal("abort");
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(investigation.abortRequested).isTrue();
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
    RunStatus status = start(tree).awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.FAILED);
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
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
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
  void isLoadedWhileActiveOnly() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> "traces", this::slowQuery, (bb, r) -> bb.log.add("traces")));
    JabetRun<Investigation> run = start(tree);

    // when
    boolean loadedWhileRunning = runtime.isLoaded(run.id());
    run.cancel();
    run.awaitResult().get(5, TimeUnit.SECONDS);

    // then
    assertThat(loadedWhileRunning).isTrue();
    assertThat(runtime.isLoaded(run.id())).isFalse();
  }

  @Test
  void handleForRunIdReachesTheRun() throws Exception {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .awaitEvent(String.class, (bb, answer) -> bb.log.add("human said " + answer)));
    RunId runId = start(tree).id();

    // when: e.g. rebuilt from a REST request
    JabetRun<Investigation> run = runtime.run(runId);
    boolean delivered = run.signal("go ahead");

    // then
    assertThat(delivered).isTrue();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).blackboard().log)
        .containsExactly("human said go ahead");
    assertThat(run).isEqualTo(runtime.run(runId));
  }

  @Test
  void rejectsSignalAndCancelForUnknownRun() {
    // given
    JabetRun<Investigation> run = runtime.run(RunId.random());

    // when / then
    assertThat(run.signal("hello")).isFalse();
    assertThat(run.cancel()).isFalse();
    assertThatThrownBy(() -> run.awaitResult().get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasCauseInstanceOf(JabetException.class);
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
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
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
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(investigation.log).containsExactly("v2", "done");
    assertThat(activeRuns).containsOnlyKeys(runtime.registeredTrees().stream()
        .filter(tree -> tree.version() == 2).toList());
  }

  @Test
  void completesExceptionallyOnMisuse() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root.actionWithResult(bb -> null));

    // when / then
    assertThatThrownBy(() -> start(tree).awaitResult().get(5, TimeUnit.SECONDS))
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
