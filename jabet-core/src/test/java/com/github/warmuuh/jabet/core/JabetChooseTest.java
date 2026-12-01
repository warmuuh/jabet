package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetChoose.ChooseMemory;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class JabetChooseTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<String> blackboard = new ArrayList<>();
  private final List<Choice> decisions = new CopyOnWriteArrayList<>();

  private JabetNode<List<String>, ?> tree(int decision) {
    return Jabet.tree(services, root -> root
        .choose(bb -> "error rate up after deploy",
            choice -> {
              decisions.add(choice);
              return decision;
            },
            options -> options
                .action(bb -> bb.add("checked deploy")).label("check recent deploys")
                .actionWithResult(bb -> {
                  bb.add("checked db");
                  return TickResult.FAILURE;
                }).label("check database")
                .action(bb -> bb.add("unlabeled"))));
  }

  @Test
  void decidesAsTaskThenRunsOnlyTheChosenChild() {
    // given
    JabetNode<List<String>, ?> tree = tree(0);
    TreeState treeState = new TreeState();

    // when
    TickResult deciding = tree.onTick(blackboard, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(deciding).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("checked deploy");
    assertThat(decisions).containsExactly(new Choice("error rate up after deploy",
        List.of("check recent deploys", "check database", "root/2")));
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void returnsResultOfChosenChild() {
    // given
    JabetNode<List<String>, ?> tree = tree(1);
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).containsExactly("checked db");
  }

  @Test
  void appliesDecisionValueToGetTheIndex() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .choose(bb -> "error rate up",
            choice -> "1:queries are slow",
            (bb, decision) -> {
              bb.add("reason " + decision.substring(2));
              return Integer.parseInt(decision.substring(0, 1));
            },
            options -> options
                .action(bb -> bb.add("checked deploy"))
                .action(bb -> bb.add("checked db"))));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("reason queries are slow", "checked db");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsIfApplyingTheDecisionThrows() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .choose(bb -> "error rate up",
            choice -> "not a number",
            (bb, decision) -> Integer.parseInt(decision),
            options -> options.action(bb -> bb.add("checked deploy"))));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsOnInvalidChoice() {
    // given
    JabetNode<List<String>, ?> tree = tree(3);
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void decidesAgainOnNextRun() {
    // given
    JabetNode<List<String>, ?> tree = tree(0);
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

  @Test
  void keepsRunningChosenChild() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .choose(bb -> "?", choice -> 1, options -> options
            .action(bb -> bb.add("never"))
            .asyncAction(bb -> "slow", q -> q, List::add)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll(); // decision

    // when
    TickResult running = tree.onTick(blackboard, treeState);
    executor.completeAll(); // chosen child
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(running).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("slow");
  }

  @Test
  void cancelCancelsPendingDecision() {
    // given
    JabetNode<List<String>, ?> tree = tree(0);
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    TaskId decision = executor.pendingTasks().getFirst();

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).containsExactly(decision);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelCancelsChosenChild() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .choose(bb -> "?", choice -> 0, options -> options
            .asyncAction(bb -> "slow", q -> q, List::add)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();
    tree.onTick(blackboard, treeState);
    TaskId child = executor.pendingTaskOf(new NodeId("root/0"));

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).containsExactly(child);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void remembersDecisionInMemory() {
    // given
    JabetNode<List<String>, ?> tree = tree(0);
    TreeState treeState = new TreeState();

    // when
    tree.onTick(blackboard, treeState);

    // then
    assertThat(treeState.<NodeMemory>get(NodeId.root(), null))
        .isEqualTo(new ChooseMemory(executor.pendingTasks().getFirst(), null));
  }
}
