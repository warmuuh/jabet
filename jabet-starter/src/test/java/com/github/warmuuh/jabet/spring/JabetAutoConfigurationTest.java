package com.github.warmuuh.jabet.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.metrics.JabetMetrics;
import com.github.warmuuh.jabet.metrics.MeteredTaskExecutor;
import com.github.warmuuh.jabet.runtime.FinishedRun;
import com.github.warmuuh.jabet.runtime.InMemoryRunStore;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.runtime.JavaSerializationCodec;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.RunStore;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.context.annotation.ImportCandidates;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

class JabetAutoConfigurationTest {

  private final ApplicationContextRunner runner = new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(JabetJacksonAutoConfiguration.class,
          JabetPostgresAutoConfiguration.class, JabetAutoConfiguration.class))
      .withPropertyValues("jabet.idle-interval=1m");

  @Test
  void runsTreeDefinitionsInMemory() {
    runner.withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> {
          // given
          JabetRuntime runtime = context.getBean(JabetRuntime.class);
          Greeting greeting = new Greeting("world");

          // when
          JabetRun<Greeting> run = runtime.start("greeting", greeting);

          // then
          assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
          assertThat(greeting.getText()).isEqualTo("hello world");
          assertThat(context).hasSingleBean(InMemoryTaskExecutor.class)
              .doesNotHaveBean(RunStore.class);
          assertThat(context.getBean(JabetServices.class).taskExecutor())
              .isSameAs(context.getBean(TaskExecutor.class));
        });
  }

  @Test
  void usesJacksonCodecIfAvailable() {
    runner.run(context -> assertThat(context.getBean(JabetCodec.class))
        .isInstanceOf(JacksonCodec.class));
  }

  @Test
  void fallsBackToJavaSerializationWithoutJackson() {
    runner.withClassLoader(new FilteredClassLoader(JacksonCodec.class))
        .run(context -> assertThat(context.getBean(JabetCodec.class))
            .isInstanceOf(JavaSerializationCodec.class));
  }

  @Test
  void bindsProperties() {
    runner.withPropertyValues("jabet.owner=pod-1", "jabet.lease-duration=10s",
            "jabet.retention=30d", "jabet.event-expiry=2h", "jabet.recover-automatically=false",
            "jabet.postgres.concurrency=8", "jabet.postgres.max-attempts=3")
        .run(context -> {
          // when
          JabetProperties properties = context.getBean(JabetProperties.class);

          // then
          assertThat(properties.owner()).isEqualTo("pod-1");
          assertThat(properties.idleInterval()).isEqualTo(Duration.ofMinutes(1));
          assertThat(properties.leaseDuration()).isEqualTo(Duration.ofSeconds(10));
          assertThat(properties.retention()).isEqualTo(Duration.ofDays(30));
          assertThat(properties.runRetention()).isEqualTo(Duration.ofDays(30));
          assertThat(properties.taskRetention()).isEqualTo(Duration.ofDays(30));
          assertThat(properties.eventExpiry()).isEqualTo(Duration.ofHours(2));
          assertThat(properties.recoverAutomatically()).isFalse();
          assertThat(properties.postgres().concurrency()).isEqualTo(8);
          assertThat(properties.postgres().claimDuration()).isEqualTo(Duration.ofSeconds(30));
          assertThat(properties.postgres().maxAttempts()).isEqualTo(3);
        });
  }

  @Test
  void separateRetentionsOverrideTheShorthand() {
    runner.withPropertyValues("jabet.retention=30d", "jabet.run-retention=90d")
        .run(context -> {
          // when
          JabetProperties properties = context.getBean(JabetProperties.class);

          // then
          assertThat(properties.runRetention()).isEqualTo(Duration.ofDays(90));
          assertThat(properties.taskRetention()).isEqualTo(Duration.ofDays(30));
        });
  }

  @Test
  void generatesUniqueOwnerByDefault() {
    runner.run(first -> runner.run(second ->
        assertThat(first.getBean(JabetProperties.class).owner())
            .isNotBlank()
            .isNotEqualTo(second.getBean(JabetProperties.class).owner())));
  }

  @Test
  void usesApplicationTaskExecutorAndClock() {
    // given
    ManualTaskExecutor executor = new ManualTaskExecutor();
    Clock clock = Clock.fixed(Instant.parse("2026-12-01T10:00:00Z"), ZoneOffset.UTC);

    runner.withBean(TaskExecutor.class, () -> executor)
        .withBean(Clock.class, () -> clock)
        .withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> {
          JabetRuntime runtime = context.getBean(JabetRuntime.class);
          Greeting greeting = new Greeting("world");

          // when
          JabetRun<Greeting> run = runtime.start("greeting", greeting);
          awaitPendingTask(executor);
          executor.completeAll();

          // then
          assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
          assertThat(greeting.getText()).isEqualTo("hello world");
          assertThat(context).doesNotHaveBean(InMemoryTaskExecutor.class);
          assertThat(context.getBean(JabetServices.class).clock()).isSameAs(clock);
        });
  }

  @Test
  void persistsRunsWithApplicationRunStore() {
    // given
    InMemoryRunStore store = new InMemoryRunStore();
    ManualTaskExecutor executor = new ManualTaskExecutor();

    runner.withBean(RunStore.class, () -> store)
        .withBean(TaskExecutor.class, () -> executor)
        .withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> {
          JabetRuntime runtime = context.getBean(JabetRuntime.class);

          // when
          JabetRun<Greeting> run = runtime.start("greeting", new Greeting("world"));

          // then
          StoredRun stored = store.load(run.id()).orElseThrow();
          assertThat(stored.tree().name()).isEqualTo("greeting");
          assertThat(stored.status()).isEqualTo(RunStatus.ACTIVE);
          assertThat(stored.blackboard()).contains("world");
        });
  }

  @Test
  void registersTreeVersionsAndStartsWithTheLatest() {
    // given
    runner.withBean("greetingV1", JabetTreeDefinition.class, () -> Greeting.endless("greeting"))
        .withBean("greetingV2", JabetTreeDefinition.class, () -> Greeting.tree("greeting").withVersion(2))
        .run(context -> {
          JabetRuntime runtime = context.getBean(JabetRuntime.class);
          Greeting greeting = new Greeting("world");

          // when
          JabetRun<Greeting> run = runtime.start("greeting", greeting);

          // then
          assertThat(runtime.registeredTrees()).extracting(TreeRef::version).containsExactlyInAnyOrder(1, 2);
          assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
          assertThat(greeting.getText()).isEqualTo("hello world");
        });
  }

  @Test
  void cancelsRunsWhenContextCloses() throws Exception {
    // given
    List<CompletableFuture<? extends FinishedRun<?>>> result = new ArrayList<>();
    runner.withBean("endless", JabetTreeDefinition.class, () -> Greeting.endless("endless"))
        .run(context -> {
          result.add(context.getBean(JabetRuntime.class).start("endless", new Greeting("world")).awaitResult());
          assertThat(result.getFirst()).isNotDone();
        });

    // when: the context is closed after run()

    // then
    assertThat(result.getFirst().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.CANCELLED);
  }

  @Test
  void failsOnDuplicateTreeNames() {
    runner.withBean("first", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .withBean("second", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> assertThat(context).hasFailed()
            .getFailure().rootCause().hasMessageContaining("greeting is already registered"));
  }

  @Test
  void backsOffIfApplicationDefinesRuntime() {
    // given
    JabetRuntime custom = new JabetRuntime(JabetServices.defaults());

    runner.withBean(JabetRuntime.class, () -> custom)
        .run(context -> assertThat(context.getBean(JabetRuntime.class)).isSameAs(custom));
    custom.close();
  }

  @Test
  void registersAllAutoConfigurations() {
    // when
    var candidates = ImportCandidates.load(AutoConfiguration.class, getClass().getClassLoader());

    // then
    assertThat(candidates.getCandidates()).contains(
        JabetAutoConfiguration.class.getName(),
        JabetJacksonAutoConfiguration.class.getName(),
        JabetPostgresAutoConfiguration.class.getName(),
        JabetAgenticAutoConfiguration.class.getName(),
        JabetHealthAutoConfiguration.class.getName());
  }

  @Test
  void reportsMetricsToApplicationMeterRegistry() {
    runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> {
          // given
          JabetRuntime runtime = context.getBean(JabetRuntime.class);

          // when
          runtime.start("greeting", new Greeting("world")).awaitResult().get(5, TimeUnit.SECONDS);

          // then
          SimpleMeterRegistry registry = context.getBean(SimpleMeterRegistry.class);
          assertThat(registry.get(JabetMetrics.RUNS_FINISHED).tag(JabetMetrics.TAG_TREE, "greeting")
              .counter().count()).isEqualTo(1);
          assertThat(context.getBean(JabetServices.class).taskExecutor()).isInstanceOf(MeteredTaskExecutor.class);
        });
  }

  @Test
  void reportsClusterGaugesWhenEnabled() {
    runner.withBean(SimpleMeterRegistry.class, SimpleMeterRegistry::new)
        .withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .withPropertyValues("jabet.metrics.cluster.enabled=true", "jabet.metrics.cluster.interval=10ms")
        .run(context -> {
          // given
          SimpleMeterRegistry registry = context.getBean(SimpleMeterRegistry.class);

          // when
          context.getBean(JabetRuntime.class).start("greeting", new Greeting("world"));

          // then: the poller has run (the run may already be done)
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
          while (registry.find(JabetMetrics.CLUSTER_RUNS_ACTIVE).gauge() == null) {
            assertThat(System.nanoTime()).as("cluster gauges in time").isLessThan(deadline);
            Thread.sleep(10);
          }
          assertThat(context.getBean(JabetProperties.class).metrics().cluster().interval())
              .isEqualTo(Duration.ofMillis(10));
        });
  }

  @Test
  void addsHealthIndicator() {
    runner.withConfiguration(AutoConfigurations.of(JabetHealthAutoConfiguration.class))
        .withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> {
          // when
          Health health = context.getBean(JabetHealthIndicator.class).health(true);

          // then
          assertThat(health.getStatus()).isEqualTo(Status.UP);
          assertThat(health.getDetails()).containsEntry("trees", List.of("greeting v1"))
              .containsEntry("activeRuns", 0);
        });
  }

  @Test
  void reportsOrphanedRunsInHealthDetails() {
    // given: a run of a tree that no instance has registered
    InMemoryRunStore store = new InMemoryRunStore();
    TreeRef gone = new TreeRef("gone", 3, "0123456789abcdef");
    store.create(new StoredRun(RunId.random(), gone, "state", "bb", 0,
        RunStatus.ACTIVE), "dead-pod", Duration.ZERO);
    runner.withConfiguration(AutoConfigurations.of(JabetHealthAutoConfiguration.class))
        .withPropertyValues("jabet.pod-timeout=5m")
        .withBean(RunStore.class, () -> store)
        .withBean("greeting", JabetTreeDefinition.class, () -> Greeting.tree("greeting"))
        .run(context -> {
          context.getBean(JabetRuntime.class).refreshClusterMetrics();

          // when
          Health health = context.getBean(JabetHealthIndicator.class).health(true);

          // then
          assertThat(health.getStatus()).isEqualTo(Status.UP);
          assertThat(health.getDetails())
              .containsEntry("orphanedRuns", Map.of("gone@3:0123456789abcdef", 1L))
              .doesNotContainKey("orphanedTasks");
          assertThat(context.getBean(JabetProperties.class).podTimeout()).isEqualTo(Duration.ofMinutes(5));
        });
  }

  @Test
  void skipsHealthIndicatorWithoutHealthSupport() {
    runner.withConfiguration(AutoConfigurations.of(JabetHealthAutoConfiguration.class))
        .withClassLoader(new FilteredClassLoader(HealthIndicator.class))
        .run(context -> assertThat(context).doesNotHaveBean(JabetHealthIndicator.class));
  }

  private static void awaitPendingTask(ManualTaskExecutor executor) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    while (executor.pendingTasks().isEmpty()) {
      assertThat(System.nanoTime()).as("task submitted in time").isLessThan(deadline);
      Thread.sleep(10);
    }
  }
}
