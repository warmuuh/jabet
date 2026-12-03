package com.github.warmuuh.jabet;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.metrics.MeteredTaskExecutor;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import org.junit.jupiter.api.Test;

class JabetServicesTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();

  @Test
  void keepsExecutorWithoutMetrics() {
    // when
    JabetServices services = new JabetServices(executor, Clock.systemUTC());

    // then
    assertThat(services.taskExecutor()).isSameAs(executor);
    assertThat(JabetMetrics.isNone(services.meterRegistry())).isTrue();
  }

  @Test
  void wrapsExecutorOnceWithMetrics() {
    // given
    SimpleMeterRegistry first = new SimpleMeterRegistry();
    SimpleMeterRegistry second = new SimpleMeterRegistry();

    // when
    JabetServices services = new JabetServices(executor, Clock.systemUTC()).withMeterRegistry(first);
    JabetServices rewired = services.withMeterRegistry(second);
    JabetServices withoutMetrics = services.withMeterRegistry(JabetMetrics.none());

    // then
    assertThat(services.taskExecutor()).isInstanceOfSatisfying(MeteredTaskExecutor.class,
        metered -> assertThat(metered.delegate()).isSameAs(executor));
    assertThat(rewired.taskExecutor()).isInstanceOfSatisfying(MeteredTaskExecutor.class,
        metered -> assertThat(metered.delegate()).isSameAs(executor));
    assertThat(withoutMetrics.taskExecutor()).isSameAs(executor);
  }
}
