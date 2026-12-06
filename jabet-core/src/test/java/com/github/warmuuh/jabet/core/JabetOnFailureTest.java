package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetOnFailure.OnFailureMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class JabetOnFailureTest {

  static final class Investigation {
    final List<Object> log = new ArrayList<>();
  }

  private static final Failure GRAFANA_DOWN = new Failure(new NodeId("root/0/1"), FailureKind.ERROR,
      IllegalStateException.class.getName(), "Grafana down");

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final Investigation investigation = new Investigation();

  @Test
  void doesNotRunHandlerWhenBodySucceeds() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.action(bb -> bb.log.add("investigate")),
            (failure, handler) -> handler.action(bb -> bb.log.add("tell human"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("investigate");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void givesHandlerTheFailureAndRecoversWhenHandlerSucceeds() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.sequence(steps -> steps
                .action(bb -> bb.log.add("load"))
                .action(bb -> {
                  throw new IllegalStateException("Grafana down");
                })),
            (failure, handler) -> handler.action(bb -> bb.log.add(failure.get()))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("load", GRAFANA_DOWN);
    assertThat(treeState.lastFailure()).isEmpty(); // recovered
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void stillFailsWhenHandlerOnlyReacts() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.action(bb -> {
              throw new IllegalStateException("Grafana down");
            }),
            (failure, handler) -> handler.forceFailure(notify -> notify
                .action(bb -> bb.log.add(failure.get().message())))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(investigation.log).containsExactly("Grafana down");
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.message()).isEqualTo("Grafana down"));
  }

  @Test
  void givesNullForFailureWithoutErrorAndIgnoresEarlierFailures() {
    // given: an earlier error in the run, then a body that fails plainly
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.condition(bb -> false),
            (failure, handler) -> handler.action(bb -> bb.log.add(String.valueOf(failure.get())))));
    TreeState treeState = new TreeState();
    treeState.recordFailure(new Failure(new NodeId("root/9"), FailureKind.ERROR, null, "earlier"));

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("null");
  }

  @Test
  void handlesFailureOfAsyncBodyWithAsyncHandler() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.<String, String>asyncAction(bb -> "incident", incident -> {
              throw new TransientException("429");
            }, (bb, hypothesis) -> bb.log.add(hypothesis)),
            (failure, handler) -> handler.asyncAction(bb -> failure.get().kind(),
                kind -> "notified about " + kind, (bb, sent) -> bb.log.add(sent))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);
    executor.completeAll();

    // when
    TickResult handling = tree.onTick(investigation, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(handling).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("notified about TRANSIENT");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void runningHandlerReadsTheFailureAfterRestoredState() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure("investigation failed", body -> body.sequence(steps -> steps
                .action(bb -> { })
                .action(bb -> {
                  throw new IllegalStateException("Grafana down");
                })),
            (failure, handler) -> handler.actionWithResult(bb -> {
              bb.log.add(failure.get());
              return done.get() ? TickResult.SUCCESS : TickResult.RUNNING;
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(investigation, treeState);
    TreeState restored = TreeState.restore(treeState.runId(), treeState.tree(), treeState.memorySnapshot());
    done.set(true);
    TickResult second = tree.onTick(investigation, restored);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(treeState.<NodeMemory>get(NodeId.root(), null))
        .isEqualTo(new OnFailureMemory(true, 0, GRAFANA_DOWN));
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly(GRAFANA_DOWN, GRAFANA_DOWN);
    assertThat(restored.isEmpty()).isTrue();
    assertThat(tree.getMetadata().label()).isEqualTo("investigation failed");
  }

  @Test
  void failureIsReadOnly() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure("cause", body -> body.condition(bb -> false),
            (failure, handler) -> handler.action(bb -> failure.set(null))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.type()).isEqualTo(JabetException.class.getName());
      assertThat(failure.message()).contains("cause", "read-only");
    });
  }

  @Test
  void failureIsNotAvailableInHandlerTasks() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.condition(bb -> false),
            (failure, handler) -> handler.<String, String>asyncAction(bb -> "in",
                in -> String.valueOf(failure.get()), (bb, out) -> bb.log.add(out))));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(investigation, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.type()).isEqualTo(JabetException.class.getName()));
    assertThat(investigation.log).isEmpty();
  }

  @Test
  void cancelStopsRunningHandler() {
    // given: the body failed, the handler's task is running
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.condition(bb -> false),
            (failure, handler) -> handler.asyncAction(bb -> "x", x -> x, (bb, x) -> bb.log.add(x))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);
    var task = executor.pendingTaskOf(new NodeId("root/1"));

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).containsExactly(task);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelWithoutRunningChildDoesNothing() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.once(o -> o.action(bb -> bb.log.add("once"))),
            (failure, handler) -> handler.action(bb -> { })));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);

    // when
    tree.cancel(treeState);

    // then: the once cache inside the body survives
    assertThat(treeState.contains(new NodeId("root/0"))).isTrue();
  }
}
