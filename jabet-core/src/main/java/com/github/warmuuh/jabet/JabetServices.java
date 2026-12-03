package com.github.warmuuh.jabet;

import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.metrics.MeteredTaskExecutor;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;

/**
 * Infrastructure that nodes need at runtime, wired into the tree when it is built. Every pod builds
 * the same tree with its own services.
 *
 * <p>With a {@link MeterRegistry} (default: {@link JabetMetrics#none()}, records nothing), the
 * runtime reports its metrics there, and the task executor is wrapped in a
 * {@link MeteredTaskExecutor} so that tasks are measured too.
 */
public record JabetServices(TaskExecutor taskExecutor, Clock clock, MeterRegistry meterRegistry) {

  public JabetServices {
    if (taskExecutor instanceof MeteredTaskExecutor metered) {
      taskExecutor = metered.delegate(); // re-wrapped below with the current registry
    }
    if (meterRegistry == null) {
      meterRegistry = JabetMetrics.none();
    }
    if (!JabetMetrics.isNone(meterRegistry)) {
      taskExecutor = new MeteredTaskExecutor(taskExecutor, meterRegistry);
    }
  }

  /** Services without metrics. */
  public JabetServices(TaskExecutor taskExecutor, Clock clock) {
    this(taskExecutor, clock, JabetMetrics.none());
  }

  /** In-memory task executor on virtual threads, the system clock, no metrics. */
  public static JabetServices defaults() {
    return new JabetServices(InMemoryTaskExecutor.shared(), Clock.systemUTC());
  }

  public JabetServices withTaskExecutor(TaskExecutor taskExecutor) {
    return new JabetServices(taskExecutor, clock, meterRegistry);
  }

  public JabetServices withClock(Clock clock) {
    return new JabetServices(taskExecutor, clock, meterRegistry);
  }

  /** Reports metrics to {@code meterRegistry}; see {@link JabetMetrics} for the meters. */
  public JabetServices withMeterRegistry(MeterRegistry meterRegistry) {
    return new JabetServices(taskExecutor, clock, meterRegistry);
  }
}
