package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;

/** Runs every task on its own virtual thread in this JVM. Cancelling interrupts the thread. */
public final class InMemoryTaskExecutor implements TaskExecutor, AutoCloseable {

  private static final class SharedHolder {
    private static final InMemoryTaskExecutor INSTANCE = new InMemoryTaskExecutor();
  }

  private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
  private final ConcurrentMap<TaskId, Future<?>> tasks = new ConcurrentHashMap<>();
  private final List<TaskCompletionListener> listeners = new CopyOnWriteArrayList<>();

  /** JVM-wide instance used by the default services. */
  public static InMemoryTaskExecutor shared() {
    return SharedHolder.INSTANCE;
  }

  @Override
  public TaskId submit(RunId runId, NodeId nodeId, Callable<?> work) {
    TaskId taskId = TaskId.random();
    FutureTask<Object> task = new FutureTask<>(work::call) {
      @Override
      protected void done() {
        // called after the result is set, so a woken-up run sees the terminal status
        if (!isCancelled()) {
          listeners.forEach(listener -> listener.taskFinished(runId, taskId));
        }
      }
    };
    tasks.put(taskId, task);
    executor.execute(task);
    return taskId;
  }

  @Override
  public TaskStatus poll(TaskId taskId) {
    Future<?> future = tasks.get(taskId);
    if (future == null) {
      return new TaskStatus.Unknown();
    }
    if (!future.isDone()) {
      return new TaskStatus.Pending();
    }
    tasks.remove(taskId);
    return switch (future.state()) {
      case SUCCESS -> new TaskStatus.Succeeded(future.resultNow());
      case FAILED -> new TaskStatus.Failed(String.valueOf(future.exceptionNow()));
      case CANCELLED -> new TaskStatus.Failed("cancelled");
      case RUNNING -> new TaskStatus.Pending(); // not reachable: isDone() was true
    };
  }

  @Override
  public void cancel(TaskId taskId) {
    Future<?> future = tasks.remove(taskId);
    if (future != null) {
      future.cancel(true);
    }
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
