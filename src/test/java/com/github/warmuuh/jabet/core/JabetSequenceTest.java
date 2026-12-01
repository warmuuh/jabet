package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetSequenceTest {

  private final List<String> calls = new ArrayList<>();

  private final JabetNode<Object, ?> tree = Jabet.tree(root -> root
      .sequence(seq -> seq
          .action(() -> calls.add("a"))
          .sequence(inner -> inner
              .action(() -> calls.add("b"))
              .action(() -> calls.add("c")))));

  @Test
  void runsChildrenInOrderAndSucceeds() {
    // given
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "b", "c");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void stopsAtFirstFailure() {
    // given
    JabetNode<Object, ?> failing = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(() -> calls.add("a"))
            .action(() -> {
              throw new IllegalStateException("boom");
            })
            .action(() -> calls.add("c"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = failing.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(calls).containsExactly("a");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void resumesAtRememberedChild() {
    // given: state as left behind by a previous tick where root/1 was running
    TreeState treeState = new TreeState();
    treeState.put(NodeId.root(), new SequenceMemory(1));

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("b", "c");
  }

  @Test
  void resetClearsMemoryOfWholeSubtree() {
    // given
    TreeState treeState = new TreeState();
    treeState.put(NodeId.root(), new SequenceMemory(1));
    treeState.put(new NodeId("root/1"), new SequenceMemory(1));

    // when
    tree.reset(treeState);

    // then
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelClearsMemoryOfRunningPath() {
    // given
    TreeState treeState = new TreeState();
    treeState.put(NodeId.root(), new SequenceMemory(1));
    treeState.put(new NodeId("root/1"), new SequenceMemory(1));

    // when
    tree.cancel(treeState);

    // then
    assertThat(treeState.isEmpty()).isTrue();
    assertThat(calls).isEmpty();
  }

  @Test
  void sharesTreeAcrossIndependentRuns() {
    // given
    TreeState runA = new TreeState();
    TreeState runB = new TreeState();
    runA.put(NodeId.root(), new SequenceMemory(1));

    // when
    tree.onTick(null, runB);
    tree.onTick(null, runA);

    // then
    assertThat(calls).containsExactly("a", "b", "c", "b", "c");
  }
}
