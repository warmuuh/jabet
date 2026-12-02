package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetOnFailureTest {

  static final class Investigation {
    Failure failure;
    boolean failureBound;
    final List<String> log = new ArrayList<>();

    void setFailure(Failure failure) {
      this.failure = failure;
      this.failureBound = true;
    }
  }

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final Investigation investigation = new Investigation();

  @Test
  void doesNotRunHandlerWhenBodySucceeds() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.action(bb -> bb.log.add("investigate")),
            Investigation::setFailure,
            handler -> handler.action(bb -> bb.log.add("tell human"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("investigate");
    assertThat(investigation.failureBound).isFalse();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void bindsFailureAndRecoversWhenHandlerSucceeds() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.sequence(steps -> steps
                .action(bb -> bb.log.add("load"))
                .action(bb -> {
                  throw new IllegalStateException("Grafana down");
                })),
            Investigation::setFailure,
            handler -> handler.action(bb -> bb.log.add("tell human: " + bb.failure.message()))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.failure).isEqualTo(new Failure(new NodeId("root/0/1"), FailureKind.ERROR,
        IllegalStateException.class.getName(), "Grafana down"));
    assertThat(investigation.log).containsExactly("load", "tell human: Grafana down");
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
            Investigation::setFailure,
            handler -> handler.forceFailure(notify -> notify.action(bb -> bb.log.add("tell human")))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(investigation.log).containsExactly("tell human");
    assertThat(treeState.lastFailure()).contains(investigation.failure);
  }

  @Test
  void bindsNullForFailureWithoutErrorAndIgnoresEarlierFailures() {
    // given: an earlier error in the run, then a body that fails plainly
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.condition(bb -> false),
            Investigation::setFailure,
            handler -> handler.action(bb -> bb.log.add("handled"))));
    TreeState treeState = new TreeState();
    treeState.recordFailure(new Failure(new NodeId("root/9"), FailureKind.ERROR, null, "earlier"));

    // when
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.failureBound).isTrue();
    assertThat(investigation.failure).isNull();
  }

  @Test
  void handlesFailureOfAsyncBodyWithAsyncHandler() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.<String, String>asyncAction(bb -> "incident", incident -> {
              throw new TransientException("429");
            }, (bb, hypothesis) -> bb.log.add(hypothesis)),
            Investigation::setFailure,
            handler -> handler.asyncAction(bb -> bb.failure.kind(), kind -> "notified about " + kind,
                (bb, sent) -> bb.log.add(sent))));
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
  void cancelStopsRunningHandler() {
    // given: the body failed, the handler's task is running
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .onFailure(body -> body.condition(bb -> false),
            Investigation::setFailure,
            handler -> handler.asyncAction(bb -> "x", x -> x, (bb, x) -> bb.log.add(x))));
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
            Investigation::setFailure,
            handler -> handler.action(bb -> { })));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);

    // when
    tree.cancel(treeState);

    // then: the once cache inside the body survives
    assertThat(treeState.contains(new NodeId("root/0"))).isTrue();
  }
}
