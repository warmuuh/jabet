package com.github.warmuuh.jabet.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskQueueStats;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import com.github.warmuuh.jabet.support.AbstractTaskExecutorTest;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PostgresTaskExecutorTest extends AbstractTaskExecutorTest {

  private static final NodeId NODE = new NodeId("root/1");
  private static final String FINGERPRINT = "0123456789abcdef";

  private final DataSource dataSource = PostgresTestDatabase.dataSource();
  private final JabetCodec codec = new JacksonCodec();
  private final List<PostgresTaskExecutor> executors = new ArrayList<>();
  private final RunId runId = RunId.random();
  private final CountDownLatch started = new CountDownLatch(1);
  private final CountDownLatch interrupted = new CountDownLatch(1);
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

  @Override
  protected TaskExecutor createExecutor() {
    return PostgresTaskExecutor.builder(dataSource, codec)
        .workerName("contract-" + RunId.random())
        .claimDuration(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(200))
        .build();
  }

  @AfterEach
  void close() {
    executors.forEach(PostgresTaskExecutor::close);
  }

  @Test
  void deletesFinishedTasksAfterRetention() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", input -> input + " done");
    CompletableFuture<TaskId> finished = new CompletableFuture<>();
    executor.addCompletionListener((run, task) -> {
      if (run.equals(runId)) {
        finished.complete(task);
      }
    });
    TaskId done = executor.submit(request("query"), input -> null);
    finished.get(10, TimeUnit.SECONDS);
    TaskId pending = pod("pod-b", null).submit(new TaskRequest(runId, new TreeRef("other-tree", 1, FINGERPRINT), NODE, "x"), input -> null);

    // when
    executor.deleteFinishedTasks(Duration.ofHours(1));
    TaskStatus withinRetention = executor.poll(done);
    executor.deleteFinishedTasks(Duration.ZERO);

    // then
    assertThat(withinRetention).isEqualTo(new TaskStatus.Succeeded("query done"));
    assertThat(executor.poll(done)).isEqualTo(new TaskStatus.Unknown());
    assertThat(executor.poll(pending)).isEqualTo(new TaskStatus.Pending());
  }

  @Test
  void deletesAllTasksOfDeletedRuns() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", null);
    RunId otherRun = RunId.random();
    TaskId first = executor.submit(request("first"), input -> null);
    TaskId second = executor.submit(request("second"), input -> null);
    TaskId other = executor.submit(new TaskRequest(otherRun, new TreeRef("other-tree", 1, FINGERPRINT), NODE, "x"),
        input -> null);

    // when
    int deleted = executor.deleteTasksOfRuns(List.of(runId));

    // then
    assertThat(deleted).isEqualTo(2);
    assertThat(executor.poll(first)).isEqualTo(new TaskStatus.Unknown());
    assertThat(executor.poll(second)).isEqualTo(new TaskStatus.Unknown());
    assertThat(executor.poll(other)).isEqualTo(new TaskStatus.Pending());
  }

  @Test
  void runsTaskSubmittedOnAnotherPod() throws Exception {
    // given: pod A only submits (no runtime attached), pod B has the work function
    PostgresTaskExecutor podA = pod("pod-a", null);
    pod("pod-b", input -> input + " done");
    CompletableFuture<TaskId> finishedSeenByA = new CompletableFuture<>();
    podA.addCompletionListener((run, task) -> finishedSeenByA.complete(task));

    // when
    TaskId taskId = podA.submit(request("query"), input -> "would run locally");

    // then
    assertThat(finishedSeenByA.get(10, TimeUnit.SECONDS)).isEqualTo(taskId);
    assertThat(podA.poll(taskId)).isEqualTo(new TaskStatus.Succeeded("query done"));
  }

  @Test
  void leavesTasksOfAnotherStructureOfTheTreeToOtherWorkers() throws Exception {
    // given: a task of the same tree name but another fingerprint, queued before a matching one
    PostgresTaskExecutor submitter = pod("pod-a", null);
    TaskId otherStructure = submitter.submit(
        new TaskRequest(runId, new TreeRef(tree().name(), 1, "fedcba9876543210"), NODE, "old"), input -> null);
    TaskId matching = submitter.submit(request("query"), input -> null);

    // when
    PostgresTaskExecutor worker = pod("pod-b", input -> input + " done");
    TaskStatus status = awaitTerminal(worker, matching);

    // then: tasks are claimed oldest first, so the other one was skipped
    assertThat(status).isEqualTo(new TaskStatus.Succeeded("query done"));
    assertThat(worker.poll(otherStructure)).isEqualTo(new TaskStatus.Pending());
  }

  @Test
  void staysPendingWithoutWorkerThatKnowsTheWork() {
    // given
    PostgresTaskExecutor executor = pod("pod-a", null);

    // when
    TaskId taskId = executor.submit(request("query"), input -> null);

    // then
    assertThat(executor.poll(taskId)).isEqualTo(new TaskStatus.Pending());
  }

  @Test
  void reportsCancelledTaskAsFailed() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", this::blockUntilInterrupted);
    TaskId taskId = executor.submit(request("query"), input -> null);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

    // when
    executor.cancel(taskId);

    // then
    assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(executor.poll(taskId)).isEqualTo(TaskStatus.Failed.cancelled());
  }

  @Test
  void takesOverTaskOfDeadWorker() throws Exception {
    // given: a task claimed by a worker whose claim expired
    TaskId taskId = TaskId.random();
    new Jdbc(dataSource).update("""
        insert into jabet_task (task_id, run_id, tree_name, tree_version, tree_fingerprint, node_id, input, status, worker,
                                claimed_until, attempts)
        values (?, ?, ?, 1, ?, ?, ?, 'RUNNING', 'dead-pod', now() - interval '1 second', 1)""",
        taskId.id(), runId.id(), tree().name(), FINGERPRINT, NODE.id(), codec.encodeValue("query"));

    // when
    PostgresTaskExecutor executor = pod("pod-b", input -> input + " done");
    TaskStatus status = awaitTerminal(executor, taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded("query done"));
    assertThat(new Jdbc(dataSource).queryOne("select attempts, worker from jabet_task where task_id = ?",
        row -> row.getInt("attempts") + " " + row.getString("worker"), taskId.id()))
        .contains("2 pod-b-" + runId);
    assertThat(registry.get(JabetMetrics.TASKS_RECLAIMED).tags(JabetMetrics.treeTags(tree())).counter().count())
        .isEqualTo(1);
  }

  @Test
  void givesUpTaskWhoseClaimExpiredTooOften() throws Exception {
    // given: a task whose worker died on its last allowed attempt
    TaskId taskId = TaskId.random();
    new Jdbc(dataSource).update("""
        insert into jabet_task (task_id, run_id, tree_name, tree_version, tree_fingerprint, node_id, input, status, worker,
                                claimed_until, attempts)
        values (?, ?, ?, 1, ?, ?, ?, 'RUNNING', 'dead-pod', now() - interval '1 second', 3)""",
        taskId.id(), runId.id(), tree().name(), FINGERPRINT, NODE.id(), codec.encodeValue("query"));
    AtomicBoolean ran = new AtomicBoolean();
    CountDownLatch notified = new CountDownLatch(1);
    PostgresTaskExecutor observer = listeningObserver(taskId, notified);

    // when
    PostgresTaskExecutor executor = PostgresTaskExecutor.builder(dataSource, codec)
        .workerName("pod-b-" + runId)
        .pollInterval(Duration.ofMillis(200))
        .maxAttempts(3)
        .meterRegistry(registry)
        .build();
    executors.add(executor);
    executor.attach(new TestResolver(input -> {
      ran.set(true);
      return "never";
    }));
    TaskStatus status = awaitTerminal(executor, taskId);

    // then
    assertThat(status).isInstanceOfSatisfying(TaskStatus.Failed.class, failed -> {
      assertThat(failed.kind()).isEqualTo(FailureKind.ERROR);
      assertThat(failed.message()).contains("gave up after 3 attempts");
    });
    assertThat(notified.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(ran).isFalse();
    assertThat(registry.get(JabetMetrics.TASKS_GIVEN_UP).tags(JabetMetrics.treeTags(tree())).counter().count())
        .isEqualTo(1);
  }

  @Test
  void reportsOpenTasksPerTree() throws Exception {
    // given: no worker knows the tree
    PostgresTaskExecutor executor = pod("pod-a", null);
    executor.submit(request("first"), input -> null);
    executor.submit(request("second"), input -> null);
    Thread.sleep(20); // so that the oldest task has an age

    // when
    TaskQueueStats stats = executor.queueStats().get(tree());

    // then
    assertThat(stats.pending()).isEqualTo(2);
    assertThat(stats.running()).isZero();
    assertThat(stats.oldestPending()).isPositive();
  }

  @Test
  void reportsBusyWorkers() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", this::blockUntilInterrupted);

    // when
    executor.submit(request("query"), input -> null);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

    // then
    assertThat(registry.get(JabetMetrics.WORKERS_BUSY).tag("worker", "pod-a-" + runId).gauge().value())
        .isEqualTo(1);
    assertThat(registry.get(JabetMetrics.WORKERS_CAPACITY).tag("worker", "pod-a-" + runId).gauge().value())
        .isEqualTo(4);
  }

  /** An executor without workers whose listener is known to be active, counting down on {@code taskId}. */
  private PostgresTaskExecutor listeningObserver(TaskId taskId, CountDownLatch finished)
      throws InterruptedException {
    PostgresTaskExecutor observer = pod("observer", null);
    CountDownLatch listening = new CountDownLatch(1);
    TaskId ping = TaskId.random();
    observer.addCompletionListener((run, task) -> {
      if (task.equals(ping)) {
        listening.countDown();
      } else if (task.equals(taskId)) {
        finished.countDown();
      }
    });
    Instant deadline = Instant.now().plusSeconds(10);
    while (!listening.await(50, TimeUnit.MILLISECONDS)) {
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError("observer is not listening");
      }
      new Jdbc(dataSource).queryOne("select pg_notify('jabet_task_done', ?)", row -> true,
          runId.id() + " " + ping.id());
    }
    return observer;
  }

  private PostgresTaskExecutor pod(String name, Function<Object, ?> work) {
    PostgresTaskExecutor executor = PostgresTaskExecutor.builder(dataSource, codec)
        .workerName(name + "-" + runId)
        .claimDuration(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(200))
        .meterRegistry(registry)
        .build();
    if (work != null) {
      executor.attach(new TestResolver(work));
    }
    executors.add(executor);
    return executor;
  }

  /** Knows only this test's tree, so workers don't pick up rows left by other tests. */
  private final class TestResolver implements TaskWorkResolver {
    private final Function<Object, ?> work;

    private TestResolver(Function<Object, ?> work) {
      this.work = work;
    }

    @Override
    public Set<TreeRef> trees() {
      return Set.of(tree());
    }

    @Override
    public Optional<Function<Object, ?>> resolve(TreeRef tree, NodeId nodeId) {
      return tree.equals(tree()) ? Optional.of(work) : Optional.empty();
    }
  }

  private TreeRef tree() {
    return new TreeRef("investigation-" + runId, 1, FINGERPRINT);
  }

  private TaskRequest request(Object input) {
    return new TaskRequest(runId, tree(), NODE, input);
  }

  private Object blockUntilInterrupted(Object input) {
    started.countDown();
    try {
      Thread.sleep(Duration.ofSeconds(30));
      return input;
    } catch (InterruptedException e) {
      interrupted.countDown();
      throw new IllegalStateException("interrupted", e);
    }
  }

  private static TaskStatus awaitTerminal(PostgresTaskExecutor executor, TaskId taskId)
      throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (Instant.now().isBefore(deadline)) {
      TaskStatus status = executor.poll(taskId);
      if (!(status instanceof TaskStatus.Pending)) {
        return status;
      }
      Thread.sleep(20);
    }
    throw new AssertionError("task " + taskId + " did not finish");
  }
}
