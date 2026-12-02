package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.FailureKind;

/** Result of polling a task. */
public sealed interface TaskStatus {

  /** Still running (or queued). */
  record Pending() implements TaskStatus {}

  /** Finished; {@code value} is what the work function returned. */
  record Succeeded(Object value) implements TaskStatus {}

  /**
   * The work function threw, or the task was cancelled by someone else. Executors keep kind and
   * exception type, so the node can tell a rate limit from a bad answer even when the task ran on
   * another pod.
   *
   * @param type class name of the exception, null if there was none (e.g. cancelled)
   * @param message the exception's message, may be null
   */
  record Failed(FailureKind kind, String type, String message) implements TaskStatus {

    /** An {@link FailureKind#ERROR} without exception type. */
    public Failed(String message) {
      this(FailureKind.ERROR, null, message);
    }

    /** The work function threw {@code error}; wrappers like {@code WorkFailedException} are removed. */
    public static Failed of(Throwable error) {
      Failure failure = Failure.of(null, error);
      return new Failed(failure.kind(), failure.type(), failure.message());
    }

    public static Failed cancelled() {
      return new Failed(FailureKind.CANCELLED, null, "cancelled");
    }
  }

  /** The executor doesn't know the task, e.g. because it was lost in a restart. */
  record Unknown() implements TaskStatus {}
}
