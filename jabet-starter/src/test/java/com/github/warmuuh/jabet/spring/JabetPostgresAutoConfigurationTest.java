package com.github.warmuuh.jabet.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.postgres.PostgresRunStore;
import com.github.warmuuh.jabet.postgres.PostgresTaskExecutor;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.testcontainers.postgresql.PostgreSQLContainer;

/** Needs Docker. The container starts without the jabet schema; the starter creates it. */
class JabetPostgresAutoConfigurationTest {

  private static final PostgreSQLContainer CONTAINER = new PostgreSQLContainer("postgres:17-alpine");
  private static DataSource dataSource;

  private final ApplicationContextRunner runner = new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(JabetJacksonAutoConfiguration.class,
          JabetPostgresAutoConfiguration.class, JabetAutoConfiguration.class))
      .withPropertyValues("jabet.idle-interval=1m", "jabet.postgres.poll-interval=200ms")
      .withBean(DataSource.class, () -> dataSource);

  @BeforeAll
  static void startDatabase() {
    CONTAINER.start();
    PGSimpleDataSource pg = new PGSimpleDataSource();
    pg.setUrl(CONTAINER.getJdbcUrl());
    pg.setUser(CONTAINER.getUsername());
    pg.setPassword(CONTAINER.getPassword());
    dataSource = pg;
  }

  @AfterAll
  static void stopDatabase() {
    CONTAINER.stop();
  }

  @Test
  void runsTreesOnPostgres() {
    // given: a tree name of its own, the task table is shared between tests
    String treeName = "greeting-" + UUID.randomUUID();

    runner.withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree(treeName))
        .run(context -> {
          JabetRuntime runtime = context.getBean(JabetRuntime.class);
          Greeting greeting = new Greeting("world");

          // when
          JabetRun<Greeting> run = runtime.start(treeName, greeting);

          // then
          assertThat(run.result().get(5, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
          assertThat(greeting.getText()).isEqualTo("hello world");
          assertThat(context.getBean(RunStore.class)).isInstanceOf(PostgresRunStore.class);
          assertThat(context.getBean(TaskExecutor.class)).isInstanceOf(PostgresTaskExecutor.class);
          assertThat(context.getBean(RunStore.class).load(run.id()).orElseThrow().status())
              .isEqualTo(RunStatus.SUCCEEDED);
        });
  }

  @Test
  void canBeDisabled() {
    runner.withPropertyValues("jabet.postgres.enabled=false")
        .run(context -> assertThat(context).doesNotHaveBean(RunStore.class)
            .hasSingleBean(InMemoryTaskExecutor.class));
  }

  @Test
  void needsDataSource() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JabetJacksonAutoConfiguration.class,
            JabetPostgresAutoConfiguration.class, JabetAutoConfiguration.class))
        .run(context -> assertThat(context).doesNotHaveBean(RunStore.class)
            .hasSingleBean(InMemoryTaskExecutor.class));
  }

  @Test
  void needsJabetPostgres() {
    runner.withClassLoader(new FilteredClassLoader(PostgresRunStore.class))
        .run(context -> assertThat(context).doesNotHaveBean(RunStore.class)
            .hasSingleBean(InMemoryTaskExecutor.class));
  }
}
