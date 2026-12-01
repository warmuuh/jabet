package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class JabetSequenceTest {

  private final List<String> calls = new ArrayList<>();

  private final JabetNode<Object, ?> tree = Jabet.tree(root -> root
      .sequence(seq -> seq
          .action(bb -> calls.add("a"))
          .sequence(inner -> inner
              .action(bb -> calls.add("b"))
              .action(bb -> calls.add("c")))));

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
            .action(bb -> calls.add("a"))
            .action(bb -> {
              throw new IllegalStateException("boom");
            })
            .action(bb -> calls.add("c"))));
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
  void resumesRunningChildWithoutRerunningEarlierChildren() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Object, ?> polling = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(bb -> calls.add("a"))
            .actionWithResult(bb -> {
              calls.add("poll");
              return done.get() ? TickResult.SUCCESS : TickResult.RUNNING;
            })
            .action(bb -> calls.add("c"))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = polling.onTick(null, treeState);
    done.set(true);
    TickResult second = polling.onTick(null, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "poll", "poll", "c");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelRestartsFromFirstChild() {
    // given
    JabetNode<Object, ?> polling = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(bb -> calls.add("a"))
            .actionWithResult(bb -> TickResult.RUNNING)));
    TreeState treeState = new TreeState();
    polling.onTick(null, treeState);

    // when
    polling.cancel(treeState);
    polling.onTick(null, treeState);

    // then
    assertThat(calls).containsExactly("a", "a");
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
