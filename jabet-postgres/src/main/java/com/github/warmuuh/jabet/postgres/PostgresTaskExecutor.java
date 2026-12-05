package com.github.warmuuh.jabet.postgres;

import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import com.github.warmuuh.jabet.spi.TaskContext;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskQueueStats;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import javax.sql.DataSource;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;

/**
 * Distributed {@link TaskExecutor} on the {@code jabet_task} table. Tasks are queued as data and
 * executed by worker threads on any pod that runs this executor with a runtime attached. Trees using
 * this executor must be registered in a runtime: workers only claim tasks of trees their runtime
 * knows (same name and {@link com.github.warmuuh.jabet.JabetTrees#fingerprint fingerprint}), so pods
 * with different trees, or different structures of a tree (e.g. during a rolling deployment), can
 * share the table.
 * <ul>
 *   <li>Workers claim tasks with {@code FOR UPDATE SKIP LOCKED} and keep their claim alive with
 *       heartbeats. If a worker's pod dies, the claim expires and another worker runs the task again
 *       (at-least-once; work must be idempotent). After {@link Builder#maxAttempts maxAttempts}
 *       expired claims the task is given up and fails, so that work which kills its worker (a
 *       poison task) doesn't go from pod to pod forever.</li>
 *   <li>{@code LISTEN/NOTIFY} wakes workers on new tasks, notifies completion listeners on every pod
 *       and interrupts cancelled tasks. Workers also poll periodically in case a notification was
 *       missed.</li>
 *   <li>Rows are kept after completion, so a new owner of a run can still read results, until
 *       {@link #deleteTasksOfRuns} (the runtime's run retention) or {@link #deleteFinishedTasks}
 *       (its task retention) removes them.</li>
 * </ul>
 *
 * <p>With a {@link Builder#meterRegistry meter registry} it reports busy workers and capacity,
 * re-claimed tasks and tasks given up (see {@link JabetMetrics}). Task durations and counts come
 * from the services' {@link com.github.warmuuh.jabet.metrics.MeteredTaskExecutor}.
 */
public final class PostgresTaskExecutor implements TaskExecutor, AutoCloseable {

  private static final String CHANNEL_NEW = "jabet_task_new";
  private static final String CHANNEL_DONE = "jabet_task_done";
  private static final String CHANNEL_CANCEL = "jabet_task_cancel";

  private final DataSource dataSource;
  private final Jdbc jdbc;
  private final JabetCodec codec;
  private final String workerName;
  private final int concurrency;
  private final Duration claimDuration;
  private final Duration pollInterval;
  private final int maxAttempts;
  private final MeterRegistry meterRegistry;

  private final List<TaskCompletionListener> listeners = new CopyOnWriteArrayList<>();
  private final List<TaskWorkResolver> resolvers = new CopyOnWriteArrayList<>();
  private final ConcurrentMap<TaskId, Thread> runningHere = new ConcurrentHashMap<>();
  private final Semaphore newTasks = new Semaphore(0);
  private final List<Thread> threads = new ArrayList<>();
  private volatile boolean closed;

  private PostgresTaskExecutor(Builder builder) {
    this.dataSource = builder.dataSource;
    this.jdbc = new Jdbc(builder.dataSource);
    this.codec = builder.codec;
    this.workerName = builder.workerName;
    this.concurrency = builder.concurrency;
    this.claimDuration = builder.claimDuration;
    this.pollInterval = builder.pollInterval;
    this.maxAttempts = builder.maxAttempts;
    this.meterRegistry = builder.meterRegistry;
    Tags worker = Tags.of("worker", workerName);
    Gauge.builder(JabetMetrics.WORKERS_BUSY, runningHere, Map::size).tags(worker)
        .description("Tasks running on this pod's workers").register(meterRegistry);
    Gauge.builder(JabetMetrics.WORKERS_CAPACITY, () -> concurrency).tags(worker)
        .description("Number of workers on this pod").register(meterRegistry);
    threads.add(Thread.ofVirtual().name("jabet-pg-listener-" + workerName).start(this::listen));
    threads.add(Thread.ofVirtual().name("jabet-pg-heartbeat-" + workerName).start(this::heartbeat));
    for (int i = 0; i < concurrency; i++) {
      threads.add(Thread.ofVirtual().name("jabet-pg-worker-" + workerName + "-" + i).start(this::work));
    }
  }

  public static Builder builder(DataSource dataSource, JabetCodec codec) {
    return new Builder(dataSource, codec);
  }

  @Override
  public TaskId submit(TaskRequest request, Function<Object, ?> work) {
    TaskId taskId = TaskId.random();
    jdbc.inTransaction(connection -> {
      Jdbc.update(connection, """
          insert into jabet_task (task_id, run_id, tree_name, tree_version, tree_fingerprint, node_id, input,
                                  skip_notify, status)
          values (?, ?, ?, ?, ?, ?, ?, ?, 'PENDING')""",
          taskId.id(), request.runId().id(), request.treeName(),
          request.tree() == null ? null : request.tree().version(),
          request.tree() == null ? null : request.tree().fingerprint(), request.nodeId().id(),
          codec.encodeValue(request.input()), request.skipNotify());
      notify(connection, CHANNEL_NEW, taskId.id());
      return null;
    });
    return taskId;
  }

  @Override
  public TaskStatus poll(TaskId taskId) {
    return jdbc.queryOne(
        "select status, result, error, error_kind, error_type from jabet_task where task_id = ?",
        row -> switch (row.getString("status")) {
          case "PENDING", "RUNNING" -> new TaskStatus.Pending();
          case "SUCCEEDED" -> new TaskStatus.Succeeded(codec.decodeValue(row.getString("result")));
          case "FAILED" -> new TaskStatus.Failed(failureKind(row.getString("error_kind")),
              row.getString("error_type"), row.getString("error"));
          default -> TaskStatus.Failed.cancelled();
        }, taskId.id()).orElseGet(TaskStatus.Unknown::new);
  }

  private static FailureKind failureKind(String stored) {
    return stored == null ? FailureKind.ERROR : FailureKind.valueOf(stored);
  }

  @Override
  public void cancel(TaskId taskId) {
    jdbc.inTransaction(connection -> {
      int cancelled = Jdbc.update(connection, """
          update jabet_task set status = 'CANCELLED', finished_at = now()
           where task_id = ? and status in ('PENDING', 'RUNNING')""", taskId.id());
      if (cancelled > 0) {
        notify(connection, CHANNEL_CANCEL, taskId.id());
      }
      return null;
    });
  }

  /** The given tasks whose row is not pending or running, or gone. */
  @Override
  public Set<TaskId> finishedTasks(Collection<TaskId> taskIds) {
    Set<TaskId> open = new HashSet<>(jdbc.inTransaction(connection -> Jdbc.query(connection, """
        select task_id from jabet_task
         where task_id = any(?) and status in ('PENDING', 'RUNNING')""",
        row -> new TaskId(row.getString("task_id")),
        connection.createArrayOf("text", taskIds.stream().map(TaskId::id).toArray()))));
    Set<TaskId> finished = new HashSet<>(taskIds);
    finished.removeAll(open);
    return finished;
  }

  @Override
  public void cancelOrphanedTasks(RunId runId, Set<TaskId> keep) {
    jdbc.inTransaction(connection -> {
      List<String> cancelled = Jdbc.query(connection, """
          update jabet_task set status = 'CANCELLED', finished_at = now()
           where run_id = ? and status in ('PENDING', 'RUNNING') and not (task_id = any(?))
          returning task_id""",
          row -> row.getString("task_id"), runId.id(),
          connection.createArrayOf("text", keep.stream().map(TaskId::id).toArray()));
      for (String taskId : cancelled) {
        notify(connection, CHANNEL_CANCEL, taskId);
      }
      return null;
    });
  }

  /** Deletes finished (succeeded, failed or cancelled) tasks, measured with database time. */
  @Override
  public int deleteFinishedTasks(Duration retention) {
    return jdbc.update("""
        delete from jabet_task
         where status in ('SUCCEEDED', 'FAILED', 'CANCELLED')
           and finished_at <= now() - (? * interval '1 millisecond')""", retention.toMillis());
  }

  /** Deletes all tasks of the runs, finished or not (a deleted run can't wait for a task anymore). */
  @Override
  public int deleteTasksOfRuns(Collection<RunId> runIds) {
    if (runIds.isEmpty()) {
      return 0;
    }
    return jdbc.inTransaction(connection -> Jdbc.update(connection,
        "delete from jabet_task where run_id = any(?)",
        connection.createArrayOf("text", runIds.stream().map(RunId::id).toArray())));
  }

  /** Open tasks per tree version, measured with database time; tasks of unregistered trees are left out. */
  @Override
  public Map<TreeRef, TaskQueueStats> queueStats() {
    Map<TreeRef, TaskQueueStats> stats = new HashMap<>();
    jdbc.query("""
        select tree_name, tree_version, tree_fingerprint,
               count(*) filter (where status = 'PENDING') as pending,
               count(*) filter (where status = 'RUNNING') as running,
               coalesce(extract(epoch from now() - min(created_at) filter (where status = 'PENDING')), 0)
                 * 1000 as oldest_pending_ms
          from jabet_task
         where status in ('PENDING', 'RUNNING') and tree_name is not null
         group by tree_name, tree_version, tree_fingerprint""",
        row -> stats.put(TreeRefs.read(row), new TaskQueueStats(row.getLong("pending"),
            row.getLong("running"), Duration.ofMillis(Math.max(0, row.getLong("oldest_pending_ms"))))));
    return stats;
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
  public void attach(TaskWorkResolver resolver) {
    resolvers.add(resolver);
    newTasks.release(concurrency); // tasks may have been waiting for a resolver
  }

  @Override
  public void detach(TaskWorkResolver resolver) {
    resolvers.remove(resolver);
  }

  /** Stops workers, listener and heartbeat. Tasks running here are interrupted; their claims expire. */
  @Override
  public void close() {
    closed = true;
    threads.forEach(Thread::interrupt);
    runningHere.values().forEach(Thread::interrupt);
  }

  // --- workers

  private record ClaimedTask(TaskId taskId, RunId runId, TreeRef tree, NodeId nodeId, String input,
                             int attempts, boolean skipNotify) {}

  private void work() {
    while (!closed) {
      try {
        Set<TreeRef> trees = knownTrees();
        Optional<ClaimedTask> task = trees.isEmpty() ? Optional.empty() : claim(trees);
        if (task.isPresent()) {
          if (task.get().attempts() > 1) { // the claim of an earlier attempt expired
            meterRegistry.counter(JabetMetrics.TASKS_RECLAIMED, JabetMetrics.treeTags(task.get().tree())).increment();
          }
          execute(task.get());
        } else {
          newTasks.tryAcquire(pollInterval.toMillis(), TimeUnit.MILLISECONDS);
        }
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        sleepQuietly(pollInterval); // database unavailable: retry later
      }
    }
  }

  private Set<TreeRef> knownTrees() {
    Set<TreeRef> trees = new HashSet<>();
    resolvers.forEach(resolver -> trees.addAll(resolver.trees()));
    return trees;
  }

  private Optional<ClaimedTask> claim(Set<TreeRef> trees) {
    return jdbc.inTransaction(connection -> {
      giveUpExhaustedTasks(connection, trees);
      return Jdbc.query(connection, """
          update jabet_task
             set status = 'RUNNING', worker = ?, attempts = attempts + 1,
                 claimed_until = now() + (? * interval '1 millisecond')
           where task_id = (select task_id from jabet_task
                             where """ + TreeRefs.MATCH + """
                               and (status = 'PENDING'
                                    or (status = 'RUNNING' and claimed_until < now() and attempts < ?))
                             order by created_at
                             for update skip locked
                             limit 1)
          returning task_id, run_id, tree_name, tree_version, tree_fingerprint, node_id, input, attempts,
                    skip_notify""",
          row -> new ClaimedTask(new TaskId(row.getString("task_id")), new RunId(row.getString("run_id")),
              TreeRefs.read(row), new NodeId(row.getString("node_id")), row.getString("input"),
              row.getInt("attempts"), row.getBoolean("skip_notify")),
          workerName, claimDuration.toMillis(), TreeRefs.names(connection, trees),
          TreeRefs.versions(connection, trees), TreeRefs.fingerprints(connection, trees), maxAttempts)
          .stream().findFirst();
    });
  }

  /**
   * Fails tasks whose claim expired after their last allowed attempt, and wakes their runs. The
   * worker that held the claim can't overwrite this anymore ({@link #finish} needs {@code RUNNING}).
   */
  private void giveUpExhaustedTasks(Connection connection, Set<TreeRef> trees) throws SQLException {
    List<String> givenUp = Jdbc.query(connection, """
        update jabet_task
           set status = 'FAILED', error_kind = 'ERROR', finished_at = now(),
               error = 'gave up after ' || attempts || ' attempts: the worker died or stopped its heartbeat every time'
         where task_id in (select task_id from jabet_task
                            where """ + TreeRefs.MATCH + """
                              and status = 'RUNNING' and claimed_until < now() and attempts >= ?
                            for update skip locked)
        returning run_id, task_id, tree_name, tree_version, tree_fingerprint, skip_notify""",
        row -> {
          meterRegistry.counter(JabetMetrics.TASKS_GIVEN_UP, JabetMetrics.treeTags(TreeRefs.read(row))).increment();
          return row.getBoolean("skip_notify") ? null : row.getString("run_id") + " " + row.getString("task_id");
        },
        TreeRefs.names(connection, trees), TreeRefs.versions(connection, trees),
        TreeRefs.fingerprints(connection, trees), maxAttempts);
    for (String payload : givenUp) {
      if (payload != null) { // fire-and-forget tasks don't wake their run
        notify(connection, CHANNEL_DONE, payload);
      }
    }
  }

  private void execute(ClaimedTask task) {
    Optional<Function<Object, ?>> work = resolve(task);
    if (work.isEmpty()) {
      finish(task, null, new TaskStatus.Failed(
          "no work function for " + task.tree() + " " + task.nodeId()));
      return;
    }
    runningHere.put(task.taskId(), Thread.currentThread());
    String result = null;
    TaskStatus.Failed failed = null;
    try {
      Object input = codec.decodeValue(task.input());
      TaskRequest request = new TaskRequest(task.runId(), task.tree(), task.nodeId(), input,
          task.skipNotify());
      result = codec.encodeValue(TaskContext.callWithin(request, () -> work.get().apply(input)));
    } catch (RuntimeException e) {
      failed = TaskStatus.Failed.of(e);
    } finally {
      runningHere.remove(task.taskId());
      Thread.interrupted(); // clear a cancellation interrupt before talking to the database
    }
    finish(task, result, failed);
  }

  private Optional<Function<Object, ?>> resolve(ClaimedTask task) {
    for (TaskWorkResolver resolver : resolvers) {
      Optional<Function<Object, ?>> work = resolver.resolve(task.tree(), task.nodeId());
      if (work.isPresent()) {
        return work;
      }
    }
    return Optional.empty();
  }

  /**
   * Stores the outcome unless the task was cancelled or reclaimed meanwhile, then notifies all pods
   * (except for fire-and-forget tasks).
   */
  private void finish(ClaimedTask task, String result, TaskStatus.Failed failed) {
    jdbc.inTransaction(connection -> {
      int updated = Jdbc.update(connection, """
          update jabet_task
             set status = ?, result = ?, error = ?, error_kind = ?, error_type = ?, finished_at = now()
           where task_id = ? and worker = ? and status = 'RUNNING'""",
          failed == null ? "SUCCEEDED" : "FAILED", result,
          failed == null ? null : failed.message(),
          failed == null ? null : failed.kind().name(),
          failed == null ? null : failed.type(),
          task.taskId().id(), workerName);
      if (updated > 0 && !task.skipNotify()) {
        notify(connection, CHANNEL_DONE, task.runId().id() + " " + task.taskId().id());
      }
      return null;
    });
  }

  private void heartbeat() {
    while (!closed) {
      try {
        Thread.sleep(claimDuration.dividedBy(3));
        if (!runningHere.isEmpty()) {
          String[] taskIds = runningHere.keySet().stream().map(TaskId::id).toArray(String[]::new);
          jdbc.inTransaction(connection -> Jdbc.update(connection, """
              update jabet_task set claimed_until = now() + (? * interval '1 millisecond')
               where task_id = any(?) and worker = ? and status = 'RUNNING'""",
              claimDuration.toMillis(), connection.createArrayOf("text", taskIds), workerName));
        }
      } catch (InterruptedException e) {
        return;
      } catch (RuntimeException e) {
        // database unavailable: try again with the next beat
      }
    }
  }

  // --- notifications

  private void listen() {
    while (!closed) {
      try (Connection connection = dataSource.getConnection();
           Statement statement = connection.createStatement()) {
        statement.execute("listen " + CHANNEL_NEW + "; listen " + CHANNEL_DONE + "; listen " + CHANNEL_CANCEL);
        PGConnection pgConnection = connection.unwrap(PGConnection.class);
        newTasks.release(concurrency); // catch up on anything missed while not listening
        while (!closed) {
          PGNotification[] notifications = pgConnection.getNotifications((int) pollInterval.toMillis());
          if (notifications != null) {
            for (PGNotification notification : notifications) {
              dispatch(notification);
            }
          }
        }
      } catch (SQLException e) {
        if (!closed) {
          sleepQuietly(pollInterval); // reconnect
        }
      }
    }
  }

  private void dispatch(PGNotification notification) {
    switch (notification.getName()) {
      case CHANNEL_NEW -> newTasks.release();
      case CHANNEL_DONE -> {
        String[] parts = notification.getParameter().split(" ", 2);
        RunId runId = new RunId(parts[0]);
        TaskId taskId = new TaskId(parts[1]);
        listeners.forEach(listener -> listener.taskFinished(runId, taskId));
      }
      case CHANNEL_CANCEL -> {
        Thread thread = runningHere.get(new TaskId(notification.getParameter()));
        if (thread != null) {
          thread.interrupt();
        }
      }
      default -> { }
    }
  }

  private static void notify(Connection connection, String channel, String payload) throws SQLException {
    Jdbc.query(connection, "select pg_notify(?, ?)", row -> null, channel, payload);
  }

  private static void sleepQuietly(Duration duration) {
    try {
      Thread.sleep(duration);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  public static final class Builder {

    private final DataSource dataSource;
    private final JabetCodec codec;
    private String workerName = "jabet-" + UUID.randomUUID();
    private int concurrency = 4;
    private Duration claimDuration = Duration.ofSeconds(30);
    private Duration pollInterval = Duration.ofSeconds(1);
    private int maxAttempts = 5;
    private MeterRegistry meterRegistry = JabetMetrics.none();

    private Builder(DataSource dataSource, JabetCodec codec) {
      this.dataSource = dataSource;
      this.codec = codec;
    }

    /** Identifies this pod's workers in the task table, e.g. the pod name. */
    public Builder workerName(String workerName) {
      this.workerName = workerName;
      return this;
    }

    /** Number of tasks this pod runs at the same time (default 4). */
    public Builder concurrency(int concurrency) {
      this.concurrency = concurrency;
      return this;
    }

    /** How long a claim lasts without heartbeat before another worker may take the task (default 30s). */
    public Builder claimDuration(Duration claimDuration) {
      this.claimDuration = claimDuration;
      return this;
    }

    /**
     * How often a task is claimed at most (default 5). A claim that expires without a result (the
     * worker's pod died, or its heartbeat stopped) counts as an attempt; after the last one the
     * task fails with kind {@code ERROR}, so the waiting node fails instead of waiting forever.
     */
    public Builder maxAttempts(int maxAttempts) {
      if (maxAttempts < 1) {
        throw new IllegalArgumentException("maxAttempts must be at least 1, was " + maxAttempts);
      }
      this.maxAttempts = maxAttempts;
      return this;
    }

    /** Reports the executor's own meters there (default: none); usually the services' registry. */
    public Builder meterRegistry(MeterRegistry meterRegistry) {
      this.meterRegistry = meterRegistry;
      return this;
    }

    /** Fallback polling interval of workers and listener (default 1s). */
    public Builder pollInterval(Duration pollInterval) {
      this.pollInterval = pollInterval;
      return this;
    }

    /** Builds the executor and starts its workers. Close it on shutdown. */
    public PostgresTaskExecutor build() {
      return new PostgresTaskExecutor(this);
    }
  }
}
