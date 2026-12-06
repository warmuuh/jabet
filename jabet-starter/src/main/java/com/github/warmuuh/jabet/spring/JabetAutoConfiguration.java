package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.runtime.JavaSerializationCodec;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configures {@link JabetServices} and a {@link JabetRuntime} that runs all
 * {@link JabetTreeDefinition} beans.
 *
 * <p>Backends come from the more specific auto-configurations ({@link JabetJacksonAutoConfiguration},
 * {@link JabetPostgresAutoConfiguration}) or from the application's own beans; without them, tasks
 * run on an in-memory executor and runs are not persisted. Runs are persisted whenever there is a
 * {@link RunStore} bean. Metrics go to the application's {@link MeterRegistry}, if it has one.
 * Every bean backs off if the application defines one of the same type.
 */
@AutoConfiguration
@EnableConfigurationProperties(JabetProperties.class)
public class JabetAutoConfiguration {

  /** Fallback codec, used for persistence with a custom {@link RunStore} without jabet-jackson. */
  @Bean
  @ConditionalOnMissingBean(JabetCodec.class)
  JavaSerializationCodec jabetCodec() {
    return new JavaSerializationCodec();
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(TaskExecutor.class)
  InMemoryTaskExecutor jabetTaskExecutor() {
    return new InMemoryTaskExecutor();
  }

  /**
   * Uses a {@link Clock} bean if there is one (e.g. a fixed clock in tests), else UTC, and the
   * {@link MeterRegistry} if there is one (Spring Boot's, with actuator), else no metrics.
   */
  @Bean
  @ConditionalOnMissingBean
  JabetServices jabetServices(TaskExecutor taskExecutor, ObjectProvider<Clock> clock,
      ObjectProvider<MeterRegistry> meterRegistry) {
    return new JabetServices(taskExecutor, clock.getIfUnique(Clock::systemUTC),
        meterRegistry.getIfUnique(JabetMetrics::none));
  }

  /**
   * The runtime with all tree definitions registered. Closed on shutdown: with persistence, its runs
   * are saved and handed over to other instances, otherwise they are cancelled. A runtime defined by
   * the application has to register the trees itself.
   */
  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean
  JabetRuntime jabetRuntime(JabetServices services, JabetProperties properties,
      ObjectProvider<RunStore> runStore, ObjectProvider<JabetCodec> codec,
      ObjectProvider<JabetTreeDefinition<?>> trees) {
    JabetRuntime.Builder builder = JabetRuntime.builder(services)
        .idleInterval(properties.idleInterval())
        .owner(properties.owner())
        .leaseDuration(properties.leaseDuration())
        .notificationRecheck(properties.notificationRecheck())
        .recoverAutomatically(properties.recoverAutomatically());
    if (properties.runRetention() != null) {
      builder.runRetention(properties.runRetention());
    }
    if (properties.taskRetention() != null) {
      builder.taskRetention(properties.taskRetention());
    }
    if (properties.eventExpiry() != null) {
      builder.eventExpiry(properties.eventExpiry());
    }
    if (properties.unloadAfter() != null && properties.unloadAfter().isZero()) {
      builder.keepRunsLoaded();
    } else if (properties.unloadAfter() != null) {
      builder.unloadAfter(properties.unloadAfter()); // fails without persistence
    }
    if (properties.podTimeout() != null) {
      builder.podTimeout(properties.podTimeout());
    }
    if (properties.metrics().cluster().enabled()) {
      builder.clusterMetrics(properties.metrics().cluster().interval());
    }
    RunStore store = runStore.getIfUnique();
    if (store != null) {
      builder.persistence(store, codec.getObject());
    }
    JabetRuntime runtime = builder.build();
    try {
      trees.orderedStream().forEach(tree -> register(runtime, services, tree));
    } catch (RuntimeException e) {
      runtime.close();
      throw e;
    }
    return runtime;
  }

  private static <BB> void register(JabetRuntime runtime, JabetServices services,
      JabetTreeDefinition<BB> tree) {
    runtime.register(tree.name(), tree.version(), tree.build(services), tree.blackboardType());
  }
}
