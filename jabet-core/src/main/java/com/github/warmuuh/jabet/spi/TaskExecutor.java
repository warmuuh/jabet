package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

/**
 * Runs the slow part of async nodes outside the tick. Nodes only keep the returned {@link TaskId}
 * in their memory and poll it on later ticks, so this can be backed by a local thread pool or by a
 * distributed work queue.
 */
public interface TaskExecutor {

  /**
   * Starts the task and returns immediately. Local executors call {@code work} with the request's
   * input; distributed executors may instead run the task on another pod, which looks up the same
   * work function through its {@link TaskWorkResolver}. Either way the work runs within
   * {@link TaskContext#callWithin}.
   */
  TaskId submit(TaskRequest request, Function<Object, ?> work);

  /**
   * Returns the current status without blocking. Once a terminal status (anything but
   * {@link TaskStatus.Pending}) has been returned, the executor may forget the task.
   */
  TaskStatus poll(TaskId taskId);

  /** Cancels the task if it is still running (best-effort) and forgets it. */
  void cancel(TaskId taskId);

  /**
   * The given tasks that are not pending or running anymore (finished, cancelled or unknown), without
   * changing them: {@link #poll} still returns their status afterwards. The runtime uses it to find
   * parked runs whose completion notification got lost. Executors that can't tell return an empty
   * set; parked runs waiting for their tasks then only wake up through completion listeners.
   */
  default Set<TaskId> finishedTasks(Collection<TaskId> taskIds) {
    return Set.of();
  }

  /**
   * Registers a listener that is called (on any thread) after a task has finished, so that the run
   * can be ticked again. Once called, {@link #poll} returns a terminal status for the task.
   * Distributed executors notify listeners on every pod.
   */
  void addCompletionListener(TaskCompletionListener listener);

  void removeCompletionListener(TaskCompletionListener listener);

  /**
   * Cancels the open tasks of the run except {@code keep}, without notifying listeners. The runtime
   * calls it when it takes a run over: a tick that was lost before its save (crash, stalled owner)
   * may have submitted tasks that no node waits for. Executors whose tasks can't outlive the
   * submitting runtime don't need it.
   */
  default void cancelOrphanedTasks(RunId runId, Set<TaskId> keep) {
  }

  /**
   * Deletes tasks that finished at least {@code retention} ago, of any run. Only executors that keep
   * finished tasks (e.g. so that a new run owner can read results) need to implement it.
   *
   * @return the number of deleted tasks
   */
  default int deleteFinishedTasks(Duration retention) {
    return 0;
  }

  /**
   * Deletes all tasks of the given runs, which the run store has just deleted (the run retention).
   * Only executors that keep finished tasks need to implement it.
   *
   * @return the number of deleted tasks
   */
  default int deleteTasksOfRuns(Collection<RunId> runIds) {
    return 0;
  }

  /**
   * Open tasks per tree version across all pods, for the cluster metrics. Only executors with a
   * shared queue (e.g. a database table) implement it; tasks of unregistered trees are left out.
   */
  default Map<TreeRef, TaskQueueStats> queueStats() {
    return Map.of();
  }

  /**
   * Called by a runtime so that this executor can run tasks submitted elsewhere. Local executors
   * don't need it.
   */
  default void attach(TaskWorkResolver resolver) {
  }

  default void detach(TaskWorkResolver resolver) {
  }
}
