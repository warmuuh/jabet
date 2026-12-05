package com.github.warmuuh.jabet.metrics;

import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskQueueStats;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import io.micrometer.core.instrument.LongTaskTimer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/**
 * Measures the tasks of any {@link TaskExecutor}: submissions where they are submitted, and the
 * work where it runs (also tasks submitted on other pods, as the work is wrapped when a resolver is
 * attached). {@link com.github.warmuuh.jabet.JabetServices} wraps its executor with it when a
 * {@link MeterRegistry} is set; everything else is passed through.
 */
public final class MeteredTaskExecutor implements TaskExecutor {

  private final TaskExecutor delegate;
  private final MeterRegistry registry;
  /** Resolvers as attached by runtimes, to look up node kinds. */
  private final List<TaskWorkResolver> resolvers = new CopyOnWriteArrayList<>();
  private final ConcurrentMap<TaskWorkResolver, TaskWorkResolver> wrapped = new ConcurrentHashMap<>();

  public MeteredTaskExecutor(TaskExecutor delegate, MeterRegistry registry) {
    this.delegate = delegate;
    this.registry = registry;
  }

  /** The wrapped executor. */
  public TaskExecutor delegate() {
    return delegate;
  }

  @Override
  public TaskId submit(TaskRequest request, Function<Object, ?> work) {
    String kind = kindOf(request.tree(), request.nodeId());
    TaskId taskId = delegate.submit(request, meter(request.tree(), kind, work));
    registry.counter(JabetMetrics.TASKS_SUBMITTED,
        JabetMetrics.treeTags(request.tree()).and(JabetMetrics.TAG_KIND, kind)).increment();
    return taskId;
  }

  @Override
  public TaskStatus poll(TaskId taskId) {
    return delegate.poll(taskId);
  }

  @Override
  public void cancel(TaskId taskId) {
    delegate.cancel(taskId);
  }

  @Override
  public Set<TaskId> finishedTasks(Collection<TaskId> taskIds) {
    return delegate.finishedTasks(taskIds);
  }

  @Override
  public void addCompletionListener(TaskCompletionListener listener) {
    delegate.addCompletionListener(listener);
  }

  @Override
  public void removeCompletionListener(TaskCompletionListener listener) {
    delegate.removeCompletionListener(listener);
  }

  @Override
  public void cancelOrphanedTasks(RunId runId, Set<TaskId> keep) {
    delegate.cancelOrphanedTasks(runId, keep);
  }

  @Override
  public int deleteFinishedTasks(Duration retention) {
    return delegate.deleteFinishedTasks(retention);
  }

  @Override
  public int deleteTasksOfRuns(Collection<RunId> runIds) {
    return delegate.deleteTasksOfRuns(runIds);
  }

  @Override
  public Map<TreeRef, TaskQueueStats> queueStats() {
    return delegate.queueStats();
  }

  @Override
  public void attach(TaskWorkResolver resolver) {
    TaskWorkResolver metered = wrapped.computeIfAbsent(resolver, MeteredResolver::new);
    resolvers.add(resolver);
    delegate.attach(metered);
  }

  @Override
  public void detach(TaskWorkResolver resolver) {
    resolvers.remove(resolver);
    TaskWorkResolver metered = wrapped.remove(resolver);
    if (metered != null) {
      delegate.detach(metered);
    }
  }

  private String kindOf(TreeRef tree, NodeId nodeId) {
    if (tree == null) {
      return JabetMetrics.NONE;
    }
    for (TaskWorkResolver resolver : resolvers) {
      Optional<NodeMetadata> metadata = resolver.metadata(tree, nodeId);
      if (metadata.isPresent()) {
        return JabetMetrics.orNone(metadata.get().kind());
      }
    }
    return JabetMetrics.NONE;
  }

  /** Times the work and counts it as active while it runs. */
  private Function<Object, ?> meter(TreeRef tree, String kind, Function<Object, ?> work) {
    Tags tags = JabetMetrics.treeTags(tree).and(JabetMetrics.TAG_KIND, kind);
    return input -> {
      LongTaskTimer.Sample active = LongTaskTimer.builder(JabetMetrics.TASKS_ACTIVE).tags(tags)
          .register(registry).start();
      Timer.Sample sample = Timer.start(registry);
      String outcome = "success";
      String exception = JabetMetrics.NONE;
      try {
        return work.apply(input);
      } catch (RuntimeException | Error e) {
        outcome = Thread.currentThread().isInterrupted() || isInterruption(e) ? "cancelled" : "error";
        exception = Failure.unwrap(e).getClass().getName();
        throw e;
      } finally {
        active.stop();
        sample.stop(registry.timer(JabetMetrics.TASK,
            tags.and(JabetMetrics.TAG_OUTCOME, outcome, JabetMetrics.TAG_EXCEPTION, exception)));
      }
    };
  }

  private static boolean isInterruption(Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (current instanceof InterruptedException) {
        return true;
      }
      if (current.getCause() == current) {
        break;
      }
    }
    return false;
  }

  private final class MeteredResolver implements TaskWorkResolver {

    private final TaskWorkResolver resolver;

    private MeteredResolver(TaskWorkResolver resolver) {
      this.resolver = resolver;
    }

    @Override
    public Set<TreeRef> trees() {
      return resolver.trees();
    }

    @Override
    public Optional<Function<Object, ?>> resolve(TreeRef tree, NodeId nodeId) {
      return resolver.resolve(tree, nodeId).map(work -> meter(tree,
          resolver.metadata(tree, nodeId).map(metadata -> JabetMetrics.orNone(metadata.kind()))
              .orElse(JabetMetrics.NONE), work));
    }

    @Override
    public Optional<NodeMetadata> metadata(TreeRef tree, NodeId nodeId) {
      return resolver.metadata(tree, nodeId);
    }
  }
}
