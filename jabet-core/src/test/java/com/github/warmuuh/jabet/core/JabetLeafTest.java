package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetLeafTest {

  @Test
  void actionReceivesBlackboard() {
    // given
    List<String> blackboard = new ArrayList<>();
    JabetNode<List<String>, ?> tree = Jabet.tree(root -> root.action(bb -> bb.add("done")));

    // when
    TickResult result = tree.onTick(blackboard, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("done");
  }

  @Test
  void actionRunsAgainOnEveryTick() {
    // given
    List<String> blackboard = new ArrayList<>();
    JabetNode<List<String>, ?> tree = Jabet.tree(root -> root.action(bb -> bb.add("tick")));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(blackboard, treeState);
    tree.onTick(blackboard, treeState);

    // then
    assertThat(blackboard).containsExactly("tick", "tick");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void actionReturningNullIsAnError() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.actionWithResult(bb -> null));

    // when / then
    assertThatThrownBy(() -> tree.onTick(null, new TreeState()))
        .isInstanceOf(JabetExecutionException.class)
        .hasMessage("action root returned null");
  }

  @Test
  void conditionMapsPredicateToResult() {
    // given
    JabetNode<String, ?> tree = Jabet.tree(root -> root.condition(bb -> bb.startsWith("ok")));

    // when / then
    assertThat(tree.onTick("ok", new TreeState())).isEqualTo(TickResult.SUCCESS);
    assertThat(tree.onTick("nope", new TreeState())).isEqualTo(TickResult.FAILURE);
  }

  @Test
  void conditionThatThrowsFails() {
    // given
    JabetNode<String, ?> tree = Jabet.tree(root -> root.condition(bb -> bb.isEmpty()));

    // when
    TickResult result = tree.onTick(null, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }
}
