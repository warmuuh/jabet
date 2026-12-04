package com.github.warmuuh.jabet.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TransientException;
import com.github.warmuuh.jabet.core.Work;
import com.github.warmuuh.jabet.spi.TaskContext;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import com.github.warmuuh.jabet.spi.TaskWorkResolver;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Contract every {@link TaskExecutor} must fulfil; extend it in the executor's tests. Each test
 * uses its own run and tree name, and the work is both passed to {@code submit} (local executors)
 * and resolvable through an attached {@link TaskWorkResolver} (distributed executors).
 */
public abstract class AbstractTaskExecutorTest {

  private static final Duration TIMEOUT = Duration.ofSeconds(10);
  private static final NodeId NODE = new NodeId("root/1");

  private TaskExecutor executor;
  private RunId runId;
  private TreeRef tree;
  private volatile Function<Object, ?> work = input -> input;
  private final TaskWorkResolver resolver = new TaskWorkResolver() {
    @Override
    public Set<TreeRef> trees() {
      return Set.of(tree);
    }

    @Override
    public Optional<Function<Object, ?>> resolve(TreeRef requested, NodeId nodeId) {
      return requested.equals(tree) && nodeId.equals(NODE) ? Optional.of(input -> work.apply(input))
          : Optional.empty();
    }
  };

  /** A new executor; it is closed after the test if it is {@link AutoCloseable}. */
  protected abstract TaskExecutor createExecutor();

  @BeforeEach
  void setUp() {
    runId = RunId.random();
    tree = new TreeRef("investigation-" + runId, 1, "0123456789abcdef");
    executor = createExecutor();
    executor.attach(resolver);
  }

  @AfterEach
  void tearDown() throws Exception {
    executor.detach(resolver);
    if (executor instanceof AutoCloseable closeable) {
      closeable.close();
    }
  }

  @Test
  void runsWorkWithRequestInput() throws Exception {
    // given
    TaskId taskId = submit("checkout", input -> new Hypothesis("bad deploy of " + input, 0.9, List.of("errors")));

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded(new Hypothesis("bad deploy of checkout", 0.9, List.of("errors"))));
  }

  @Test
  void bindsTaskContextWhileRunningWork() throws Exception {
    // given
    TaskId taskId = submit("input", input -> TaskContext.current().orElseThrow());

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded(new TaskContext(runId, tree.name(), NODE)));
  }

  @Test
  void reportsFailureOfThrowingWork() throws Exception {
    // given
    TaskId taskId = submit("input", input -> {
      throw new IllegalStateException("LLM down");
    });

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(
        new TaskStatus.Failed(FailureKind.ERROR, IllegalStateException.class.getName(), "LLM down"));
  }

  @Test
  void keepsTransientKindAndTypeOfWrappedException() throws Exception {
    // given: work that fails with a checked exception caused by a transient error
    TaskId taskId = submit("input", input -> Work.run(in -> {
      throw new java.io.IOException("rate limited", new TransientException("429"));
    }, input));

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Failed(FailureKind.TRANSIENT,
        java.io.IOException.class.getName(), "rate limited"));
  }

  @Test
  void reportsPendingWhileRunning() throws Exception {
    // given
    CountDownLatch release = new CountDownLatch(1);
    TaskId taskId = submit("input", input -> await(release));

    // when
    TaskStatus status = executor.poll(taskId);
    release.countDown();

    // then
    assertThat(status).isEqualTo(new TaskStatus.Pending());
    assertThat(awaitTerminal(taskId)).isEqualTo(new TaskStatus.Succeeded(true));
  }

  @Test
  void reportsTasksThatAreNotRunningAnymoreWithoutForgettingThem() throws Exception {
    // given
    CountDownLatch release = new CountDownLatch(1);
    TaskId taskId = submit("input", input -> await(release));
    TaskId unknown = TaskId.random();
    Set<TaskId> whileRunning = executor.finishedTasks(List.of(taskId, unknown));

    // when
    release.countDown();
    Set<TaskId> afterwards = awaitFinished(taskId);

    // then
    assertThat(whileRunning).containsExactly(unknown);
    assertThat(afterwards).containsExactly(taskId);
    assertThat(executor.poll(taskId)).isEqualTo(new TaskStatus.Succeeded(true));
  }

  @Test
  void notifiesListenerAfterTaskFinished() throws Exception {
    // given
    CompletableFuture<TaskStatus> statusSeenByListener = new CompletableFuture<>();
    executor.addCompletionListener((run, task) -> {
      if (run.equals(runId)) {
        statusSeenByListener.complete(executor.poll(task));
      }
    });

    // when
    submit("input", input -> "result");

    // then: the listener already sees the terminal status
    assertThat(statusSeenByListener.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS))
        .isEqualTo(new TaskStatus.Succeeded("result"));
  }

  @Test
  void runsSkipNotifyTaskWithoutNotifying() throws Exception {
    // given
    List<TaskId> notified = new CopyOnWriteArrayList<>();
    CompletableFuture<Void> laterTaskNotified = new CompletableFuture<>();
    executor.addCompletionListener((run, task) -> {
      if (run.equals(runId)) {
        notified.add(task);
        laterTaskNotified.complete(null);
      }
    });
    CountDownLatch ran = new CountDownLatch(1);
    work = input -> {
      ran.countDown();
      return null;
    };
    TaskId fireAndForget = executor.submit(new TaskRequest(runId, tree, NODE, "heartbeat", true), work);
    assertThat(ran.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
    awaitTerminal(fireAndForget);

    // when: another task finishes; a wrong notification would have arrived before its own
    TaskId later = submit("input", input -> "result");

    // then
    laterTaskNotified.get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    assertThat(notified).containsExactly(later);
  }

  @Test
  void cancelInterruptsRunningTaskWithoutNotifying() throws Exception {
    // given
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    AtomicBoolean notified = new AtomicBoolean();
    executor.addCompletionListener((run, task) -> notified.compareAndSet(false, run.equals(runId)));
    TaskId taskId = submit("input", input -> {
      started.countDown();
      try {
        Thread.sleep(Duration.ofSeconds(30));
      } catch (InterruptedException e) {
        interrupted.countDown();
      }
      return null;
    });
    assertThat(started.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();

    // when
    executor.cancel(taskId);

    // then
    assertThat(interrupted.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS)).isTrue();
    Thread.sleep(200); // a wrong notification would arrive about now
    assertThat(notified).isFalse();
    assertThat(executor.poll(taskId)).isNotInstanceOf(TaskStatus.Pending.class)
        .isNotInstanceOf(TaskStatus.Succeeded.class);
  }

  @Test
  void cancelsOrphanedTasksOfTheRunOnly() throws Exception {
    // given
    CountDownLatch release = new CountDownLatch(1);
    TaskId kept = submit("kept", input -> await(release));
    TaskId orphan = submit("orphan", input -> await(release));
    RunId otherRun = RunId.random();
    TaskId otherRunsTask = executor.submit(new TaskRequest(otherRun, tree, NODE, "other"),
        input -> await(release));

    // when
    executor.cancelOrphanedTasks(runId, Set.of(kept));
    release.countDown();

    // then
    assertThat(awaitTerminal(kept)).isEqualTo(new TaskStatus.Succeeded(true));
    assertThat(awaitTerminal(otherRunsTask)).isEqualTo(new TaskStatus.Succeeded(true));
    assertThat(executor.poll(orphan)).isNotInstanceOf(TaskStatus.Pending.class)
        .isNotInstanceOf(TaskStatus.Succeeded.class);
  }

  @Test
  void reportsUnknownTask() {
    assertThat(executor.poll(TaskId.random())).isEqualTo(new TaskStatus.Unknown());
  }

  private TaskId submit(Object input, Function<Object, ?> work) {
    this.work = work;
    return executor.submit(new TaskRequest(runId, tree, NODE, input), work);
  }

  private static boolean await(CountDownLatch latch) {
    try {
      return latch.await(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    }
  }

  private Set<TaskId> awaitFinished(TaskId taskId) throws InterruptedException {
    Instant deadline = Instant.now().plus(TIMEOUT);
    while (Instant.now().isBefore(deadline)) {
      Set<TaskId> finished = executor.finishedTasks(List.of(taskId));
      if (!finished.isEmpty()) {
        return finished;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("task " + taskId + " did not finish");
  }

  private TaskStatus awaitTerminal(TaskId taskId) throws InterruptedException {
    Instant deadline = Instant.now().plus(TIMEOUT);
    while (Instant.now().isBefore(deadline)) {
      TaskStatus status = executor.poll(taskId);
      if (!(status instanceof TaskStatus.Pending)) {
        return status;
      }
      Thread.sleep(5);
    }
    throw new AssertionError("task " + taskId + " did not finish");
  }
}
