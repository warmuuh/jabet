package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class FailureTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<String> blackboard = new ArrayList<>(List.of("incident"));

  @Test
  void recordsExceptionOfAction() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .action(bb -> bb.add("load"))
            .action(bb -> {
              throw new IllegalStateException("Grafana down");
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).contains(new Failure(new NodeId("root/1"), FailureKind.ERROR,
        IllegalStateException.class.getName(), "Grafana down"));
    assertThat(treeState.failureCount()).isEqualTo(1);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void recordsNothingForPlainFailure() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .condition(bb -> false)
            .actionWithResult(bb -> TickResult.FAILURE)));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).isEmpty();
    assertThat(treeState.failureCount()).isZero();
  }

  @Test
  void recordsTransientFailureOfTaskWithItsCause() {
    // given: work that throws a checked exception caused by a rate limit
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .<String, String>asyncAction(bb -> bb.getFirst(), incident -> {
          throw new IOException("LLM call failed", new TransientException("429 Too Many Requests"));
        }, List::add));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(NodeId.root());
      assertThat(failure.kind()).isEqualTo(FailureKind.TRANSIENT);
      assertThat(failure.isTransient()).isTrue();
      assertThat(failure.type()).isEqualTo(IOException.class.getName());
      assertThat(failure.message()).isEqualTo("LLM call failed");
    });
  }

  @Test
  void recordsLostTask() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .asyncAction(bb -> bb.getFirst(), incident -> "hypothesis", List::add));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.lose(executor.pendingTasks().getFirst());

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(
        failure -> assertThat(failure.kind()).isEqualTo(FailureKind.LOST));
  }

  @Test
  void recordsInvalidDecisionOfChoose() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .choose(bb -> "which?", choice -> 7, options -> options
            .action("only option", bb -> bb.add("ran"))));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(NodeId.root());
      assertThat(failure.message()).contains("7");
    });
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void keepsMostRecentFailure() {
    // given: a selector whose first option fails with an error, the second without
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .selector(options -> options
            .action(bb -> {
              throw new IllegalStateException("first");
            })
            .condition(bb -> {
              throw new IllegalArgumentException("second");
            })
            .condition(bb -> false)));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(blackboard, treeState);

    // then
    assertThat(treeState.lastFailure()).hasValueSatisfying(
        failure -> assertThat(failure.message()).isEqualTo("second"));
    assertThat(treeState.failureCount()).isEqualTo(2);
  }
}
