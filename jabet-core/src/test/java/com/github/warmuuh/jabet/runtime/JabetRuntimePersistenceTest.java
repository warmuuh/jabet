package com.github.warmuuh.jabet.runtime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetAsyncAction.AsyncMemory;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import com.github.warmuuh.jabet.support.FlakyRunStore;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Two runtimes sharing one store and one executor behave like two pods. */
class JabetRuntimePersistenceTest {

  private static final String TREE = "investigation";

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final InMemoryRunStore store = new InMemoryRunStore();
  private final JabetCodec codec = new JavaSerializationCodec();
  private final List<JabetRuntime> runtimes = new ArrayList<>();

  private final JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
      .sequence(seq -> seq
          .action(bb -> bb.getLog().add("loaded " + bb.getIncidentId()))
          .asyncAction(Investigation::getIncidentId, JabetRuntimePersistenceTest::hypothesis,
              (bb, hypothesis) -> bb.getLog().add(hypothesis))));
  private final TreeRef ref = new TreeRef(TREE, 1, JabetTrees.fingerprint(tree));
  /** {@link #tree} with an inserted step: node ids of the later steps shift. */
  private final JabetNode<Investigation, ?> changedTree = Jabet.tree(services, root -> root
      .sequence(seq -> seq
          .action(bb -> bb.getLog().add("audit"))
          .action(bb -> bb.getLog().add("loaded " + bb.getIncidentId()))
          .asyncAction(Investigation::getIncidentId, JabetRuntimePersistenceTest::hypothesis,
              (bb, hypothesis) -> bb.getLog().add(hypothesis))));

  private static String hypothesis(String incidentId) {
    if (incidentId == null) {
      throw new IllegalArgumentException("no incident");
    }
    return "hypothesis for " + incidentId;
  }

  @AfterEach
  void close() {
    runtimes.forEach(JabetRuntime::close);
  }

  @Test
  void savesRunUntilItFinishes() throws Exception {
    // given
    JabetRuntime pod = pod("pod-a");
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    await(() -> store.load(run.id()).orElseThrow().version() > 0); // saved after the first tick

    // when
    StoredRun whileRunning = store.load(run.id()).orElseThrow();
    executor.completeAll();
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(whileRunning.status()).isEqualTo(RunStatus.ACTIVE);
    assertThat(blackboard(whileRunning).getLog()).containsExactly("loaded INC-1");
    StoredRun finished = store.load(run.id()).orElseThrow();
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(finished).getLog()).containsExactly("loaded INC-1", "hypothesis for INC-1");
  }

  @Test
  void handsRunOverToAnotherPodOnClose() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    JabetRun<Investigation> runOnA = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);

    // when: pod A shuts down, pod B takes over and the task finishes
    podA.close();
    int recovered = podB.recoverRuns();
    boolean loadedOnA = podA.isLoaded(runOnA.id());
    boolean loadedOnB = podB.isLoaded(runOnA.id()); // before the task finishes, then B unloads the run
    JabetRun<Investigation> runOnB = podB.<Investigation>run(runOnA.id());
    executor.completeAll();

    // then
    assertThat(loadedOnA).isFalse();
    assertThat(loadedOnB).isTrue();
    assertThat(recovered).isEqualTo(1);
    assertThat(runOnB.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    StoredRun finished = store.load(runOnA.id()).orElseThrow();
    assertThat(blackboard(finished).getLog())
        .containsExactly("loaded INC-1", "hypothesis for INC-1"); // load step not repeated
  }

  @Test
  void takesOverRunWhoseLeaseExpired() throws Exception {
    // given: a run of a pod that died without releasing its lease
    RunId runId = RunId.random();
    store.create(new StoredRun(runId, ref, codec.encodeState(new TreeState(runId, ref)),
        codec.encodeBlackboard(new Investigation("INC-2")), 0, RunStatus.ACTIVE),
        "dead-pod", Duration.ZERO);
    JabetRuntime pod = pod("pod-b");

    // when
    int recovered = pod.recoverRuns();
    JabetRun<Investigation> run = pod.<Investigation>run(runId);
    await(() -> executor.pendingTasks().size() == 1);
    executor.completeAll();

    // then
    assertThat(recovered).isEqualTo(1);
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(store.load(runId).orElseThrow()).getLog())
        .containsExactly("loaded INC-2", "hypothesis for INC-2");
  }

  @Test
  void cancelsTasksOfALostTickWhenTakingOver() throws Exception {
    // given: the dead pod saved a state waiting for one task, then submitted another in a tick it
    // never saved
    RunId runId = RunId.random();
    NodeId asyncNode = new NodeId("root/1");
    TaskId saved = executor.submit(new TaskRequest(runId, ref, asyncNode, "INC-2"), input -> "saved");
    TaskId orphan = executor.submit(new TaskRequest(runId, ref, asyncNode, "INC-2"), input -> "lost");
    TreeState state = new TreeState(runId, ref);
    state.put(NodeId.root(), new SequenceMemory(1));
    state.put(asyncNode, new AsyncMemory(saved));
    store.create(new StoredRun(runId, ref, codec.encodeState(state),
        codec.encodeBlackboard(new Investigation("INC-2")), 0, RunStatus.ACTIVE),
        "dead-pod", Duration.ZERO);
    JabetRuntime pod = pod("pod-b");

    // when
    pod.recoverRuns();
    JabetRun<Investigation> run = pod.<Investigation>run(runId);
    executor.complete(saved);

    // then
    assertThat(executor.cancelledTasks()).containsExactly(orphan);
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(store.load(runId).orElseThrow()).getLog()).containsExactly("saved");
  }

  @Test
  void cancelsTasksOfATickWhoseSaveFailed() throws Exception {
    // given: a run that starts a task once it is told to
    JabetRuntime podA = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner("pod-a")
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false)
        .build()
        .register(TREE, Jabet.tree(services, root -> root
            .sequence(seq -> seq
                .awaitEvent(String.class, (bb, go) -> { })
                .asyncAction(Investigation::getIncidentId, id -> "hypothesis", (bb, h) -> { }))),
            Investigation.class);
    runtimes.add(podA);
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> store.load(run.id()).orElseThrow().version() > 0); // first tick saved
    store.release(run.id(), "pod-a");                       // pod A was paused too long
    store.tryAcquire(run.id(), "pod-b", Duration.ofSeconds(30));

    // when: pod A's next tick submits a task, then its save fails
    run.signal("go");

    // then
    await(() -> !podA.isLoaded(run.id()));
    assertThat(executor.cancelledTasks()).hasSize(1);
    assertThat(executor.pendingTasks()).isEmpty();
  }

  @Test
  void retriesSaveWhileStoreIsBrieflyUnavailable() throws Exception {
    // given: a run waiting for its task, whose next two saves fail
    FlakyRunStore flaky = new FlakyRunStore(store);
    JabetRuntime pod = flakyPod("pod-a", flaky, Duration.ofSeconds(30));
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    await(() -> store.load(run.id()).orElseThrow().version() > 0); // saved with the task
    flaky.failNextSaves(2);

    // when: a stray event changes the inbox, so the run saves
    run.signal("note");
    await(() -> flaky.failedSaves() == 2);
    executor.completeAll();

    // then: the run goes on as if nothing happened
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(executor.cancelledTasks()).isEmpty();
    StoredRun finished = store.load(run.id()).orElseThrow();
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(finished).getLog()).containsExactly("loaded INC-1", "hypothesis for INC-1");
  }

  @Test
  void leavesRunToAnotherPodWhenStoreIsUnavailableUntilLeaseExpires() throws Exception {
    // given: a run with a short lease waiting for its task, then the store goes down
    FlakyRunStore flaky = new FlakyRunStore(store);
    JabetRuntime podA = flakyPod("pod-a", flaky, Duration.ofMillis(600));
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> store.load(run.id()).orElseThrow().version() > 0); // saved with the task
    flaky.down(true);

    // when: pod A stops, the store comes back and pod B takes over
    run.signal("note");
    await(() -> !podA.isLoaded(run.id()));
    flaky.down(false);
    JabetRuntime podB = pod("pod-b");
    await(() -> podB.recoverRuns() == 1); // pod A gave up shortly before its lease expired
    executor.completeAll();

    // then: the task pod A was waiting for was left running for pod B
    assertThat(executor.cancelledTasks()).isEmpty();
    await(() -> store.load(run.id()).orElseThrow().status() == RunStatus.SUCCEEDED);
    assertThat(blackboard(store.load(run.id()).orElseThrow()).getLog())
        .containsExactly("loaded INC-1", "hypothesis for INC-1");
  }

  private JabetRuntime flakyPod(String name, FlakyRunStore flaky, Duration lease) {
    JabetRuntime runtime = JabetRuntime.builder(services)
        .persistence(flaky, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .leaseDuration(lease)
        .recoverAutomatically(false)
        .build()
        .register(TREE, tree, Investigation.class);
    runtimes.add(runtime);
    return runtime;
  }

  @Test
  void takesOverReleasedRunRightAway() throws Exception {
    // given: pods with a long lease, so the recovery poll (every 5 minutes) can't be what finds it
    JabetRuntime podA = recoveringPod("pod-a");
    JabetRuntime podB = recoveringPod("pod-b");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);

    // when
    podA.close();

    // then
    await(() -> podB.isLoaded(run.id()));
    executor.completeAll();
    await(() -> store.load(run.id()).orElseThrow().status() == RunStatus.SUCCEEDED);
  }

  private JabetRuntime recoveringPod(String name) {
    JabetRuntime runtime = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .leaseDuration(Duration.ofMinutes(10))
        .build()
        .register(TREE, tree, Investigation.class);
    runtimes.add(runtime);
    return runtime;
  }

  @Test
  void awaitsResultOfRunOnAnotherPod() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);

    // when
    CompletableFuture<FinishedRun<Investigation>> result = podB.awaitResult(run.id());
    boolean doneBeforeFinish = result.isDone();
    executor.completeAll();

    // then
    FinishedRun<Investigation> finished = result.get(5, TimeUnit.SECONDS);
    assertThat(doneBeforeFinish).isFalse();
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("loaded INC-1", "hypothesis for INC-1");
    assertThat(podB.awaitResult(run.id()).get(5, TimeUnit.SECONDS).status())
        .isEqualTo(RunStatus.SUCCEEDED); // already finished
  }

  @Test
  void reportsFailureOfRunOnAnotherPod() throws Exception {
    // given: the hypothesis task fails on pod A
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation(null));
    await(() -> executor.pendingTasks().size() == 1);

    // when
    CompletableFuture<FinishedRun<Investigation>> result = podB.awaitResult(run.id());
    executor.completeAll();

    // then
    FinishedRun<Investigation> finished = result.get(5, TimeUnit.SECONDS);
    assertThat(finished.status()).isEqualTo(RunStatus.FAILED);
    assertThat(finished.failure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(new NodeId("root/1"));
      assertThat(failure.type()).isEqualTo(IllegalArgumentException.class.getName());
      assertThat(failure.message()).isEqualTo("no incident");
    });
  }

  @Test
  void failsToAwaitResultAfterClose() throws Exception {
    // given: pod A hands its run over on close, the run stays active in the store
    JabetRuntime podA = pod("pod-a");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    podA.close();

    // when
    CompletableFuture<FinishedRun<Investigation>> viaRuntime = podA.awaitResult(run.id());
    CompletableFuture<FinishedRun<Investigation>> viaHandle = podA.<Investigation>run(run.id()).awaitResult();

    // then
    assertThat(store.load(run.id()).orElseThrow().status()).isEqualTo(RunStatus.ACTIVE);
    assertThatThrownBy(() -> viaRuntime.get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause().isInstanceOf(JabetException.class).hasMessage("runtime closed");
    assertThatThrownBy(() -> viaHandle.get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .cause().isInstanceOf(JabetException.class).hasMessage("runtime closed");
  }

  @Test
  void failsToAwaitUnknownRun() {
    assertThatThrownBy(() -> pod("pod-a").awaitResult(RunId.random()).get(5, TimeUnit.SECONDS))
        .hasMessageContaining("unknown");
  }

  @Test
  void doesNotTakeOverRunWithValidLease() {
    // given
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    podA.start(TREE, new Investigation("INC-1"));

    // when
    int recovered = podB.recoverRuns();

    // then
    assertThat(recovered).isZero();
  }

  @Test
  void handleAwaitsResultOfRunThatFinishedOnAnotherPod() throws Exception {
    // given: pod B takes over a run of pod A, which is still up
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    JabetRun<Investigation> runOnA = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    await(() -> store.load(runOnA.id()).orElseThrow().version() > 0);
    store.release(runOnA.id(), "pod-a");                    // e.g. pod A was paused too long
    runOnA.signal("late message"); // pod A's next save fails, before pod B could consume the event
    await(() -> !podA.isLoaded(runOnA.id()));
    CompletableFuture<FinishedRun<Investigation>> result = runOnA.awaitResult();
    podB.recoverRuns();

    // when: the task finishes, only pod B polls it
    executor.completeAll();

    // then
    FinishedRun<Investigation> finished = result.get(5, TimeUnit.SECONDS);
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("loaded INC-1", "hypothesis for INC-1");
  }

  @Test
  void stopsRunWhenAnotherPodTookItOver() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    await(() -> store.load(run.id()).orElseThrow().version() > 0); // the task is saved
    store.release(run.id(), "pod-a");                       // e.g. pod A was paused too long
    store.tryAcquire(run.id(), "pod-b", Duration.ofSeconds(30));

    // when: pod A's next save fails
    run.signal("late message");

    // then: pod A stops without cancelling the task, which pod B will poll
    await(() -> !podA.isLoaded(run.id()));
    assertThat(executor.cancelledTasks()).isEmpty();
  }

  @Test
  void deliversEventSignalledOnAnotherPod() throws Exception {
    // given
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    podA.register("approval", approvalTree(), Investigation.class);
    podB.register("approval", approvalTree(), Investigation.class);
    JabetRun<Investigation> run = podA.start("approval", new Investigation("INC-4"));

    // when: e.g. a webhook hits pod B
    boolean delivered = podB.signal(run.id(), "approved by alice");

    // then
    assertThat(delivered).isTrue();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    StoredRun finished = store.load(run.id()).orElseThrow();
    assertThat(blackboard(finished).getLog()).containsExactly("approved by alice");
    assertThat(store.pendingEvents(run.id())).isEmpty();
  }

  @Test
  void keepsEventForRunThatMovesToAnotherPod() throws Exception {
    // given: event arrives while the run waits for something else
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    JabetNode<Investigation, ?> twoStep = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .awaitEvent(String.class, (bb, first) -> bb.getLog().add(first))
            .awaitEvent(String.class, (bb, second) -> bb.getLog().add(second))));
    podA.register("two-step", twoStep, Investigation.class);
    podB.register("two-step", twoStep, Investigation.class);
    JabetRun<Investigation> run = podA.start("two-step", new Investigation("INC-5"));
    podA.signal(run.id(), "first");
    await(() -> blackboard(store.load(run.id()).orElseThrow()).getLog().contains("first"));

    // when
    podA.close();
    podB.recoverRuns();
    JabetRun<Investigation> moved = podB.<Investigation>run(run.id());
    podA.signal(run.id(), "second"); // a closed runtime can still signal through the store

    // then
    assertThat(moved.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(store.load(run.id()).orElseThrow()).getLog())
        .containsExactly("first", "second");
  }

  @Test
  void cancelsRunFromAnotherPod() throws Exception {
    // given: a run on pod A waiting for its task
    JabetRuntime podA = pod("pod-a");
    JabetRuntime podB = pod("pod-b");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    TaskId task = executor.pendingTasks().getFirst();

    // when: e.g. a REST request hits pod B
    boolean cancelled = podB.<Investigation>run(run.id()).cancel();

    // then
    assertThat(cancelled).isTrue();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(executor.cancelledTasks()).containsExactly(task);
    assertThat(store.pendingEvents(run.id())).isEmpty();
    await(() -> !podA.isLoaded(run.id())); // the owner unloads the run after saving its outcome
    assertThat(run.cancel()).isFalse();
  }

  @Test
  void cancelRequestNeverReachesTheInbox() throws Exception {
    // given: a run that would take any event
    JabetRuntime pod = pod("pod-a");
    pod.register("any-event", Jabet.tree(services, root -> root
        .awaitEvent(Object.class, (bb, event) -> bb.getLog().add("got " + event))), Investigation.class);
    JabetRun<Investigation> run = pod.start("any-event", new Investigation("INC-1"));

    // when
    run.cancel();

    // then
    FinishedRun<Investigation> finished = run.awaitResult().get(5, TimeUnit.SECONDS);
    assertThat(finished.status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(finished.blackboard().getLog()).isEmpty();
  }

  @Test
  void cancelsRunWithoutOwnerWhenItIsTakenOver() throws Exception {
    // given: a run of a pod that died without releasing its lease
    RunId runId = RunId.random();
    store.create(new StoredRun(runId, ref, codec.encodeState(new TreeState(runId, ref)),
        codec.encodeBlackboard(new Investigation("INC-2")), 0, RunStatus.ACTIVE),
        "dead-pod", Duration.ZERO);
    JabetRuntime pod = pod("pod-b");

    // when
    boolean cancelled = pod.cancel(runId);
    pod.recoverRuns();

    // then
    assertThat(cancelled).isTrue();
    assertThat(pod.awaitResult(runId).get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(executor.pendingTasks()).isEmpty(); // cancelled before its first tick
  }

  @Test
  void resolvesDecisionsOfChooseNodes() {
    // given
    JabetRuntime pod = pod("pod-a");
    pod.register("choose", Jabet.tree(services, root -> root
        .choose(bb -> "?", choice -> choice.options().size() - 1, options -> options
            .action("a", bb -> {})
            .action("b", bb -> {}))), Investigation.class);
    TaskWorkResolver resolver = executor.attachedResolvers().getFirst();

    // when / then
    TreeRef choose = resolver.trees().stream().filter(tree -> tree.name().equals("choose")).findFirst().orElseThrow();
    assertThat(resolver.resolve(choose, NodeId.root()))
        .hasValueSatisfying(decide -> assertThat(decide.apply(
            new com.github.warmuuh.jabet.core.Choice("?", List.of("a", "b")))).isEqualTo(1));
  }

  private JabetNode<Investigation, ?> approvalTree() {
    return Jabet.tree(services, root -> root
        .awaitEvent(String.class, (bb, answer) -> bb.getLog().add(answer)));
  }

  @Test
  void resolvesWorkOfRegisteredAsyncNodesForOtherPods() {
    // given
    pod("pod-a");
    TaskWorkResolver resolver = executor.attachedResolvers().getFirst();

    // when / then
    assertThat(resolver.trees()).containsExactly(ref);
    assertThat(resolver.resolve(ref, new NodeId("root/1")))
        .hasValueSatisfying(work -> assertThat(work.apply("INC-3")).isEqualTo("hypothesis for INC-3"));
    assertThat(resolver.resolve(ref, new NodeId("root/0"))).isEmpty();   // not a task node
    assertThat(resolver.resolve(new TreeRef("unknown", 1, ref.fingerprint()), new NodeId("root/1"))).isEmpty();
    assertThat(resolver.resolve(new TreeRef(TREE, 1, "changed"), new NodeId("root/1"))).isEmpty();
    assertThat(resolver.resolve(new TreeRef(TREE, 2, ref.fingerprint()), new NodeId("root/1"))).isEmpty();
  }

  @Test
  void resumesRunsWithTheirVersionAndStartsNewOnesWithTheLatest() throws Exception {
    // given: pod A only has version 1 and hands its run over; pod B has both versions
    JabetRuntime podA = pod("pod-a");
    JabetRun<Investigation> oldRun = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    podA.close();
    JabetRuntime podB = pod("pod-b").register(TREE, 2, changedTree, Investigation.class);
    TreeRef v2 = new TreeRef(TREE, 2, JabetTrees.fingerprint(changedTree));

    // when
    int recovered = podB.recoverRuns();
    JabetRun<Investigation> resumed = podB.<Investigation>run(oldRun.id());
    JabetRun<Investigation> newRun = podB.start(TREE, new Investigation("INC-2"));
    await(() -> executor.pendingTasks().size() == 2);
    Map<TreeRef, Long> activeRuns = podB.countActiveRuns();
    executor.completeAll();

    // then
    assertThat(recovered).isEqualTo(1);
    assertThat(podB.registeredTrees()).containsExactlyInAnyOrder(ref, v2);
    assertThat(activeRuns).containsExactlyInAnyOrderEntriesOf(Map.of(ref, 1L, v2, 1L));
    assertThat(resumed.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(newRun.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(store.load(oldRun.id()).orElseThrow()).getLog())
        .containsExactly("loaded INC-1", "hypothesis for INC-1");
    assertThat(blackboard(store.load(newRun.id()).orElseThrow()).getLog())
        .containsExactly("audit", "loaded INC-2", "hypothesis for INC-2");
    assertThat(podB.countActiveRuns()).isEmpty();
  }

  @Test
  void leavesRunsOfAChangedTreeToPodsWithTheTreeItStartedWith() throws Exception {
    // given: pod A hands its run over, pod B has a tree with an inserted step under the same name
    JabetRuntime podA = pod("pod-a");
    JabetRun<Investigation> run = podA.start(TREE, new Investigation("INC-1"));
    await(() -> executor.pendingTasks().size() == 1);
    podA.close();
    JabetRuntime podB = pod("pod-b", changedTree);
    JabetRuntime podC = pod("pod-c");

    // when
    int recoveredByB = podB.recoverRuns();
    int recoveredByC = podC.recoverRuns();
    JabetRun<Investigation> resumed = podC.<Investigation>run(run.id());
    executor.completeAll();

    // then
    assertThat(recoveredByB).isZero();
    assertThat(recoveredByC).isEqualTo(1);
    assertThat(resumed.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(blackboard(store.load(run.id()).orElseThrow()).getLog())
        .containsExactly("loaded INC-1", "hypothesis for INC-1");
  }

  @Test
  void purgesRunsFinishedLongerThanTheRetention() throws Exception {
    // given
    MutableClock clock = new MutableClock();
    InMemoryRunStore clockedStore = new InMemoryRunStore(clock);
    JabetServices clocked = services.withClock(clock);
    JabetRuntime pod = JabetRuntime.builder(clocked)
        .persistence(clockedStore, codec)
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false)
        .retention(Duration.ofHours(1))
        .build()
        .register(TREE, Jabet.tree(clocked, root -> root.action(bb -> { })), Investigation.class);
    runtimes.add(pod);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    run.awaitResult().get(5, TimeUnit.SECONDS);

    // when
    int withinRetention = pod.purgeFinished();
    clock.advance(Duration.ofHours(2));
    int afterRetention = pod.purgeFinished();

    // then
    assertThat(withinRetention).isZero();
    assertThat(afterRetention).isEqualTo(1);
    assertThat(clockedStore.load(run.id())).isEmpty();
    assertThat(executor.deletedRuns()).containsExactly(run.id());
    assertThat(executor.taskRetentions()).containsExactly(Duration.ofHours(1), Duration.ofHours(1));
  }

  @Test
  void runRetentionAloneDeletesTasksOnlyWithTheirRun() throws Exception {
    // given
    MutableClock clock = new MutableClock();
    InMemoryRunStore clockedStore = new InMemoryRunStore(clock);
    JabetServices clocked = services.withClock(clock);
    JabetRuntime pod = JabetRuntime.builder(clocked)
        .persistence(clockedStore, codec)
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false)
        .runRetention(Duration.ofHours(1))
        .build()
        .register(TREE, Jabet.tree(clocked, root -> root.action(bb -> { })), Investigation.class);
    runtimes.add(pod);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    run.awaitResult().get(5, TimeUnit.SECONDS);

    // when
    clock.advance(Duration.ofHours(2));
    int purged = pod.purgeFinished();

    // then
    assertThat(purged).isEqualTo(1);
    assertThat(executor.deletedRuns()).containsExactly(run.id());
    assertThat(executor.taskRetentions()).isEmpty();
  }

  @Test
  void taskRetentionAloneKeepsFinishedRuns() throws Exception {
    // given
    MutableClock clock = new MutableClock();
    InMemoryRunStore clockedStore = new InMemoryRunStore(clock);
    JabetServices clocked = services.withClock(clock);
    JabetRuntime pod = JabetRuntime.builder(clocked)
        .persistence(clockedStore, codec)
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false)
        .taskRetention(Duration.ofDays(7))
        .build()
        .register(TREE, Jabet.tree(clocked, root -> root.action(bb -> { })), Investigation.class);
    runtimes.add(pod);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    run.awaitResult().get(5, TimeUnit.SECONDS);

    // when
    clock.advance(Duration.ofDays(30));
    int purged = pod.purgeFinished();

    // then
    assertThat(purged).isZero();
    assertThat(clockedStore.load(run.id())).isPresent();
    assertThat(executor.taskRetentions()).containsExactly(Duration.ofDays(7));
    assertThat(executor.deletedRuns()).isEmpty();
  }

  @Test
  void dropsEventsThatNobodyConsumedInTime() throws Exception {
    // given
    MutableClock clock = new MutableClock();
    JabetServices clocked = services.withClock(clock);
    JabetRuntime pod = JabetRuntime.builder(clocked)
        .persistence(store, codec)
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false)
        .eventExpiry(Duration.ofMinutes(5))
        .build()
        .register(TREE, Jabet.tree(clocked, root -> root
            .awaitEvent(Integer.class, (bb, number) -> bb.getLog().add("got " + number))), Investigation.class);
    runtimes.add(pod);
    JabetRun<Investigation> run = pod.start(TREE, new Investigation("INC-1"));
    pod.signal(run.id(), "stray message");
    await(() -> inbox(run.id()).contains("stray message"));

    // when: a fresh event wakes the run up
    clock.advance(Duration.ofMinutes(10));
    pod.signal(run.id(), "fresh message");

    // then: only the old one expired
    await(() -> inbox(run.id()).equals(List.of("fresh message")));
    pod.signal(run.id(), 7);
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
  }

  private List<Object> inbox(RunId runId) {
    return codec.decodeState(store.load(runId).orElseThrow().state()).eventsSnapshot();
  }

  /** {@link #tree} whose first step interrupts the run's thread (after the tick it is in). */
  private JabetNode<Investigation, ?> interruptingTree(JabetServices services) {
    return Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .action(bb -> {
              bb.getLog().add("loaded " + bb.getIncidentId());
              Thread.currentThread().interrupt();
            })
            .asyncAction(Investigation::getIncidentId, JabetRuntimePersistenceTest::hypothesis,
                (bb, hypothesis) -> bb.getLog().add(hypothesis))));
  }

  @Test
  void interruptedRunIsLeftToTheNextOwner() throws Exception {
    // given: a store whose leases expire when the test says so
    MutableClock storeClock = new MutableClock();
    InMemoryRunStore clockedStore = new InMemoryRunStore(storeClock);
    SimpleMeterRegistry registry = new SimpleMeterRegistry();
    JabetServices metered = services.withMeterRegistry(registry);
    JabetNode<Investigation, ?> interrupting = interruptingTree(metered);
    List<JabetRuntime> pods = new ArrayList<>();
    for (String name : List.of("pod-a", "pod-b")) {
      pods.add(JabetRuntime.builder(metered).persistence(clockedStore, codec).owner(name)
          .idleInterval(Duration.ofMinutes(1)).leaseDuration(Duration.ofSeconds(30))
          .recoverAutomatically(false).build().register(TREE, interrupting, Investigation.class));
    }
    runtimes.addAll(pods);
    JabetRun<Investigation> run = pods.get(0).start(TREE, new Investigation("INC-1"));

    // when: pod-a's run thread is interrupted while it waits for its task
    await(() -> !pods.get(0).isLoaded(run.id()));
    StoredRun saved = clockedStore.load(run.id()).orElseThrow();
    storeClock.advance(Duration.ofSeconds(31));
    int recovered = pods.get(1).recoverRuns();
    executor.completeAll();

    // then: nothing was cancelled, pod-b finishes the run with the saved task
    FinishedRun<Investigation> finished = pods.get(1).<Investigation>run(run.id()).awaitResult()
        .get(5, TimeUnit.SECONDS);
    assertThat(saved.status()).isEqualTo(RunStatus.ACTIVE);
    assertThat(recovered).isEqualTo(1);
    assertThat(finished.status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(finished.blackboard().getLog()).containsExactly("loaded INC-1", "hypothesis for INC-1");
    assertThat(executor.cancelledTasks()).isEmpty();
    assertThat(registry.get(JabetMetrics.RUNS_LOST).tag(JabetMetrics.TAG_REASON, "interrupted")
        .counter().count()).isEqualTo(1.0);
  }

  @Test
  void interruptedRunWithoutPersistenceIsCancelled() throws Exception {
    // given
    JabetRuntime runtime = JabetRuntime.builder(services).idleInterval(Duration.ofMinutes(1)).build()
        .register(TREE, interruptingTree(services), Investigation.class);
    runtimes.add(runtime);

    // when
    JabetRun<Investigation> run = runtime.start(TREE, new Investigation("INC-1"));

    // then
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
    assertThat(executor.cancelledTasks()).hasSize(1);
  }

  private JabetRuntime pod(String name) {
    return pod(name, tree);
  }

  private JabetRuntime pod(String name, JabetNode<Investigation, ?> tree) {
    JabetRuntime runtime = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .recoverAutomatically(false)
        .build()
        .register(TREE, tree, Investigation.class);
    runtimes.add(runtime);
    return runtime;
  }

  private Investigation blackboard(StoredRun run) {
    return codec.decodeBlackboard(run.blackboard(), Investigation.class);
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
