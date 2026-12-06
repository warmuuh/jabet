package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.exception.JabetException;
import java.util.function.UnaryOperator;

/**
 * Handle to a value that a node keeps for its subtree, instead of a field on the blackboard:
 * {@code withLocal} (a read-write value), {@code forEach} (the current element) or a named
 * {@code repeat} (the current iteration). The value lives in the node's memory, so it is persisted
 * with the run's {@link TreeState} and dropped when the subtree finishes or is cancelled.
 *
 * <p>Only nodes inside the subtree can use it, and only on the ticking thread: the node binds the
 * handle (a {@link ScopedValue}) while it ticks its child. Everywhere else, e.g. in work that runs
 * as a task, {@link #get} / {@link #set} throw a {@link JabetException}. Each node has its own
 * handle, so locals of the same name in sibling or nested subtrees don't clash. Loop locals are
 * read-only: {@link #set} / {@link #update} on them throw a {@link JabetException}.
 *
 * <p>Values go through the run's codec like task values: keep them codec-friendly and immutable,
 * and change them with {@link #set} / {@link #update} rather than in place.
 */
public final class Local<T> {

  record Binding(TreeState treeState, LocalScope node) {}

  private final String name;
  private final ScopedValue<Binding> binding = ScopedValue.newInstance();

  public Local(String name) {
    this.name = name;
  }

  public String name() {
    return name;
  }

  /** The current value; may be null. */
  @SuppressWarnings("unchecked")
  public T get() {
    Binding current = current();
    return (T) current.node().read(current.treeState());
  }

  public void set(T value) {
    Binding current = current();
    current.node().write(current.treeState(), value);
  }

  /** Replaces the value with {@code update}'s result and returns it. */
  public T update(UnaryOperator<T> update) {
    T value = update.apply(get());
    set(value);
    return value;
  }

  /** Runs {@code tick} with this handle bound to {@code node}'s memory in {@code treeState}. */
  TickResult within(TreeState treeState, LocalScope node,
      ScopedValue.CallableOp<TickResult, RuntimeException> tick) {
    return ScopedValue.where(binding, new Binding(treeState, node)).call(tick);
  }

  private Binding current() {
    if (!binding.isBound()) {
      throw new JabetException("local '" + name + "' is only available inside the subtree of"
          + " the node that declares it while it ticks (not in tasks or on other threads)");
    }
    return binding.get();
  }

  @Override
  public String toString() {
    return "Local[" + name + "]";
  }
}
