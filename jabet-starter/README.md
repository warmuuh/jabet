# jabet-starter – Spring Boot

Spring Boot 4 auto-configuration for jabet: add the starter, declare your trees as beans, inject
`JabetRuntime`. The starter wires `JabetServices`, the runtime, the backends and the LLM client,
and picks them by what is on the classpath:

| On the classpath | You get |
|---|---|
| `jabet-starter` only | in-memory task executor on virtual threads, no persistence |
| + `jabet-jackson` | `JacksonCodec` (JSON) instead of Java serialization |
| + `jabet-postgres` and a `DataSource` | runs persisted in Postgres with leases, tasks run by the workers of all instances, schema created at startup |
| + `jabet-agentic` | an `InMemoryHumanChannel` (replace it, see below) |
| + `jabet-agentic`, Spring AI and a chat model | an `LlmClient` (`SpringAiLlmClient`) on Spring AI's `ChatClient` |
| + a `MeterRegistry` (e.g. `spring-boot-starter-actuator`) | jabet metrics in that registry ([docs/metrics.md](../docs/metrics.md)), a `jabet` health indicator |

Every bean backs off if your application defines one of the same type (`JabetRuntime`,
`JabetServices`, `TaskExecutor`, `RunStore`, `JabetCodec`, `LlmClient`, `HumanChannel`).

## Setting up an application

`pom.xml` of an application that runs on several pods with Postgres and Claude:

```xml
<dependencies>
    <dependency>
        <groupId>com.github.warmuuh</groupId>
        <artifactId>jabet-starter</artifactId>
        <version>${jabet.version}</version>
    </dependency>
    <!-- optional, each one enables a part of the auto-configuration -->
    <dependency>
        <groupId>com.github.warmuuh</groupId>
        <artifactId>jabet-jackson</artifactId>
        <version>${jabet.version}</version>
    </dependency>
    <dependency>
        <groupId>com.github.warmuuh</groupId>
        <artifactId>jabet-postgres</artifactId>
        <version>${jabet.version}</version>
    </dependency>
    <dependency>
        <groupId>com.github.warmuuh</groupId>
        <artifactId>jabet-agentic</artifactId>
        <version>${jabet.version}</version>
    </dependency>

    <dependency>
        <groupId>org.springframework.boot</groupId>
        <artifactId>spring-boot-starter-jdbc</artifactId>      <!-- the DataSource -->
    </dependency>
    <dependency>
        <groupId>org.springframework.ai</groupId>
        <artifactId>spring-ai-starter-model-anthropic</artifactId>   <!-- or any other model -->
    </dependency>
</dependencies>
```

`application.yaml`:

```yaml
spring:
  datasource:
    url: jdbc:postgresql://db:5432/incidents
    username: incidents
    password: ${DB_PASSWORD}
  ai:
    anthropic:
      api-key: ${ANTHROPIC_API_KEY}
      chat:
        options:
          model: claude-opus-5-5

jabet:
  run-retention: 30d      # delete finished runs with their tasks after 30 days
  event-expiry: 1d        # drop events that nobody consumed for a day
```

Declare each tree as a `JabetTreeDefinition` bean. The starter builds it with the application's
`JabetServices` and registers it with the runtime under its name. Inject the `LlmClient`,
`HumanChannel` and your tool clients into the bean method:

```java
@Configuration
class IncidentTrees {

  @Bean
  JabetTreeDefinition<Investigation> incidentInvestigation(LlmClient client, HumanChannel humans,
      ChatTool chat) {
    Llm<Investigation> llm = Llm.using(client);
    return JabetTreeDefinition.of("incident-investigation", Investigation.class, root -> root
        .sequence(investigate -> investigate
            .subtree("propose hypothesis",
                llm.call(Prompts::proposeHypothesis).thenApply(Investigation::setHypothesis))
            .subtree(Human.approval(humans, "confirm-root-cause",
                Prompts::confirmation, Investigation::confirm))
            .asyncAction(Investigation::rootCausePost, chat::post, (bb, posted) -> { }))));
  }

  // an existing tree factory that takes the services, like IncidentInvestigationAgent.tree(...)
  @Bean
  JabetTreeDefinition<Investigation> incidentCopilot(LlmClient llm, HumanChannel humans,
      Tools tools) {
    return JabetTreeDefinition.fromFactory("incident-copilot", Investigation.class,
        services -> IncidentInvestigationAgent.tree(services, llm, tools, humans));
  }
}
```

Definitions are version 1 of their tree. To change a tree while runs are in progress, declare the
changed one as a new version next to the old one (`JabetTreeDefinition.of(...).withVersion(2)`):
new runs start with the latest version, running ones finish with theirs. Remove the old definition
once `runtime.countActiveRuns()` has no runs of it (see "Changing a tree: versions" in the main
README).

Build the tree with the services it receives (don't call `Jabet.tree(...)` without services in
there): otherwise its async nodes run on the default in-memory executor instead of the Postgres
workers.

Start runs and signal events through the runtime:

```java
@RestController
class IncidentController {

  private final JabetRuntime runtime;

  IncidentController(JabetRuntime runtime) {
    this.runtime = runtime;
  }

  @PostMapping("/incidents/{id}/investigation")
  String investigate(@PathVariable String id) {
    return runtime.start("incident-investigation", new Investigation(id)).id().id();
  }

  @PostMapping("/investigations/{runId}/chat")
  void chatMessage(@PathVariable String runId, @RequestBody ChatMessage message) {
    runtime.signal(new RunId(runId), message);         // works on any pod
  }
}
```

On shutdown the runtime is closed before the executor and the store: with persistence its runs are
saved and their leases released, so another instance takes them over right away. Without
persistence they are cancelled.

## Properties

| Property | Default | Description |
|---|---|---|
| `jabet.owner` | `$HOSTNAME` + random suffix | Identifies this instance as lease owner and task worker. Must be unique among the instances that share a store. |
| `jabet.idle-interval` | `1s` | Longest time a running tree sleeps without any event; leaves that poll by returning `RUNNING` are ticked at this rate. |
| `jabet.lease-duration` | `30s` | How long a run's lease lasts without renewal. A crashed instance's runs are taken over after this. |
| `jabet.recover-automatically` | `true` | Take over runs whose lease expired or was released (checked every half lease duration). |
| `jabet.run-retention` | `jabet.retention` | Delete finished runs with all their tasks once they are older than this (the history window); not set: keep forever. Without persistence: how long `awaitResult(runId)` still finds a finished run in memory. |
| `jabet.task-retention` | `jabet.retention` | Also delete finished tasks of active runs once they are older than this; not set: tasks are only deleted with their run. Keep it well above the longest time an instance may be down, an unread task result is deleted as well. |
| `jabet.retention` | not set | Shorthand for `run-retention` and `task-retention`, used for those that aren't set. |
| `jabet.event-expiry` | not set (until the run ends) | Drop events that waited longer than this in a run's inbox. |
| `jabet.notification-recheck` | `30s` | How often an idle run rechecks the store for events whose notification got lost (e.g. while the store's notification connection reconnects), and how often `awaitResult(runId)` polls as a fallback. |
| `jabet.unload-after` | 3 × `lease-duration` | Unload runs that got no wake-up for this long (e.g. waiting for a human) and load them again on a notification or their deadline (only with persistence). `0` keeps runs loaded. See [unloading](../docs/runtime-and-distribution.md#unloading-waiting-runs). |
| `jabet.pod-timeout` | 3 × `lease-duration` | How long after its last heartbeat an instance still counts as live. Active runs and pending tasks of trees that no live instance has registered are reported as orphaned (cluster gauges, health details; only with persistence). See [pod registry](../docs/runtime-and-distribution.md#pod-registry-and-orphaned-work). |
| `jabet.postgres.enabled` | `true` | Use Postgres when `jabet-postgres` is on the classpath and there is a `DataSource`. |
| `jabet.postgres.initialize-schema` | `true` | Create the jabet tables at startup if they are missing. Turn off if Flyway or Liquibase manages the schema (`JabetPostgresSchema.sql()` has the DDL). |
| `jabet.postgres.concurrency` | `4` | Number of tasks this instance runs at the same time. |
| `jabet.postgres.claim-duration` | `30s` | How long a task claim lasts without heartbeat before another worker may take the task over. |
| `jabet.postgres.poll-interval` | `1s` | Fallback polling interval of the workers, in case a notification is lost. |
| `jabet.postgres.max-attempts` | `5` | How often a task is claimed at most. A task whose claim expired that often (its worker died every time) fails instead of moving from pod to pod forever. |
| `jabet.metrics.cluster.enabled` | `false` | Report the cluster gauges (active, unowned and orphaned runs, open and orphaned tasks of all instances) by querying the store. Enable it on one instance or deployment: every instance reports the same values. |
| `jabet.metrics.cluster.interval` | `30s` | How often the cluster gauges query the store; scrapes read the cached values. |

Lease and recovery only apply with persistence. Durations take Spring Boot's format
(`500ms`, `30s`, `4h`, `30d`).

## Beans

| Bean | Default | Replace it to ... |
|---|---|---|
| `JabetRuntime` | built from the properties; registers all `JabetTreeDefinition` beans; persistence if there is a `RunStore` | build it yourself. Then register the trees yourself as well. |
| `JabetServices` | the `TaskExecutor` bean, a `Clock` bean if there is one (else UTC) and the `MeterRegistry` if there is one (else no metrics) | e.g. use a fixed clock in tests (a `Clock` bean is enough) |
| `TaskExecutor` | `PostgresTaskExecutor` (with Postgres), else `InMemoryTaskExecutor` | use another distributed executor |
| `RunStore` | `PostgresRunStore` (with Postgres), else none | persist elsewhere; any `RunStore` bean turns on persistence |
| `JabetCodec` | `JacksonCodec` (with `jabet-jackson`), else `JavaSerializationCodec` | e.g. restrict the decoded types: `new JacksonCodec(mapper, type -> ...)` |
| `LlmClient` | `SpringAiLlmClient` on your `ChatClient` bean, or one built by Spring AI's `ChatClient.Builder` (with `spring.ai.chat.client.*` settings and customizers) | use another LLM library, or wrap the client (logging, a scripted LLM in tests) |
| `HumanChannel` | `InMemoryHumanChannel` | send questions to Slack, a web UI, ... |
| `jabetHealthIndicator` | `JabetHealthIndicator` (with `spring-boot-health`, e.g. through actuator): `DOWN` if the runtime is closed or the store is unreachable; active and stuck runs, trees and (with cluster metrics) orphaned runs / tasks as details; orphaned work never makes it `DOWN` | switch it off with `management.health.jabet.enabled=false` |

The `InMemoryHumanChannel` only collects the questions and notifications, nobody is notified. It
lets the application start and is useful in tests (inject it and answer with
`channel.approve(runtime, request, "alice")`). For real use, define your own channel; it gets the
run's `HumanConversation` with every request, and its integration answers with
`runtime.signal(request.runId(), HumanResponse.approve(request, user))`:

```java
@Bean
HumanChannel humanChannel(SlackClient slack) {
  return HumanChannels.routing()
      .on(SlackConversation.class, new SlackHumanChannel(slack)) // your TypedHumanChannel
      .build();
}
```

`JacksonCodec` uses its own `JsonMapper`, not the application's, so changing the JSON settings of
your HTTP API does not change how stored runs are read. Like everything else that is stored, it
must only read data from a trusted database (encoded values name the classes to load).

## Testing

With the in-memory defaults, a `@SpringBootTest` runs whole trees without infrastructure. Replace
the `LlmClient` with a scripted one, and answer questions through the `InMemoryHumanChannel`:

```java
@SpringBootTest
class IncidentInvestigationTest {

  @TestConfiguration
  static class FakeLlm {
    @Bean
    LlmClient llm() {
      return new ScriptedIncidentLlm(System.out::println);
    }
  }

  @Autowired JabetRuntime runtime;
  @Autowired InMemoryHumanChannel humans;

  @Test
  void findsRootCause() throws Exception {
    JabetRun<Investigation> run = runtime.start("incident-investigation", new Investigation("INC-7"));
    // wait until the question was sent, then:
    humans.approve(runtime, humans.requests().getLast(), "alice");
    assertThat(run.awaitResult().get(5, SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
  }
}
```

Set `jabet.postgres.enabled=false` to run such a test without a database even if a `DataSource`
is configured.
