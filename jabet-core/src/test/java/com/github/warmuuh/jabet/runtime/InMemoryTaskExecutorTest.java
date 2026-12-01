package com.github.warmuuh.jabet.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.TaskContext;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class InMemoryTaskExecutorTest {

  private static final RunId RUN = RunId.random();
  private static final TaskRequest REQUEST = new TaskRequest(RUN, "tree", NodeId.root(), "input");

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();

  @AfterEach
  void close() {
    executor.close();
  }

  @Test
  void passesRequestInputToWork() throws Exception {
    // given
    TaskId taskId = executor.submit(REQUEST, input -> input + " processed");

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded("input processed"));
  }

  @Test
  void bindsTaskContextWhileRunningWork() throws Exception {
    // given
    TaskId taskId = executor.submit(REQUEST, input -> TaskContext.current().orElseThrow());

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded(new TaskContext(RUN, "tree", NodeId.root())));
  }

  @Test
  void returnsResultOfFinishedTask() throws Exception {
    // given
    TaskId taskId = executor.submit(REQUEST, input -> "result");

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Succeeded("result"));
  }

  @Test
  void reportsFailureOfThrowingTask() throws Exception {
    // given
    TaskId taskId = executor.submit(REQUEST, input -> {
      throw new IllegalStateException("boom");
    });

    // when
    TaskStatus status = awaitTerminal(taskId);

    // then
    assertThat(status).isInstanceOfSatisfying(TaskStatus.Failed.class,
        failed -> assertThat(failed.message()).contains("boom"));
  }

  @Test
  void reportsPendingWhileRunning() throws Exception {
    // given
    CountDownLatch release = new CountDownLatch(1);
    TaskId taskId = executor.submit(REQUEST, input -> uninterruptibly(() -> release.await(5, TimeUnit.SECONDS)));

    // when
    TaskStatus status = executor.poll(taskId);
    release.countDown();

    // then
    assertThat(status).isEqualTo(new TaskStatus.Pending());
    assertThat(awaitTerminal(taskId)).isEqualTo(new TaskStatus.Succeeded(true));
  }

  @Test
  void cancelInterruptsRunningTask() throws Exception {
    // given
    CountDownLatch started = new CountDownLatch(1);
    CountDownLatch interrupted = new CountDownLatch(1);
    TaskId taskId = executor.submit(REQUEST, input -> {
      started.countDown();
      try {
        Thread.sleep(Duration.ofSeconds(10));
      } catch (InterruptedException e) {
        interrupted.countDown();
      }
      return null;
    });
    started.await(5, TimeUnit.SECONDS);

    // when
    executor.cancel(taskId);

    // then
    assertThat(interrupted.await(5, TimeUnit.SECONDS)).isTrue();
    assertThat(executor.poll(taskId)).isEqualTo(new TaskStatus.Unknown());
  }

  @Test
  void forgetsTaskAfterTerminalPoll() throws Exception {
    // given
    TaskId taskId = executor.submit(REQUEST, input -> "result");
    awaitTerminal(taskId);

    // when
    TaskStatus status = executor.poll(taskId);

    // then
    assertThat(status).isEqualTo(new TaskStatus.Unknown());
  }

  @Test
  void notifiesListenerAfterTaskFinished() throws Exception {
    // given
    CompletableFuture<TaskStatus> statusSeenByListener = new CompletableFuture<>();
    executor.addCompletionListener((runId, taskId) ->
        statusSeenByListener.complete(runId.equals(RUN) ? executor.poll(taskId) : null));

    // when
    executor.submit(REQUEST, input -> "result");

    // then: the listener already sees the terminal status
    assertThat(statusSeenByListener.get(5, TimeUnit.SECONDS))
        .isEqualTo(new TaskStatus.Succeeded("result"));
  }

  @Test
  void doesNotNotifyListenerForCancelledTask() throws Exception {
    // given
    CountDownLatch started = new CountDownLatch(1);
    AtomicBoolean notified = new AtomicBoolean();
    executor.addCompletionListener((runId, taskId) -> notified.set(true));
    TaskId taskId = executor.submit(REQUEST, input -> {
      started.countDown();
      return uninterruptibly(() -> {
        Thread.sleep(Duration.ofSeconds(10));
        return null;
      });
    });
    started.await(5, TimeUnit.SECONDS);

    // when
    executor.cancel(taskId);
    Thread.sleep(50);

    // then
    assertThat(notified).isFalse();
  }

  private static <T> T uninterruptibly(Callable<T> blocking) {
    try {
      return blocking.call();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  private TaskStatus awaitTerminal(TaskId taskId) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(5);
    while (Instant.now().isBefore(deadline)) {
      TaskStatus status = executor.poll(taskId);
      if (!(status instanceof TaskStatus.Pending)) {
        return status;
      }
      Thread.sleep(1);
    }
    throw new AssertionError("task " + taskId + " did not finish");
  }
}
