package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetForEach.ForEachMemory;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Function;

/**
 * Runs the child once for every element of a blackboard list, one after the other. Before each
 * element, {@code bind} writes it to the blackboard (e.g. {@code bb.currentChapter = chapter}),
 * where the child reads it. Succeeds after the last element (also for an empty or {@code null}
 * list) and fails as soon as the child fails, or {@code items} / {@code bind} throw.
 *
 * <p>The list is read again before every element, so the loop ends when the index reaches its
 * current size; changing it while the loop runs affects the elements not yet started. Elements run
 * within the same tick unless the child returns RUNNING; a running element is resumed on the next
 * tick without binding it again. The child's subtree is reset between elements, so all elements
 * use the same node ids, one at a time.
 */
public final class JabetForEach<BB, T> extends JabetDecorator<BB, ForEachMemory> {

  /** {@code index} is the 0-based index of the element that is running. */
  public record ForEachMemory(int index) implements NodeMemory {}

  private final Function<BB, ? extends List<? extends T>> items;
  private final BiConsumer<BB, ? super T> bind;

  public JabetForEach(NodeId nodeId, Function<BB, ? extends List<? extends T>> items,
      BiConsumer<BB, ? super T> bind, JabetNode<BB, ?> child) {
    super(nodeId, new ForEachMemory(0), child);
    this.items = items;
    this.bind = bind;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    boolean resuming = hasMemory(treeState);
    int index = getMemory(treeState).index();
    while (true) {
      if (!resuming) {
        TickResult bound = bind(blackboard, index, treeState);
        if (bound != null) {
          resetMemory(treeState);
          return bound;
        }
        if (index > 0) {
          child.reset(treeState);
        }
      }
      resuming = false;
      TickResult result = child.onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new ForEachMemory(index));
        return TickResult.RUNNING;
      }
      if (result == TickResult.FAILURE) {
        resetMemory(treeState);
        return TickResult.FAILURE;
      }
      index++;
    }
  }

  /** Binds element {@code index}; returns the loop's result if there is none, {@code null} if bound. */
  private TickResult bind(BB blackboard, int index, TreeState treeState) {
    try {
      List<? extends T> list = items.apply(blackboard);
      if (list == null || index >= list.size()) {
        return TickResult.SUCCESS;
      }
      bind.accept(blackboard, list.get(index));
      return null;
    } catch (Exception e) {
      return fail(treeState, e);
    }
  }
}
