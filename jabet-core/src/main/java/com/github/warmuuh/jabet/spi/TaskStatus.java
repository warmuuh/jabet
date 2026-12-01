package com.github.warmuuh.jabet.spi;

/** Result of polling a task. */
public sealed interface TaskStatus {

  /** Still running (or queued). */
  record Pending() implements TaskStatus {}

  /** Finished; {@code value} is what the work function returned. */
  record Succeeded(Object value) implements TaskStatus {}

  /** The work function threw, or the task was cancelled by someone else. */
  record Failed(String message) implements TaskStatus {}

  /** The executor doesn't know the task, e.g. because it was lost in a restart. */
  record Unknown() implements TaskStatus {}
}
