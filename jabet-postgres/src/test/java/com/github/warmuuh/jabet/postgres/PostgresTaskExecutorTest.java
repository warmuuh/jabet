package com.github.warmuuh.jabet.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class PostgresTaskExecutorTest {

  private static final NodeId NODE = new NodeId("root/1");

  private final DataSource dataSource = PostgresTestDatabase.dataSource();
  private final JabetCodec codec = new JacksonCodec();
  private final List<PostgresTaskExecutor> executors = new ArrayList<>();
  private final RunId runId = RunId.random();
  private final CountDownLatch started = new CountDownLatch(1);
  private final CountDownLatch interrupted = new CountDownLatch(1);

  @AfterEach
  void close() {
    executors.forEach(PostgresTaskExecutor::close);
  }

  @Test
  void runsTaskOnWorkerAndNotifiesListener() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", input -> new Hypothesis("bad deploy of " + input, 0.9, List.of()));
    CompletableFuture<TaskId> finished = new CompletableFuture<>();
    executor.addCompletionListener((run, task) -> {
      if (run.equals(runId)) {
        finished.complete(task);
      }
    });

    // when
    TaskId taskId = executor.submit(request("checkout"), input -> null);

    // then
    assertThat(finished.get(10, TimeUnit.SECONDS)).isEqualTo(taskId);
    assertThat(executor.poll(taskId))
        .isEqualTo(new TaskStatus.Succeeded(new Hypothesis("bad deploy of checkout", 0.9, List.of())));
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
    TaskId pending = pod("pod-b", null).submit(new TaskRequest(runId, "other-tree", NODE, "x"), input -> null);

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
  void reportsFailureOfWork() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", input -> {
      throw new IllegalStateException("LLM down");
    });

    // when
    TaskId taskId = executor.submit(request("query"), input -> null);
    TaskStatus status = awaitTerminal(executor, taskId);

    // then
    assertThat(status).isInstanceOfSatisfying(TaskStatus.Failed.class,
        failed -> assertThat(failed.message()).contains("LLM down"));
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
  void cancelInterruptsRunningTask() throws Exception {
    // given
    PostgresTaskExecutor executor = pod("pod-a", this::blockUntilInterrupted);
    TaskId taskId = executor.submit(request("query"), input -> null);
    assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();

    // when
    executor.cancel(taskId);

    // then
    assertThat(interrupted.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(executor.poll(taskId)).isEqualTo(new TaskStatus.Failed("cancelled"));
  }

  @Test
  void takesOverTaskOfDeadWorker() throws Exception {
    // given: a task claimed by a worker whose claim expired
    TaskId taskId = TaskId.random();
    new Jdbc(dataSource).update("""
        insert into jabet_task (task_id, run_id, tree_name, node_id, input, status, worker, claimed_until, attempts)
        values (?, ?, ?, ?, ?, 'RUNNING', 'dead-pod', now() - interval '1 second', 1)""",
        taskId.id(), runId.id(), treeName(), NODE.id(), codec.encodeValue("query"));

    // when
    PostgresTaskExecutor executor = pod("pod-b", input -> input + " done");
    TaskStatus status = awaitTerminal(executor, taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded("query done"));
    assertThat(new Jdbc(dataSource).queryOne("select attempts, worker from jabet_task where task_id = ?",
        row -> row.getInt("attempts") + " " + row.getString("worker"), taskId.id()))
        .contains("2 pod-b-" + runId);
  }

  @Test
  void reportsUnknownTask() {
    assertThat(pod("pod-a", null).poll(TaskId.random())).isEqualTo(new TaskStatus.Unknown());
  }

  private PostgresTaskExecutor pod(String name, Function<Object, ?> work) {
    PostgresTaskExecutor executor = PostgresTaskExecutor.builder(dataSource, codec)
        .workerName(name + "-" + runId)
        .claimDuration(Duration.ofSeconds(5))
        .pollInterval(Duration.ofMillis(200))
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
    public Set<String> treeNames() {
      return Set.of(treeName());
    }

    @Override
    public Optional<Function<Object, ?>> resolve(String treeName, NodeId nodeId) {
      return Optional.of(work);
    }
  }

  private String treeName() {
    return "investigation-" + runId;
  }

  private TaskRequest request(Object input) {
    return new TaskRequest(runId, treeName(), NODE, input);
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
