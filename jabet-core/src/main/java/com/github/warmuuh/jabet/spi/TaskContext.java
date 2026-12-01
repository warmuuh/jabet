package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * The task a work function is running for, e.g. to tell an external system which run to answer to.
 * {@link TaskExecutor} implementations must run work within {@link #callWithin}.
 */
public record TaskContext(RunId runId, String treeName, NodeId nodeId) {

  private static final ScopedValue<TaskContext> CURRENT = ScopedValue.newInstance();

  /** The task of the work function running on this thread, if any. */
  public static Optional<TaskContext> current() {
    return CURRENT.isBound() ? Optional.of(CURRENT.get()) : Optional.empty();
  }

  /** Runs {@code work} with the context of {@code request} bound. */
  public static <R> R callWithin(TaskRequest request, Supplier<R> work) {
    TaskContext context = new TaskContext(request.runId(), request.treeName(), request.nodeId());
    return ScopedValue.where(CURRENT, context).call(work::get);
  }
}
