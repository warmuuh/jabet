package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.core.JabetOnce.OnceMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class JabetDecoratorTest {

  private final List<String> calls = new ArrayList<>();

  @ParameterizedTest
  @CsvSource({
      "SUCCESS, FAILURE, SUCCESS, FAILURE",
      "FAILURE, SUCCESS, SUCCESS, FAILURE",
      "RUNNING, RUNNING, RUNNING, RUNNING",
  })
  void mapsChildResult(TickResult child, TickResult inverted, TickResult forcedSuccess,
      TickResult forcedFailure) {
    assertThat(tick(Jabet.tree(root -> root.inverter(c -> c.actionWithResult(bb -> child)))))
        .isEqualTo(inverted);
    assertThat(tick(Jabet.tree(root -> root.forceSuccess(c -> c.actionWithResult(bb -> child)))))
        .isEqualTo(forcedSuccess);
    assertThat(tick(Jabet.tree(root -> root.forceFailure(c -> c.actionWithResult(bb -> child)))))
        .isEqualTo(forcedFailure);
  }

  @Test
  void onceReturnsCachedResultWithoutRerunningChild() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.once(c -> c.action(bb -> calls.add("side effect"))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(null, treeState);
    TickResult second = tree.onTick(null, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.SUCCESS);
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("side effect");
    assertThat(treeState.<NodeMemory>get(NodeId.root(), null)).isEqualTo(new OnceMemory(TickResult.SUCCESS));
  }

  @Test
  void onceKeepsTickingRunningChild() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.once(c -> c.actionWithResult(bb -> {
      calls.add("poll");
      return done.get() ? TickResult.SUCCESS : TickResult.RUNNING;
    })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(null, treeState);
    done.set(true);
    TickResult second = tree.onTick(null, treeState);
    TickResult third = tree.onTick(null, treeState);

    // then
    assertThat(List.of(first, second, third))
        .containsExactly(TickResult.RUNNING, TickResult.SUCCESS, TickResult.SUCCESS);
    assertThat(calls).containsExactly("poll", "poll");
  }

  @Test
  void resetClearsOnceCache() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.once(c -> c.action(bb -> calls.add("side effect"))));
    TreeState treeState = new TreeState();
    tree.onTick(null, treeState);

    // when
    tree.reset(treeState);
    tree.onTick(null, treeState);

    // then
    assertThat(calls).containsExactly("side effect", "side effect");
  }

  @Test
  void retryRunsChildUntilItSucceeds() {
    // given
    AtomicInteger attempts = new AtomicInteger();
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.retry(5, c -> c.actionWithResult(bb ->
        attempts.incrementAndGet() < 3 ? TickResult.FAILURE : TickResult.SUCCESS)));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(attempts).hasValue(3);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void retryFailsAfterMaxAttempts() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.retry(3, c -> c.actionWithResult(bb -> {
      calls.add("attempt");
      return TickResult.FAILURE;
    })));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(calls).containsExactly("attempt", "attempt", "attempt");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void retryResetsOnceInsideBetweenAttempts() {
    // given: the once-guarded step runs once per attempt, not once overall
    AtomicInteger attempts = new AtomicInteger();
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .retry(3, attempt -> attempt
            .sequence(seq -> seq
                .once(o -> o.action(bb -> calls.add("propose")))
                .actionWithResult(bb ->
                    attempts.incrementAndGet() < 2 ? TickResult.FAILURE : TickResult.SUCCESS))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("propose", "propose");
  }

  @Test
  void retryContinuesWithSameAttemptAfterRunning() {
    // given
    AtomicInteger ticks = new AtomicInteger();
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.retry(2, c -> c.actionWithResult(bb ->
        switch (ticks.incrementAndGet()) {
          case 1 -> TickResult.FAILURE;   // attempt 1 fails
          case 2 -> TickResult.RUNNING;   // attempt 2 is running
          default -> TickResult.FAILURE;  // attempt 2 fails, no attempts left
        })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(null, treeState);
    TickResult second = tree.onTick(null, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.FAILURE);
    assertThat(ticks).hasValue(3);
  }

  @Test
  void repeatRunsChildGivenTimes() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.repeat(3, c -> c.action(bb -> calls.add("run"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("run", "run", "run");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void repeatStopsAtFirstFailure() {
    // given
    AtomicInteger runs = new AtomicInteger();
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.repeat(5, c -> c.actionWithResult(bb ->
        runs.incrementAndGet() < 2 ? TickResult.SUCCESS : TickResult.FAILURE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(runs).hasValue(2);
  }

  @Test
  void repeatWhileRunsChildWhileConditionHolds() {
    // given
    Counter counter = new Counter();
    JabetNode<Counter, ?> tree = Jabet.tree(root -> root
        .repeatWhile(bb -> bb.value < 3, 10, c -> c.action(bb -> bb.value++)));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(counter, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(counter.value).isEqualTo(3);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void repeatWhilePassesIterationCountToCondition() {
    // given
    List<Integer> seen = new ArrayList<>();
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .repeatWhile((bb, i) -> seen.add(i) && i < 3, 10, c -> c.actionWithResult(bb ->
            seen.size() == 2 && !done.get() ? TickResult.RUNNING : TickResult.SUCCESS)));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(null, treeState);
    done.set(true);
    TickResult second = tree.onTick(null, treeState);

    // then: the running iteration 1 is resumed without checking the condition again
    assertThat(List.of(first, second)).containsExactly(TickResult.RUNNING, TickResult.SUCCESS);
    assertThat(seen).containsExactly(0, 1, 2, 3);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void repeatWhileSucceedsWithoutRunningChildIfConditionIsFalse() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .repeatWhile(bb -> false, 10, c -> c.action(bb -> calls.add("run"))));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).isEmpty();
  }

  @Test
  void repeatWhileFailsIfConditionStillHoldsAfterMaxIterations() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .repeatWhile(bb -> true, 3, c -> c.action(bb -> calls.add("run"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(null, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(calls).containsExactly("run", "run", "run");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void repeatWhileSucceedsIfConditionTurnsFalseInLastIteration() {
    // given
    Counter counter = new Counter();
    JabetNode<Counter, ?> tree = Jabet.tree(root -> root
        .repeatWhile(bb -> bb.value < 3, 3, c -> c.action(bb -> bb.value++)));

    // when
    TickResult result = tree.onTick(counter, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(counter.value).isEqualTo(3);
  }

  @Test
  void repeatWhileFailsIfConditionThrows() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.repeatWhile(bb -> {
      throw new IllegalStateException("broken");
    }, 3, c -> c.action(bb -> calls.add("run"))));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(calls).isEmpty();
  }

  @Test
  void repeatWhileStopsAtFirstFailure() {
    // given
    AtomicInteger runs = new AtomicInteger();
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.repeatWhile(bb -> true, 5,
        c -> c.actionWithResult(bb -> runs.incrementAndGet() < 2 ? TickResult.SUCCESS : TickResult.FAILURE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(runs).hasValue(2);
  }

  @Test
  void repeatWhileResumesRunningIterationWithoutCheckingCondition() {
    // given
    AtomicBoolean done = new AtomicBoolean();
    AtomicInteger checks = new AtomicInteger();
    Counter counter = new Counter();
    JabetNode<Counter, ?> tree = Jabet.tree(root -> root
        .repeatWhile(bb -> checks.incrementAndGet() > 0 && bb.value < 2, 10, c -> c
            .sequence(seq -> seq
                .actionWithResult(bb -> done.get() ? TickResult.SUCCESS : TickResult.RUNNING)
                .action(bb -> bb.value++))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(counter, treeState);
    TickResult second = tree.onTick(counter, treeState);
    done.set(true);
    TickResult third = tree.onTick(counter, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.RUNNING);
    assertThat(third).isEqualTo(TickResult.SUCCESS);
    assertThat(counter.value).isEqualTo(2);
    assertThat(checks).hasValue(3); // first iteration, second iteration, end of loop
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void repeatWhileResetsChildBetweenIterations() {
    // given
    Counter counter = new Counter();
    JabetNode<Counter, ?> tree = Jabet.tree(root -> root
        .repeatWhile(bb -> bb.value < 3, 10, c -> c.once(o -> o.action(bb -> bb.value++))));

    // when
    TickResult result = tree.onTick(counter, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(counter.value).isEqualTo(3);
  }

  @Test
  void repeatWhileRejectsInvalidMaxIterations() {
    assertThatThrownBy(() -> Jabet.tree(root -> root.repeatWhile(bb -> true, 0, c -> c.action(bb -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("root");
  }

  @Test
  void forEachRunsChildForEveryElement() {
    // given
    Items items = new Items(List.of("a", "b", "c"));
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .forEach("item", bb -> bb.items, (item, c) -> c.action(bb -> calls.add(item.get()))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(items, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "b", "c");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void forEachSucceedsForEmptyList() {
    // given
    Items items = new Items(List.of());
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .forEach("item", bb -> bb.items, (item, c) -> c.action(bb -> calls.add(item.get()))));

    // when
    TickResult result = tree.onTick(items, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).isEmpty();
  }

  @Test
  void forEachStopsAtFirstFailure() {
    // given
    Items items = new Items(List.of("a", "b", "c"));
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .forEach("item", bb -> bb.items, (item, c) -> c.actionWithResult(bb -> {
          calls.add(item.get());
          return item.get().equals("b") ? TickResult.FAILURE : TickResult.SUCCESS;
        })));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(items, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(calls).containsExactly("a", "b");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void forEachResumesRunningElementWithStoredElement() {
    // given
    AtomicBoolean done = new AtomicBoolean();
    AtomicInteger reads = new AtomicInteger();
    Items items = new Items(new ArrayList<>(List.of("a", "b")));
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .forEach("item", bb -> {
          reads.incrementAndGet();
          return bb.items;
        }, (item, c) -> c.sequence(seq -> seq
            .actionWithResult(bb -> done.get() ? TickResult.SUCCESS : TickResult.RUNNING)
            .action(bb -> calls.add(item.get())))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(items, treeState);
    items.items.set(0, "changed");
    TickResult second = tree.onTick(items, treeState);
    done.set(true);
    TickResult third = tree.onTick(items, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.RUNNING);
    assertThat(third).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "b");
    // once per element plus once to find the end
    assertThat(reads).hasValue(3);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void forEachResetsChildBetweenElements() {
    // given
    Items items = new Items(List.of("a", "b"));
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .forEach("item", bb -> bb.items, (item, c) -> c.once(o -> o.action(bb -> calls.add(item.get())))));

    // when
    TickResult result = tree.onTick(items, new TreeState());

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(calls).containsExactly("a", "b");
  }

  @Test
  void forEachFailsIfItemsThrows() {
    // given
    Items items = new Items(List.of("a"));
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .<String>forEach("item", bb -> {
          throw new IllegalStateException("broken");
        }, (item, c) -> c.action(bb -> calls.add("run"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(items, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.message()).isEqualTo("broken"));
    assertThat(calls).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void forEachCancelClearsMemory() {
    // given
    Items items = new Items(List.of("a", "b"));
    JabetNode<Items, ?> tree = Jabet.tree(root -> root
        .forEach("item", bb -> bb.items, (item, c) -> c.sequence(seq -> seq
            .action(bb -> calls.add(item.get()))
            .actionWithResult(bb -> TickResult.RUNNING))));
    TreeState treeState = new TreeState();
    tree.onTick(items, treeState);

    // when
    tree.cancel(treeState);

    // then
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelPropagatesThroughDecorator() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .retry(3, attempt -> attempt
            .sequence(seq -> seq
                .action(bb -> calls.add("a"))
                .actionWithResult(bb -> TickResult.RUNNING))));
    TreeState treeState = new TreeState();
    tree.onTick(null, treeState);

    // when
    tree.cancel(treeState);

    // then
    assertThat(treeState.isEmpty()).isTrue();
  }

  private static final class Counter {
    int value;
  }

  private static final class Items {
    final List<String> items;

    Items(List<String> items) {
      this.items = items;
    }
  }

  private static TickResult tick(JabetNode<Object, ?> tree) {
    return tree.onTick(null, new TreeState());
  }
}
