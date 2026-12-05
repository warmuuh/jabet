package com.github.warmuuh.jabet.support;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskContext;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Test executor: tasks only run when the test calls {@link #complete(TaskId)}. Thread-safe, so it
 * can also be shared by several runtimes to simulate a distributed executor.
 */
public final class ManualTaskExecutor implements TaskExecutor {

  private final Map<TaskId, Callable<?>> pending = new LinkedHashMap<>();
  private final Map<TaskId, TaskStatus> done = new HashMap<>();
  private final Map<TaskId, NodeId> nodes = new HashMap<>();
  private final Map<TaskId, RunId> runs = new HashMap<>();
  private final Set<TaskId> cancelled = new HashSet<>();
  private final Set<TaskId> skipNotify = new HashSet<>();
  private final List<TaskCompletionListener> listeners = new ArrayList<>();
  private final List<TaskWorkResolver> resolvers = new ArrayList<>();
  private final List<Duration> taskRetentions = new ArrayList<>();
  private final List<RunId> deletedRuns = new ArrayList<>();

  @Override
  public synchronized TaskId submit(TaskRequest request, Function<Object, ?> work) {
    TaskId taskId = TaskId.random();
    pending.put(taskId, () -> TaskContext.callWithin(request, () -> work.apply(request.input())));
    nodes.put(taskId, request.nodeId());
    runs.put(taskId, request.runId());
    if (request.skipNotify()) {
      skipNotify.add(taskId);
    }
    return taskId;
  }

  @Override
  public synchronized void addCompletionListener(TaskCompletionListener listener) {
    listeners.add(listener);
  }

  @Override
  public synchronized void removeCompletionListener(TaskCompletionListener listener) {
    listeners.remove(listener);
  }

  @Override
  public synchronized TaskStatus poll(TaskId taskId) {
    if (pending.containsKey(taskId)) {
      return new TaskStatus.Pending();
    }
    TaskStatus status = done.remove(taskId);
    return status != null ? status : new TaskStatus.Unknown();
  }

  @Override
  public synchronized void cancel(TaskId taskId) {
    if (pending.remove(taskId) != null) {
      cancelled.add(taskId);
    }
  }

  @Override
  public synchronized Set<TaskId> finishedTasks(Collection<TaskId> taskIds) {
    return taskIds.stream().filter(taskId -> !pending.containsKey(taskId)).collect(Collectors.toSet());
  }

  @Override
  public synchronized void cancelOrphanedTasks(RunId runId, Set<TaskId> keep) {
    new ArrayList<>(pending.keySet()).stream()
        .filter(taskId -> runs.get(taskId).equals(runId) && !keep.contains(taskId))
        .forEach(this::cancel);
  }

  /** Records the retention; finished tasks stay pollable, the purge itself is up to backend tests. */
  @Override
  public synchronized int deleteFinishedTasks(Duration retention) {
    taskRetentions.add(retention);
    return 0;
  }

  @Override
  public synchronized int deleteTasksOfRuns(Collection<RunId> runIds) {
    deletedRuns.addAll(runIds);
    List<TaskId> tasks = runs.entrySet().stream()
        .filter(entry -> runIds.contains(entry.getValue()))
        .map(Map.Entry::getKey)
        .toList();
    tasks.forEach(taskId -> {
      pending.remove(taskId);
      done.remove(taskId);
      runs.remove(taskId);
      nodes.remove(taskId);
    });
    return tasks.size();
  }

  /** Runs the task's work now; notifies listeners unless it was submitted with {@code skipNotify}. */
  public synchronized void complete(TaskId taskId) {
    Callable<?> work = pending.remove(taskId);
    try {
      done.put(taskId, new TaskStatus.Succeeded(work.call()));
    } catch (Exception e) {
      done.put(taskId, TaskStatus.Failed.of(e));
    }
    if (skipNotify.contains(taskId)) {
      done.remove(taskId); // fire-and-forget: nobody polls it
      return;
    }
    listeners.forEach(listener -> listener.taskFinished(runs.get(taskId), taskId));
  }

  /** Runs all pending tasks in submission order. */
  public synchronized void completeAll() {
    new ArrayList<>(pending.keySet()).forEach(this::complete);
  }

  /**
   * Notifies the listeners that a pending task finished without finishing it, like a duplicate or
   * early notification; the woken run still sees it pending.
   */
  public synchronized void notifyWithoutCompleting(TaskId taskId) {
    listeners.forEach(listener -> listener.taskFinished(runs.get(taskId), taskId));
  }

  /** Forgets the task, as if the executor had restarted. */
  public synchronized void lose(TaskId taskId) {
    pending.remove(taskId);
  }

  public synchronized List<TaskId> pendingTasks() {
    return List.copyOf(pending.keySet());
  }

  public synchronized TaskId pendingTaskOf(NodeId nodeId) {
    return pending.keySet().stream()
        .filter(id -> nodes.get(id).equals(nodeId))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no pending task for " + nodeId));
  }

  @Override
  public synchronized void attach(TaskWorkResolver resolver) {
    resolvers.add(resolver);
  }

  @Override
  public synchronized void detach(TaskWorkResolver resolver) {
    resolvers.remove(resolver);
  }

  public synchronized List<TaskWorkResolver> attachedResolvers() {
    return List.copyOf(resolvers);
  }

  public synchronized Set<TaskId> cancelledTasks() {
    return Set.copyOf(cancelled);
  }

  /** Retentions passed to {@link #deleteFinishedTasks}, in call order. */
  public synchronized List<Duration> taskRetentions() {
    return List.copyOf(taskRetentions);
  }

  /** Runs passed to {@link #deleteTasksOfRuns}, in call order. */
  public synchronized List<RunId> deletedRuns() {
    return List.copyOf(deletedRuns);
  }
}
