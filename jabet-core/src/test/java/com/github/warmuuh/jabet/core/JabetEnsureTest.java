package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.core.JabetEnsure.EnsureMemory;
import com.github.warmuuh.jabet.core.JabetEnsure.Phase;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class JabetEnsureTest {

  static final class Worker {
    String sandbox;
    String claim = "claim-1";
    boolean abort;
    final List<String> log = new ArrayList<>();
  }

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final MutableClock clock = new MutableClock();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor).withClock(clock);
  private final Worker worker = new Worker();
  private final List<String> released = new CopyOnWriteArrayList<>();
  private final AtomicReference<TickResult> bodyResult = new AtomicReference<>(TickResult.RUNNING);

  private final JabetNode<Worker, ?> ensure = Jabet.tree(services, root -> root
      .ensure("release claim", bb -> bb.claim,
          body -> body.actionWithResult(bb -> bodyResult.get()),
          released::add));

  private final JabetNode<Worker, ?> resource = Jabet.tree(services, root -> root
      .resource("sandbox",
          acquire -> acquire.asyncAction(bb -> "pr-7", pr -> "sandbox-for-" + pr, (bb, id) -> bb.sandbox = id),
          bb -> bb.sandbox,
          use -> use.asyncAction(bb -> bb.sandbox, id -> "worked in " + id, (bb, r) -> bb.log.add(r)),
          released::add));

  @Test
  void releasesAfterBodySucceededAndKeepsItsResult() {
    // given
    TreeState treeState = new TreeState();
    bodyResult.set(TickResult.SUCCESS);

    // when
    TickResult releasing = ensure.onTick(worker, treeState);
    executor.complete(executor.pendingTaskOf(NodeId.root()));
    TickResult result = ensure.onTick(worker, treeState);

    // then
    assertThat(releasing).isEqualTo(TickResult.RUNNING);
    assertThat(released).containsExactly("claim-1");
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void releasesAfterBodyFailedAndKeepsItsResult() {
    // given
    TreeState treeState = new TreeState();
    bodyResult.set(TickResult.FAILURE);

    // when
    ensure.onTick(worker, treeState);
    executor.completeAll();
    TickResult result = ensure.onTick(worker, treeState);

    // then
    assertThat(released).containsExactly("claim-1");
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void readsReleaseInputOnceWhenBodyStarts() {
    // given
    TreeState treeState = new TreeState();
    ensure.onTick(worker, treeState);
    worker.claim = "changed meanwhile";
    bodyResult.set(TickResult.SUCCESS);

    // when
    ensure.onTick(worker, treeState);
    executor.completeAll();

    // then
    assertThat(released).containsExactly("claim-1");
  }

  @Test
  void failsAndRecordsWhenReleaseFailsAfterSuccess() {
    // given
    JabetNode<Worker, ?> tree = Jabet.tree(services, root -> root
        .ensure(bb -> bb.claim, body -> body.action(bb -> bb.log.add("work")), claim -> {
          throw new IllegalStateException("claim store down");
        }));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(worker, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(worker, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).contains(new Failure(NodeId.root(), FailureKind.ERROR,
        IllegalStateException.class.getName(), "claim store down"));
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void keepsBodyFailureWhenReleaseFailsToo() {
    // given
    JabetNode<Worker, ?> tree = Jabet.tree(services, root -> root
        .ensure(bb -> bb.claim, body -> body.action(bb -> {
          throw new IllegalStateException("worker crashed");
        }), claim -> {
          throw new IllegalStateException("claim store down");
        }));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(worker, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(worker, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).contains(new Failure(new NodeId("root/0"), FailureKind.ERROR,
        IllegalStateException.class.getName(), "worker crashed"));
    assertThat(treeState.failureCount()).isEqualTo(1);
  }

  @Test
  void recordsLostReleaseTaskAfterSuccess() {
    // given
    TreeState treeState = new TreeState();
    bodyResult.set(TickResult.SUCCESS);
    ensure.onTick(worker, treeState);

    // when
    executor.lose(executor.pendingTaskOf(NodeId.root()));
    TickResult result = ensure.onTick(worker, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).map(Failure::kind).contains(FailureKind.LOST);
  }

  @Test
  void failsWithoutRunningBodyWhenReleaseInputThrows() {
    // given
    JabetNode<Worker, ?> tree = Jabet.tree(services, root -> root
        .<String>ensure(bb -> {
          throw new IllegalStateException("no claim");
        }, body -> body.action(bb -> bb.log.add("work")), released::add));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(worker, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(worker.log).isEmpty();
    assertThat(executor.pendingTasks()).isEmpty();
    assertThat(treeState.lastFailure()).map(Failure::message).contains("no claim");
  }

  @Test
  void acquiresUsesAndReleasesResource() {
    // given
    TreeState treeState = new TreeState();

    // when
    resource.onTick(worker, treeState);
    executor.complete(executor.pendingTaskOf(new NodeId("root/0"))); // acquire
    resource.onTick(worker, treeState);
    executor.complete(executor.pendingTaskOf(new NodeId("root/1"))); // use
    resource.onTick(worker, treeState);
    executor.complete(executor.pendingTaskOf(NodeId.root())); // release
    TickResult result = resource.onTick(worker, treeState);

    // then
    assertThat(worker.log).containsExactly("worked in sandbox-for-pr-7");
    assertThat(released).containsExactly("sandbox-for-pr-7");
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void releasesNothingWhenAcquireFails() {
    // given
    JabetNode<Worker, ?> tree = Jabet.tree(services, root -> root
        .resource(acquire -> acquire.action(bb -> {
              throw new IllegalStateException("no capacity");
            }),
            bb -> bb.sandbox,
            use -> use.action(bb -> bb.log.add("work")),
            released::add));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(worker, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(worker.log).isEmpty();
    assertThat(executor.pendingTasks()).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelWhileAcquiringCancelsAcquireAndReleasesNothing() {
    // given
    TreeState treeState = new TreeState();
    resource.onTick(worker, treeState);
    TaskId acquiring = executor.pendingTaskOf(new NodeId("root/0"));

    // when
    resource.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).containsExactly(acquiring);
    assertThat(executor.pendingTasks()).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelWhileUsingCancelsBodyAndReleasesFireAndForget() {
    // given
    List<TaskId> notified = new ArrayList<>();
    executor.addCompletionListener((run, task) -> notified.add(task));
    TreeState treeState = new TreeState();
    resource.onTick(worker, treeState);
    executor.complete(executor.pendingTaskOf(new NodeId("root/0")));
    notified.clear();
    resource.onTick(worker, treeState);
    TaskId using = executor.pendingTaskOf(new NodeId("root/1"));

    // when
    resource.cancel(treeState);
    executor.completeAll();

    // then
    assertThat(executor.cancelledTasks()).containsExactly(using);
    assertThat(released).containsExactly("sandbox-for-pr-7");
    assertThat(notified).isEmpty(); // fire-and-forget
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelWhileReleasingLeavesReleaseRunning() {
    // given
    TreeState treeState = new TreeState();
    bodyResult.set(TickResult.SUCCESS);
    ensure.onTick(worker, treeState);

    // when
    ensure.cancel(treeState);
    executor.completeAll();

    // then
    assertThat(executor.cancelledTasks()).isEmpty();
    assertThat(released).containsExactly("claim-1"); // once, not again on cancel
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelWhenNotRunningDoesNothing() {
    // given
    TreeState treeState = new TreeState();

    // when
    ensure.cancel(treeState);

    // then
    assertThat(executor.pendingTasks()).isEmpty();
  }

  @Test
  void releasesWhenReactiveGuardPreemptsBody() {
    // given
    JabetNode<Worker, ?> tree = Jabet.tree(services, root -> root
        .reactiveSelector(sel -> sel
            .condition(bb -> bb.abort)
            .ensure(bb -> bb.claim, body -> body.actionWithResult(bb -> TickResult.RUNNING),
                released::add)));
    TreeState treeState = new TreeState();
    tree.onTick(worker, treeState);

    // when
    worker.abort = true;
    TickResult result = tree.onTick(worker, treeState);
    executor.completeAll();

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(released).containsExactly("claim-1");
  }

  @Test
  void releasesWhenTimeoutAboveExpires() {
    // given
    JabetNode<Worker, ?> tree = Jabet.tree(services, root -> root
        .timeout(Duration.ofMinutes(5), t -> t
            .ensure(bb -> bb.claim, body -> body.actionWithResult(bb -> TickResult.RUNNING),
                released::add)));
    TreeState treeState = new TreeState();
    tree.onTick(worker, treeState);

    // when
    clock.advance(Duration.ofMinutes(6));
    TickResult result = tree.onTick(worker, treeState);
    executor.completeAll();

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(released).containsExactly("claim-1");
  }

  @Test
  void resumesReleaseFromStoredMemoryWithoutTickingBody() {
    // given: a crash while releasing
    TaskId releaseTask = executor.submit(
        new com.github.warmuuh.jabet.spi.TaskRequest(RunId.random(), null, NodeId.root(), "claim-1"),
        input -> released.add((String) input));
    TreeState treeState = new TreeState();
    treeState.put(NodeId.root(), new EnsureMemory(Phase.RELEASING, "claim-1", TickResult.FAILURE, releaseTask));
    JabetEnsure<?, ?> node = (JabetEnsure<?, ?>) ensure;

    // when
    TickResult waiting = ensure.onTick(worker, treeState);
    TaskId pending = node.pendingTask(treeState).orElseThrow();
    executor.completeAll();
    TickResult result = ensure.onTick(worker, treeState);

    // then
    assertThat(waiting).isEqualTo(TickResult.RUNNING);
    assertThat(pending).isEqualTo(releaseTask);
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(released).containsExactly("claim-1");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void waitsForNoTaskWhileBodyRuns() {
    // given
    TreeState treeState = new TreeState();
    ensure.onTick(worker, treeState);

    // when / then
    assertThat(((JabetEnsure<?, ?>) ensure).pendingTask(treeState)).isEmpty();
  }

  @Test
  void executeRunsReleaseOnAnyPod() {
    // when
    ((JabetEnsure<?, ?>) ensure).execute("claim-9");

    // then
    assertThat(released).containsExactly("claim-9");
  }

  @Test
  void assignsIdsAndRendersKinds() {
    // when
    String rendered = JabetTrees.render(resource);
    String renderedEnsure = JabetTrees.render(ensure);

    // then
    assertThat(resource.getChildren()).extracting(child -> ((JabetAbstractNode<?, ?>) child).getNodeId())
        .containsExactly(new NodeId("root/0"), new NodeId("root/1"));
    assertThat(ensure.getChildren()).extracting(child -> ((JabetAbstractNode<?, ?>) child).getNodeId())
        .containsExactly(new NodeId("root/0"));
    assertThat(rendered).startsWith("Ensure \"sandbox\" [resource]");
    assertThat(renderedEnsure).startsWith("Ensure \"release claim\" [ensure]");
    assertThat(JabetTrees.fingerprint(resource)).isNotEqualTo(JabetTrees.fingerprint(ensure));
  }

  @Test
  void rejectsMissingBody() {
    assertThatThrownBy(() -> Jabet.<Worker>tree(services, root -> root
        .ensure(bb -> bb.claim, body -> {}, released::add)))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("ensure root has no node");
  }
}
