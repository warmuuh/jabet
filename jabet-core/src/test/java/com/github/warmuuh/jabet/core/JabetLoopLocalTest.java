package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetForEach.ForEachMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** The locals that {@code forEach} and a named {@code repeat} give their bodies. */
class JabetLoopLocalTest {

  static final class Book {
    List<String> chapters = List.of("intro", "end");
    final List<Object> log = new ArrayList<>();
  }

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final Book book = new Book();

  @Test
  void forEachElementFailsOutsideTheBody() {
    // given
    AtomicReference<Local<String>> leaked = new AtomicReference<>();
    JabetNode<Book, ?> tree = Jabet.tree(root -> root
        .sequence(s -> s
            .forEach("chapter", bb -> bb.chapters, (chapter, b) -> {
              leaked.set(chapter);
              b.action(bb -> bb.log.add(chapter.get()));
            })
            .action(bb -> bb.log.add(leaked.get().get()))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(book, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(NodeId.root().child(1));
      assertThat(failure.type()).isEqualTo(JabetException.class.getName());
      assertThat(failure.message()).contains("chapter");
    });
    assertThat(book.log).containsExactly("intro", "end");
  }

  @Test
  void forEachElementFailsInTaskWork() {
    // given
    JabetNode<Book, ?> tree = Jabet.tree(services, root -> root
        .forEach("chapter", bb -> bb.chapters, (chapter, b) -> b
            .<String, String>asyncAction(bb -> "in", in -> chapter.get(), (bb, out) -> bb.log.add(out))));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(book, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(book, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.type()).isEqualTo(JabetException.class.getName()));
    assertThat(book.log).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void forEachElementIsReadOnly() {
    // given
    JabetNode<Book, ?> tree = Jabet.tree(root -> root
        .forEach("chapter", bb -> bb.chapters, (chapter, b) -> b
            .action(bb -> chapter.set("other"))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(book, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure -> {
      assertThat(failure.nodeId()).isEqualTo(NodeId.root().child(0));
      assertThat(failure.type()).isEqualTo(JabetException.class.getName());
      assertThat(failure.message()).contains("chapter", "read-only", "root");
    });
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void nestedLoopsWithTheSameNameDontClash() {
    // given
    JabetNode<Book, ?> tree = Jabet.tree(root -> root
        .forEach("x", bb -> List.of("a", "b"), (outer, b) -> b
            .forEach("x", bb -> List.of(1, 2), (inner, ib) -> ib
                .action(bb -> bb.log.add(outer.get() + inner.get())))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(book, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(book.log).containsExactly("a1", "a2", "b1", "b2");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void forEachElementSurvivesRestoredState() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Book, ?> tree = Jabet.tree(root -> root
        .forEach("chapter", bb -> bb.chapters, (chapter, b) -> b
            .actionWithResult(bb -> {
              bb.log.add(chapter.get());
              return done.get() ? TickResult.SUCCESS : TickResult.RUNNING;
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(book, treeState);
    TreeState restored = TreeState.restore(treeState.runId(), treeState.tree(), treeState.memorySnapshot());
    book.chapters = List.of("replaced", "end");
    done.set(true);
    TickResult second = tree.onTick(book, restored);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(treeState.<NodeMemory>get(NodeId.root(), null)).isEqualTo(new ForEachMemory(0, "intro"));
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(book.log).containsExactly("intro", "intro", "end");
    assertThat(restored.isEmpty()).isTrue();
  }

  @Test
  void repeatExposesIterationIncludingAfterRunning() {
    // given
    AtomicBoolean done = new AtomicBoolean(false);
    JabetNode<Book, ?> tree = Jabet.tree(root -> root
        .repeat("round", 3, (round, b) -> b
            .actionWithResult(bb -> {
              bb.log.add(round.get());
              return round.get() == 1 && !done.get() ? TickResult.RUNNING : TickResult.SUCCESS;
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(book, treeState);
    done.set(true);
    TickResult second = tree.onTick(book, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(book.log).containsExactly(0, 1, 1, 2);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void repeatIterationIsReadOnlyAndLabelsTheNode() {
    // given
    JabetNode<Book, ?> tree = Jabet.tree(root -> root
        .repeat("round", 2, (round, b) -> b.action(bb -> round.set(5))));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(book, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.message()).contains("round", "read-only"));
    assertThat(tree.getMetadata().label()).isEqualTo("round");
  }
}
