package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class JabetSelectorTest {

  private final List<String> calls = new ArrayList<>();

  @Test
  void succeedsWithFirstSucceedingChild() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .selector(sel -> sel
            .actionWithResult(bb -> record("a", TickResult.FAILURE))
            .actionWithResult(bb -> record("b", TickResult.SUCCESS))
            .actionWithResult(bb -> record("c", TickResult.SUCCESS))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "b");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsWhenAllChildrenFail() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .selector(sel -> sel
            .actionWithResult(bb -> record("a", TickResult.FAILURE))
            .action(bb -> {
              calls.add("b");
              throw new IllegalStateException("boom");
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(calls).containsExactly("a", "b");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void resumesRunningChildWithoutRecheckingEarlierChildren() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .selector(sel -> sel
            .actionWithResult(bb -> record("a", TickResult.FAILURE))
            .actionWithResult(bb -> record("poll", done.get() ? TickResult.SUCCESS : TickResult.RUNNING))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(null, treeState);
    done.set(true);
    TickResult second = tree.onTick(null, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "poll", "poll");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void worksAsIfElseWithConditionGuard() {
    // given: if (flag) { "then" } else { "else" }
    JabetNode<AtomicBoolean, ?> tree = Jabet.tree(root -> root
        .selector(sel -> sel
            .sequence(then -> then
                .condition(AtomicBoolean::get)
                .action(bb -> calls.add("then")))
            .action(bb -> calls.add("else"))));

    // when
    tree.onTick(new AtomicBoolean(true), new TreeState());
    tree.onTick(new AtomicBoolean(false), new TreeState());

    // then
    assertThat(calls).containsExactly("then", "else");
  }

  @Test
  void cancelRestartsFromFirstChild() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .selector(sel -> sel
            .actionWithResult(bb -> record("a", TickResult.FAILURE))
            .actionWithResult(bb -> TickResult.RUNNING)));
    TreeState treeState = new TreeState();
    tree.onTick(null, treeState);

    // when
    tree.cancel(treeState);
    tree.onTick(null, treeState);

    // then
    assertThat(calls).containsExactly("a", "a");
  }

  private TickResult record(String call, TickResult result) {
    calls.add(call);
    return result;
  }
}
