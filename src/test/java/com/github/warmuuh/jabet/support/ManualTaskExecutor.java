package com.github.warmuuh.jabet.support;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/** Test executor: tasks only run when the test calls {@link #complete(TaskId)}. */
public final class ManualTaskExecutor implements TaskExecutor {

  private final Map<TaskId, Callable<?>> pending = new LinkedHashMap<>();
  private final Map<TaskId, TaskStatus> done = new HashMap<>();
  private final Map<TaskId, NodeId> nodes = new HashMap<>();
  private final Map<TaskId, RunId> runs = new HashMap<>();
  private final Set<TaskId> cancelled = new HashSet<>();
  private final List<TaskCompletionListener> listeners = new ArrayList<>();

  @Override
  public TaskId submit(RunId runId, NodeId nodeId, Callable<?> work) {
    TaskId taskId = TaskId.random();
    pending.put(taskId, work);
    nodes.put(taskId, nodeId);
    runs.put(taskId, runId);
    return taskId;
  }

  @Override
  public void addCompletionListener(TaskCompletionListener listener) {
    listeners.add(listener);
  }

  @Override
  public void removeCompletionListener(TaskCompletionListener listener) {
    listeners.remove(listener);
  }

  @Override
  public TaskStatus poll(TaskId taskId) {
    if (pending.containsKey(taskId)) {
      return new TaskStatus.Pending();
    }
    TaskStatus status = done.remove(taskId);
    return status != null ? status : new TaskStatus.Unknown();
  }

  @Override
  public void cancel(TaskId taskId) {
    if (pending.remove(taskId) != null) {
      cancelled.add(taskId);
    }
  }

  /** Runs the task's work now. */
  public void complete(TaskId taskId) {
    Callable<?> work = pending.remove(taskId);
    try {
      done.put(taskId, new TaskStatus.Succeeded(work.call()));
    } catch (Exception e) {
      done.put(taskId, new TaskStatus.Failed(e.toString()));
    }
    listeners.forEach(listener -> listener.taskFinished(runs.get(taskId), taskId));
  }

  /** Runs all pending tasks in submission order. */
  public void completeAll() {
    new ArrayList<>(pending.keySet()).forEach(this::complete);
  }

  /** Forgets the task, as if the executor had restarted. */
  public void lose(TaskId taskId) {
    pending.remove(taskId);
  }

  public List<TaskId> pendingTasks() {
    return List.copyOf(pending.keySet());
  }

  public TaskId pendingTaskOf(NodeId nodeId) {
    return pending.keySet().stream()
        .filter(id -> nodes.get(id).equals(nodeId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no pending task for " + nodeId));
  }

  public Set<TaskId> cancelledTasks() {
    return Set.copyOf(cancelled);
  }
}
