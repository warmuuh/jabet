package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetAsyncActionTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<String> blackboard = new ArrayList<>(List.of("incident"));

  private final JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
      .asyncAction(bb -> bb.getFirst(), incident -> "hypothesis for " + incident, List::add));

  @Test
  void startsTaskAndReturnsRunning() {
    // given
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(executor.pendingTasks()).hasSize(1);
    assertThat(blackboard).containsExactly("incident");
  }

  @Test
  void staysRunningWhileTaskIsPending() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(executor.pendingTasks()).hasSize(1);
  }

  @Test
  void appliesResultWhenTaskIsDone() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("incident", "hypothesis for incident");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsWhenWorkThrows() {
    // given
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .asyncAction(bb -> bb.getFirst(), incident -> {
          throw new IllegalStateException("LLM down");
        }, (bb, result) -> bb.add("never")));
    TreeState treeState = new TreeState();
    failing.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).containsExactly("incident");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsWhenWorkThrowsCheckedException() {
    // given: e.g. an HTTP client of a tool
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .<String, String>asyncAction(bb -> bb.getFirst(), incident -> {
          throw new java.io.IOException("grafana unreachable");
        }, List::add));
    TreeState treeState = new TreeState();
    failing.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }

  @Test
  void failsWithoutSubmittingWhenInputThrows() {
    // given
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .asyncAction(bb -> bb.get(5), input -> input, List::add));
    TreeState treeState = new TreeState();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(executor.pendingTasks()).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsWhenApplyThrows() {
    // given
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .asyncAction(bb -> bb.getFirst(), input -> input, (bb, result) -> {
          throw new IllegalStateException("cannot apply");
        }));
    TreeState treeState = new TreeState();
    failing.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }

  @Test
  void failsWhenTaskIsLost() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.lose(executor.pendingTasks().getFirst());

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void applyCanDecideResult() {
    // given
    JabetNode<List<String>, ?> judge = Jabet.tree(services, root -> root
        .asyncActionWithResult(bb -> bb.getFirst(), incident -> false,
            (bb, verdict) -> verdict ? TickResult.SUCCESS : TickResult.FAILURE));
    TreeState treeState = new TreeState();
    judge.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = judge.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }

  @Test
  void cancelCancelsRunningTask() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    TaskId taskId = executor.pendingTasks().getFirst();

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).containsExactly(taskId);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void startsNewTaskOnNextRunAfterSuccess() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();
    tree.onTick(blackboard, treeState);

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(executor.pendingTasks()).hasSize(1);
  }
}
