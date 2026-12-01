package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import java.util.concurrent.Callable;

/**
 * Runs the slow part of async nodes outside the tick. Nodes only keep the returned {@link TaskId}
 * in their memory and poll it on later ticks, so this can be backed by a local thread pool or, later,
 * by a distributed work queue.
 */
public interface TaskExecutor {

  /** Starts {@code work} for the given node and returns immediately. */
  TaskId submit(NodeId nodeId, Callable<?> work);

  /**
   * Returns the current status without blocking. Once a terminal status (anything but
   * {@link TaskStatus.Pending}) has been returned, the executor may forget the task.
   */
  TaskStatus poll(TaskId taskId);

  /** Cancels the task if it is still running (best-effort) and forgets it. */
  void cancel(TaskId taskId);
}
