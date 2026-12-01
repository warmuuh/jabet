package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class WorkTest {

  @AfterEach
  void clearInterrupt() {
    Thread.interrupted();
  }

  @Test
  void returnsResult() {
    String result = Work.run(input -> input + "!", "hello");
    assertThat(result).isEqualTo("hello!");
  }

  @Test
  void wrapsCheckedExceptions() {
    // given
    Work<String, String> work = input -> {
      throw new IOException("unreachable");
    };

    // when / then
    assertThatThrownBy(() -> Work.run(work, "query"))
        .isInstanceOf(WorkFailedException.class)
        .hasMessage("java.io.IOException: unreachable")
        .hasCauseInstanceOf(IOException.class);
  }

  @Test
  void passesRuntimeExceptionsThrough() {
    // given
    Work<String, String> work = input -> {
      throw new IllegalStateException("bug");
    };

    // when / then
    assertThatThrownBy(() -> Work.run(work, "query")).isInstanceOf(IllegalStateException.class);
  }

  @Test
  void restoresInterruptFlag() {
    // given
    Work<String, String> work = input -> {
      throw new InterruptedException();
    };

    // when
    assertThatThrownBy(() -> Work.run(work, "query")).isInstanceOf(WorkFailedException.class);

    // then
    assertThat(Thread.currentThread().isInterrupted()).isTrue();
  }
}
