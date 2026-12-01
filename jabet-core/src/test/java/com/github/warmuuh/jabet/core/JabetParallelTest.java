package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetParallelTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<String> blackboard = new ArrayList<>();

  @Test
  void requireAllSucceedsWhenAllChildrenSucceed() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .parallel(ParallelPolicy.REQUIRE_ALL, tools -> tools
            .asyncAction(bb -> "grafana", query -> query + " ok", List::add)
            .asyncAction(bb -> "kibana", query -> query + " ok", List::add)
            .action(bb -> bb.add("sync ok"))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(blackboard, treeState);
    executor.complete(executor.pendingTaskOf(new NodeId("root/0")));
    TickResult second = tree.onTick(blackboard, treeState);
    executor.complete(executor.pendingTaskOf(new NodeId("root/1")));
    TickResult third = tree.onTick(blackboard, treeState);

    // then: the finished sync action is not ticked again
    assertThat(List.of(first, second, third))
        .containsExactly(TickResult.RUNNING, TickResult.RUNNING, TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("sync ok", "grafana ok", "kibana ok");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void requireAllFailsOnFirstFailureAndCancelsRunningChildren() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .parallel(ParallelPolicy.REQUIRE_ALL, tools -> tools
            .asyncAction(bb -> "slow", query -> query, List::add)
            .<String, String>asyncAction(bb -> "broken", query -> {
              throw new IllegalStateException(query);
            }, List::add)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    TaskId slow = executor.pendingTaskOf(new NodeId("root/0"));
    executor.complete(executor.pendingTaskOf(new NodeId("root/1")));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(executor.cancelledTasks()).containsExactly(slow);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void requireOneSucceedsOnFirstSuccessAndCancelsTheRest() {
    // given: race two approaches
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .parallel(ParallelPolicy.REQUIRE_ONE, race -> race
            .asyncAction(bb -> "honeycomb", query -> query, List::add)
            .asyncAction(bb -> "kibana", query -> query, List::add)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    TaskId honeycomb = executor.pendingTaskOf(new NodeId("root/0"));
    executor.complete(executor.pendingTaskOf(new NodeId("root/1")));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("kibana");
    assertThat(executor.cancelledTasks()).containsExactly(honeycomb);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void requireOneFailsWhenAllChildrenFail() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .parallel(ParallelPolicy.REQUIRE_ONE, race -> race
            .condition(bb -> false)
            .actionWithResult(bb -> TickResult.FAILURE)));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelCancelsAllRunningChildren() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .parallel(ParallelPolicy.REQUIRE_ALL, tools -> tools
            .asyncAction(bb -> "a", query -> query, List::add)
            .asyncAction(bb -> "b", query -> query, List::add)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    List<TaskId> running = executor.pendingTasks();

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).containsExactlyInAnyOrderElementsOf(running);
    assertThat(treeState.isEmpty()).isTrue();
  }
}
