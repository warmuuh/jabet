package com.github.warmuuh.jabet.examples.incident;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.Verdict;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The incident from the scenario: checkout errors after a deploy. The LLM first suspects the
 * database, which the evidence disproves, then the deploy, which the Kibana logs prove.
 */
class IncidentInvestigationAgentTest {

  private static final Incident INCIDENT =
      new Incident("INC-7", "Checkout error rate above 5%", "checkout", "#inc-7");

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final JabetRuntime runtime = new JabetRuntime(services, Duration.ofMinutes(1));
  private final InMemoryHumanChannel humans = new InMemoryHumanChannel();
  private final List<ChatPost> posts = new CopyOnWriteArrayList<>();
  private final List<LlmPrompt> prompts = new CopyOnWriteArrayList<>();
  private final CountDownLatch slowQueryStarted = new CountDownLatch(1);
  private final CountDownLatch slowQueryInterrupted = new CountDownLatch(1);

  @AfterEach
  void close() {
    runtime.close();
    executor.close();
  }

  @Test
  void findsRootCauseAfterDisprovingFirstHypothesis() throws Exception {
    // given
    Investigation investigation = new Investigation("INC-7");
    JabetRun<Investigation> run = start(tools(false), investigation);
    HumanRequest confirmation = awaitConfirmationRequest();

    // when
    humans.approve(runtime, confirmation, "alice");

    // then
    assertThat(run.result().get(10, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(confirmation.question()).isEqualTo("Root cause of Checkout error rate above 5%: "
        + "deploy abc123 introduced a NullPointerException in checkout. Confirm?");
    assertThat(investigation.getDisproven())
        .containsExactly("checkout-db is overloaded (database metrics are normal)");
    assertThat(investigation.getRootCause().statement())
        .isEqualTo("deploy abc123 introduced a NullPointerException in checkout");
    assertThat(investigation.getEvidence()).extracting(Evidence::source)
        .containsExactlyInAnyOrder("grafana", "honeycomb", "kibana", "github", "jira");
    assertThat(posts).containsExactly(new ChatPost("#inc-7",
        "Root cause: deploy abc123 introduced a NullPointerException in checkout (confirmed by alice)"));
    // the second proposal knew about the disproven hypothesis and the channel discussion
    assertThat(prompts.get(2).user())
        .contains("Disproven so far: checkout-db is overloaded")
        .contains("- bob: checkout is throwing 500s since 10:05");
  }

  @Test
  void stopsOnFalseAlarmAndCancelsRunningQueries() throws Exception {
    // given
    Investigation investigation = new Investigation("INC-7");
    JabetRun<Investigation> run = start(tools(true), investigation);
    assertThat(slowQueryStarted.await(10, TimeUnit.SECONDS)).isTrue();

    // when: someone writes in the incident channel
    runtime.signal(run.id(), new ChatMessage("carol", "False alarm, this is the chaos test"));

    // then
    assertThat(run.result().get(10, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.isAborted()).isTrue();
    assertThat(slowQueryInterrupted.await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(posts).containsExactly(new ChatPost("#inc-7", "Stopping the investigation: false alarm."));
    assertThat(humans.requests()).isEmpty();
  }

  @Test
  void failsWhenHumanRejectsRootCause() throws Exception {
    // given
    Investigation investigation = new Investigation("INC-7");
    JabetRun<Investigation> run = start(tools(false), investigation);

    // when
    humans.reject(runtime, awaitConfirmationRequest(), "alice", "deploy was rolled back already");

    // then
    assertThat(run.result().get(10, TimeUnit.SECONDS)).isEqualTo(TickResult.FAILURE);
    assertThat(posts).isEmpty();
  }

  private JabetRun<Investigation> start(Tools tools, Investigation investigation) {
    runtime.register(IncidentInvestigationAgent.TREE_NAME,
        IncidentInvestigationAgent.tree(services, scriptedLlm(), tools, humans), Investigation.class);
    return runtime.start(IncidentInvestigationAgent.TREE_NAME, investigation);
  }

  /** Suspects the database first, then the deploy; judges by what the evidence says. */
  private LlmClient scriptedLlm() {
    return new LlmClient() {
      @Override
      public String complete(LlmPrompt prompt) {
        throw new UnsupportedOperationException();
      }

      @Override
      public <T> T complete(LlmPrompt prompt, Class<T> type) {
        prompts.add(prompt);
        if (type == Hypothesis.class) {
          return type.cast(prompt.user().contains("Disproven so far: none")
              ? new Hypothesis("checkout-db is overloaded", "checkout")
              : new Hypothesis("deploy abc123 introduced a NullPointerException in checkout", "checkout"));
        }
        boolean proven = prompt.user().contains("Hypothesis: deploy abc123")
            && prompt.user().contains("NullPointerException since deploy abc123");
        return type.cast(new Verdict(proven, proven ? "logs show the exception right after the deploy"
            : "database metrics are normal"));
      }
    };
  }

  private Tools tools(boolean slowTraces) {
    return new Tools(
        new Tools.Grafana() {
          @Override
          public Incident incident(String incidentId) {
            return INCIDENT;
          }

          @Override
          public Evidence metrics(Hypothesis hypothesis) {
            return new Evidence("grafana", "checkout-db CPU at 35%, connections normal");
          }
        },
        hypothesis -> slowTraces ? slowQuery() : new Evidence("honeycomb", "p99 of /checkout at 2.3s"),
        hypothesis -> new Evidence("kibana", hypothesis.statement().contains("deploy")
            ? "NullPointerException since deploy abc123 at 10:02" : "no database errors"),
        hypothesis -> new Evidence("github", "deploy abc123 of checkout at 10:02"),
        hypothesis -> new Evidence("jira", "no related issues"),
        new Tools.IncidentChat() {
          @Override
          public List<ChatMessage> history(String channelId) {
            return List.of(new ChatMessage("bob", "checkout is throwing 500s since 10:05"));
          }

          @Override
          public void post(ChatPost post) {
            posts.add(post);
          }
        });
  }

  private Evidence slowQuery() {
    slowQueryStarted.countDown();
    try {
      Thread.sleep(Duration.ofSeconds(30));
      return new Evidence("honeycomb", "too late");
    } catch (InterruptedException e) {
      slowQueryInterrupted.countDown();
      throw new IllegalStateException("interrupted", e);
    }
  }

  private HumanRequest awaitConfirmationRequest() throws InterruptedException {
    await(() -> !humans.requests().isEmpty());
    return humans.requests().getFirst();
  }

  private static void await(BooleanSupplier condition) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (!condition.getAsBoolean()) {
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError("condition not met within 10 seconds");
      }
      Thread.sleep(5);
    }
  }
}
