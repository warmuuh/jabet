package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetForEach.ForEachMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;
import java.util.function.Function;

/**
 * Runs the child once for every element of a blackboard list, one after the other. The current
 * element is kept in the node's memory and exposed to the child as a read-only {@link Local}, so
 * no blackboard field is needed. Succeeds after the last element (also for an empty or
 * {@code null} list) and fails as soon as the child fails, or {@code items} throws.
 *
 * <p>The list is read again before every element, so the loop ends when the index reaches its
 * current size; changing it while the loop runs affects the elements not yet started. Elements run
 * within the same tick unless the child returns RUNNING; a running element is resumed on the next
 * tick with the stored element, without reading the list again (also after persistence and
 * takeover). The child's subtree is reset between elements, so all elements use the same node ids,
 * one at a time.
 */
public final class JabetForEach<BB, T> extends JabetDecorator<BB, ForEachMemory>
    implements LocalScope {

  /**
   * {@code index} is the 0-based index of the running element, {@code element} the element itself
   * (declared {@code Object}, so codecs keep its type).
   */
  public record ForEachMemory(int index, Object element) implements NodeMemory {}

  private final Local<T> local;
  private final Function<BB, ? extends List<? extends T>> items;

  public JabetForEach(NodeId nodeId, Local<T> local, Function<BB, ? extends List<? extends T>> items,
      JabetNode<BB, ?> child) {
    super(nodeId, new ForEachMemory(0, null), child);
    this.local = local;
    this.items = items;
  }

  public Local<T> local() {
    return local;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    boolean resuming = hasMemory(treeState);
    int index = getMemory(treeState).index();
    while (true) {
      if (!resuming) {
        TickResult done = start(blackboard, index, treeState);
        if (done != null) {
          resetMemory(treeState);
          return done;
        }
        if (index > 0) {
          child.reset(treeState);
        }
      }
      resuming = false;
      TickResult result = local.within(treeState, this, () -> child.onTick(blackboard, treeState));
      if (result == TickResult.RUNNING) {
        return TickResult.RUNNING;
      }
      if (result == TickResult.FAILURE) {
        resetMemory(treeState);
        return TickResult.FAILURE;
      }
      index++;
    }
  }

  /**
   * Stores element {@code index} in memory; returns the loop's result if there is none,
   * {@code null} if it was stored.
   */
  private TickResult start(BB blackboard, int index, TreeState treeState) {
    try {
      List<? extends T> list = items.apply(blackboard);
      if (list == null || index >= list.size()) {
        return TickResult.SUCCESS;
      }
      setMemory(treeState, new ForEachMemory(index, list.get(index)));
      return null;
    } catch (Exception e) {
      return fail(treeState, e);
    }
  }

  @Override
  public Object read(TreeState treeState) {
    return getMemory(treeState).element();
  }

  @Override
  public void write(TreeState treeState, Object value) {
    throw new JabetException("local '" + local.name() + "' of forEach " + getNodeId()
        + " is read-only");
  }
}
