package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskContext;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.function.Function;
import java.util.stream.Collectors;

/** Runs every task on its own virtual thread in this JVM. Cancelling interrupts the thread. */
public final class InMemoryTaskExecutor implements TaskExecutor, AutoCloseable {

  private static final class SharedHolder {
    private static final InMemoryTaskExecutor INSTANCE = new InMemoryTaskExecutor();
  }

  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private record Entry(RunId runId, Future<?> future) {}

  private final ConcurrentMap<TaskId, Entry> tasks = new ConcurrentHashMap<>();
  private final List<TaskCompletionListener> listeners = new CopyOnWriteArrayList<>();

  /** JVM-wide instance used by the default services. */
  public static InMemoryTaskExecutor shared() {
    return SharedHolder.INSTANCE;
  }

  @Override
  public TaskId submit(TaskRequest request, Function<Object, ?> work) {
    TaskId taskId = TaskId.random();
    FutureTask<Object> task = new FutureTask<>(
        () -> TaskContext.callWithin(request, () -> work.apply(request.input()))) {
      @Override
      protected void done() {
        if (request.skipNotify()) {
          tasks.remove(taskId); // nobody polls it
        } else if (!isCancelled()) {
          // called after the result is set, so a woken-up run sees the terminal status
          listeners.forEach(listener -> listener.taskFinished(request.runId(), taskId));
        }
      }
    };
    tasks.put(taskId, new Entry(request.runId(), task));
    executor.execute(task);
    return taskId;
  }

  @Override
  public TaskStatus poll(TaskId taskId) {
    Entry entry = tasks.get(taskId);
    if (entry == null) {
      return new TaskStatus.Unknown();
    }
    Future<?> future = entry.future();
    if (!future.isDone()) {
      return new TaskStatus.Pending();
    }
    tasks.remove(taskId);
    return switch (future.state()) {
      case SUCCESS -> new TaskStatus.Succeeded(future.resultNow());
      case FAILED -> TaskStatus.Failed.of(future.exceptionNow());
      case CANCELLED -> TaskStatus.Failed.cancelled();
      case RUNNING -> new TaskStatus.Pending(); // not reachable: isDone() was true
    };
  }

  @Override
  public void cancel(TaskId taskId) {
    Entry entry = tasks.remove(taskId);
    if (entry != null) {
      entry.future().cancel(true);
    }
  }

  @Override
  public Set<TaskId> finishedTasks(Collection<TaskId> taskIds) {
    return taskIds.stream()
        .filter(taskId -> {
          Entry entry = tasks.get(taskId);
          return entry == null || entry.future().isDone();
        })
        .collect(Collectors.toSet());
  }

  @Override
  public void cancelOrphanedTasks(RunId runId, Set<TaskId> keep) {
    tasks.forEach((taskId, entry) -> {
      if (entry.runId().equals(runId) && !keep.contains(taskId) && !entry.future().isDone()) {
        cancel(taskId);
      }
    });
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
  public void close() {
    executor.shutdownNow();
  }
}
