package com.github.warmuuh.jabet;

import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import java.time.Clock;

/**
 * Infrastructure that nodes need at runtime, wired into the tree when it is built. Every pod builds
 * the same tree with its own services.
 */
public record JabetServices(TaskExecutor taskExecutor, Clock clock) {

  /** In-memory task executor on virtual threads and the system clock. */
  public static JabetServices defaults() {
    return new JabetServices(InMemoryTaskExecutor.shared(), Clock.systemUTC());
  }

  public JabetServices withTaskExecutor(TaskExecutor taskExecutor) {
    return new JabetServices(taskExecutor, clock);
  }

  public JabetServices withClock(Clock clock) {
    return new JabetServices(taskExecutor, clock);
  }
}
