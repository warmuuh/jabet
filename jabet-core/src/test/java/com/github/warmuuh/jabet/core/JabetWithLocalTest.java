package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetWithLocal.LocalMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class JabetWithLocalTest {

  static final class Story {
    int maxRounds = 3;
    final List<Object> log = new ArrayList<>();
  }

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final Story story = new Story();

  @Test
  void initialisesValueAndSharesItBetweenLeavesOfTheSubtree() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .withLocal("round", () -> 0, (round, b) -> b
            .repeatWhile(bb -> round.get() < bb.maxRounds, 10, r -> r
                .sequence(s -> s
                    .action(bb -> round.update(i -> i + 1))
                    .action(bb -> bb.log.add(round.get()))))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(story, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(story.log).containsExactly(1, 2, 3);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void keepsValueWhileRunningAndAcrossRestoredState() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .withLocal("seen", () -> "start", (seen, b) -> b
            .sequence(s -> s
                .action(bb -> seen.set("first"))
                .actionWithResult(bb -> {
                  bb.log.add(seen.get());
                  return done.get() ? TickResult.SUCCESS : TickResult.RUNNING;
                }))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(story, treeState);
    TreeState restored = TreeState.restore(treeState.runId(), treeState.tree(), treeState.memorySnapshot());
    done.set(true);
    TickResult second = tree.onTick(story, restored);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(treeState.<NodeMemory>get(NodeId.root(), null)).isEqualTo(new LocalMemory("first"));
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(story.log).containsExactly("first", "first");
    assertThat(restored.isEmpty()).isTrue();
  }

  @Test
  void dropsValueWhenSubtreeFails() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .withLocal("count", () -> 0, (count, b) -> b
            .sequence(s -> s
                .action(bb -> bb.log.add(count.update(i -> i + 1)))
                .condition(bb -> false))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(story, treeState);
    TickResult second = tree.onTick(story, treeState);

    // then
    assertThat(List.of(first, second)).containsExactly(TickResult.FAILURE, TickResult.FAILURE);
    assertThat(story.log).containsExactly(1, 1);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void dropsValueAndCancelsTasksWhenCancelled() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(services, root -> root
        .withLocal("count", () -> 0, (count, b) -> b
            .sequence(s -> s
                .action(bb -> count.set(5))
                .<String, String>asyncAction(bb -> "in", in -> in, (bb, out) -> {}))));
    TreeState treeState = new TreeState();
    tree.onTick(story, treeState);
    TaskId task = executor.pendingTaskOf(NodeId.root().child(0).child(1));

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).contains(task);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void reactiveReentryStartsWithFreshValue() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .reactiveSequence(s -> s
            .withLocal("count", () -> 0, (count, b) -> b
                .action(bb -> bb.log.add(count.update(i -> i + 1))))
            .actionWithResult(bb -> TickResult.RUNNING)));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(story, treeState);
    tree.onTick(story, treeState);

    // then
    assertThat(story.log).containsExactly(1, 1);
  }

  @Test
  void localsWithTheSameNameDoNotClash() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .sequence(s -> s
            .withLocal("x", () -> "outer", (outer, b) -> b
                .sequence(o -> o
                    .withLocal("x", () -> "inner", (inner, ib) -> ib
                        .action(bb -> {
                          inner.set("inner changed");
                          bb.log.add(outer.get() + "/" + inner.get());
                        }))
                    .action(bb -> bb.log.add(outer.get()))))
            .withLocal("x", () -> "sibling", (sibling, b) -> b
                .action(bb -> bb.log.add(sibling.get())))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(story, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(story.log).containsExactly("outer/inner changed", "outer", "sibling");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsWhenUsedOutsideItsSubtree() {
    // given
    AtomicReference<Local<Integer>> leaked = new AtomicReference<>();
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .sequence(s -> s
            .withLocal("round", () -> 1, (round, b) -> {
              leaked.set(round);
              b.action(bb -> {});
            })
            .action(bb -> bb.log.add(leaked.get().get()))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(story, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(NodeId.root().child(1));
      assertThat(failure.type()).isEqualTo(JabetException.class.getName());
      assertThat(failure.message()).contains("round");
    });
    assertThat(story.log).isEmpty();
  }

  @Test
  void failsWhenUsedInTaskWork() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(services, root -> root
        .withLocal("round", () -> 1, (round, b) -> b
            .<String, Integer>asyncAction(bb -> "in", in -> round.get(), (bb, out) -> bb.log.add(out))));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(story, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(story, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.type()).isEqualTo(JabetException.class.getName()));
    assertThat(story.log).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsIfInitialThrows() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .withLocal("broken", () -> {
          throw new IllegalStateException("no value");
        }, (broken, b) -> b.action(bb -> bb.log.add("ran"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(story, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(NodeId.root());
      assertThat(failure.message()).isEqualTo("no value");
    });
    assertThat(story.log).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void nullIsAValidInitialValue() {
    // given
    JabetNode<Story, ?> tree = Jabet.tree(root -> root
        .withLocal("maybe", () -> (String) null, (maybe, b) -> b
            .sequence(s -> s
                .action(bb -> bb.log.add(String.valueOf(maybe.get())))
                .action(bb -> maybe.set("set"))
                .action(bb -> bb.log.add(maybe.get())))));

    // when
    TickResult result = tree.onTick(story, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(story.log).containsExactly("null", "set");
  }
}
