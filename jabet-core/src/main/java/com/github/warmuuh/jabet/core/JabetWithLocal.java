package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetWithLocal.LocalMemory;
import java.util.function.Supplier;

/**
 * Gives its subtree a {@link Local} value. On the first tick it stores {@code initial}'s value in
 * its memory, then ticks the child with the handle bound, so leaves inside can read and write it.
 * The value survives {@code RUNNING} ticks, persistence and takeover; it is dropped when the child
 * finishes, when the node is cancelled or reset. A reactive parent that re-ticks a finished
 * subtree therefore starts with a fresh value.
 */
public final class JabetWithLocal<BB, T> extends JabetDecorator<BB, LocalMemory>
    implements LocalScope {

  /** {@code value} is declared {@code Object}, so codecs keep its type. */
  public record LocalMemory(Object value) implements NodeMemory {}

  private final Local<T> local;
  private final Supplier<? extends T> initial;

  public JabetWithLocal(NodeId nodeId, Local<T> local, Supplier<? extends T> initial,
      JabetNode<BB, ?> child) {
    super(nodeId, new LocalMemory(null), child);
    this.local = local;
    this.initial = initial;
  }

  public Local<T> local() {
    return local;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    if (!hasMemory(treeState)) {
      try {
        setMemory(treeState, new LocalMemory(initial.get()));
      } catch (Exception e) {
        return fail(treeState, e);
      }
    }
    TickResult result = local.within(treeState, this, () -> child.onTick(blackboard, treeState));
    if (result != TickResult.RUNNING) {
      resetMemory(treeState);
    }
    return result;
  }

  @Override
  public Object read(TreeState treeState) {
    return getMemory(treeState).value();
  }

  @Override
  public void write(TreeState treeState, Object value) {
    setMemory(treeState, new LocalMemory(value));
  }
}
