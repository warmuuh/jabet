package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.postgres.JabetPostgresSchema;
import com.github.warmuuh.jabet.postgres.PostgresRunStore;
import com.github.warmuuh.jabet.postgres.PostgresTaskExecutor;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import io.micrometer.core.instrument.MeterRegistry;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;

/**
 * Persists runs in Postgres and runs tasks on the workers of all instances when
 * {@code jabet-postgres} is on the classpath and the application has a {@link DataSource}
 * (switch off with {@code jabet.postgres.enabled=false}).
 */
@AutoConfiguration(before = JabetAutoConfiguration.class,
    afterName = "org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration")
@ConditionalOnClass(PostgresRunStore.class)
@ConditionalOnBean(DataSource.class)
@ConditionalOnBooleanProperty(name = "jabet.postgres.enabled", matchIfMissing = true)
@EnableConfigurationProperties(JabetProperties.class)
public class JabetPostgresAutoConfiguration {

  /** Creates the jabet tables before the store and the workers use them. */
  static final class SchemaInitializer {
    SchemaInitializer(DataSource dataSource) {
      JabetPostgresSchema.createIfMissing(dataSource);
    }
  }

  @Bean
  @ConditionalOnBooleanProperty(name = "jabet.postgres.initialize-schema", matchIfMissing = true)
  SchemaInitializer jabetPostgresSchemaInitializer(DataSource dataSource) {
    return new SchemaInitializer(dataSource);
  }

  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(RunStore.class)
  PostgresRunStore jabetRunStore(DataSource dataSource,
      ObjectProvider<SchemaInitializer> schema) {
    schema.ifAvailable(initialized -> { });
    return new PostgresRunStore(dataSource);
  }

  /** Starts this instance's workers; closed after the runtime on shutdown. */
  @Bean(destroyMethod = "close")
  @ConditionalOnMissingBean(TaskExecutor.class)
  PostgresTaskExecutor jabetTaskExecutor(DataSource dataSource, JabetCodec codec,
      JabetProperties properties, ObjectProvider<SchemaInitializer> schema,
      ObjectProvider<MeterRegistry> meterRegistry) {
    schema.ifAvailable(initialized -> { });
    JabetProperties.Postgres postgres = properties.postgres();
    return PostgresTaskExecutor.builder(dataSource, codec)
        .workerName(properties.owner())
        .concurrency(postgres.concurrency())
        .claimDuration(postgres.claimDuration())
        .pollInterval(postgres.pollInterval())
        .maxAttempts(postgres.maxAttempts())
        .meterRegistry(meterRegistry.getIfUnique(JabetMetrics::none))
        .build();
  }
}
