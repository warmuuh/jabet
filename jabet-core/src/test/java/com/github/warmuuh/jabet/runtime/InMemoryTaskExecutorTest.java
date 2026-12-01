package com.github.warmuuh.jabet.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import com.github.warmuuh.jabet.support.AbstractTaskExecutorTest;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class InMemoryTaskExecutorTest extends AbstractTaskExecutorTest {

  private static final TaskRequest REQUEST = new TaskRequest(RunId.random(), "tree", NodeId.root(), "input");

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();

  @Override
  protected TaskExecutor createExecutor() {
    return new InMemoryTaskExecutor();
  }

  @AfterEach
  void close() {
    executor.close();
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
  void forgetsCancelledTask() throws Exception {
    // given
    CountDownLatch started = new CountDownLatch(1);
    TaskId taskId = executor.submit(REQUEST, input -> {
      started.countDown();
      try {
        Thread.sleep(Duration.ofSeconds(10));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
      return null;
    });
    started.await(5, TimeUnit.SECONDS);

    // when
    executor.cancel(taskId);

    // then
    assertThat(executor.poll(taskId)).isEqualTo(new TaskStatus.Unknown());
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
