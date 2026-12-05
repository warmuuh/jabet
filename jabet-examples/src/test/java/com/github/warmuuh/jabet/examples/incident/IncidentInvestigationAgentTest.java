package com.github.warmuuh.jabet.examples.incident;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.HumanNotification;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.examples.incident.demo.DemoTools;
import com.github.warmuuh.jabet.examples.incident.demo.ScriptedIncidentLlm;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.RunStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The incident from the scenario: checkout errors after a deploy. The LLM first suspects the
 * database, which the evidence disproves, then the deploy, which the Kibana logs prove.
 */
class IncidentInvestigationAgentTest {

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final JabetRuntime runtime = new JabetRuntime(services, Duration.ofMinutes(1));
  private final InMemoryHumanChannel humans = new InMemoryHumanChannel();
  private final ScriptedIncidentLlm llm = new ScriptedIncidentLlm(line -> { });

  @AfterEach
  void close() {
    runtime.close();
    executor.close();
  }

  @Test
  void findsRootCauseAfterDisprovingFirstHypothesis() throws Exception {
    // given
    DemoTools demo = new DemoTools(false, line -> { });
    Investigation investigation = new Investigation("INC-7", DemoTools.CONVERSATION);
    JabetRun<Investigation> run = start(demo, investigation);
    HumanRequest confirmation = awaitConfirmationRequest();

    // when
    humans.approve(runtime, confirmation, "alice");

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(confirmation.question()).isEqualTo("Root cause of Checkout error rate above 5%: "
        + "deploy abc123 introduced a NullPointerException in checkout. Confirm?");
    assertThat(investigation.getDisproven())
        .containsExactly("checkout-db is overloaded (database metrics are normal)");
    assertThat(investigation.getRootCause().statement())
        .isEqualTo("deploy abc123 introduced a NullPointerException in checkout");
    assertThat(investigation.getEvidence()).extracting(Evidence::source)
        .containsExactlyInAnyOrder("grafana", "honeycomb", "kibana", "github", "jira");
    assertThat(postedMessages()).containsExactly(
        "Root cause: deploy abc123 introduced a NullPointerException in checkout (confirmed by alice)");
    // the second proposal knew about the disproven hypothesis and the channel discussion
    assertThat(llm.prompts().get(2).user())
        .contains("Disproven so far: checkout-db is overloaded")
        .contains("- bob: checkout is throwing 500s since 10:05");
  }

  @Test
  void stopsOnFalseAlarmAndCancelsRunningQueries() throws Exception {
    // given
    DemoTools demo = new DemoTools(true, line -> { });
    Investigation investigation = new Investigation("INC-7", DemoTools.CONVERSATION);
    JabetRun<Investigation> run = start(demo, investigation);
    assertThat(demo.slowQueryStarted().await(10, TimeUnit.SECONDS)).isTrue();

    // when: someone writes in the incident channel
    runtime.signal(run.id(), new ChatMessage("carol", "False alarm, this is the chaos test"));

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(investigation.isAborted()).isTrue();
    assertThat(demo.slowQueryInterrupted().await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(postedMessages()).containsExactly(
        "Stopping the investigation: false alarm.");
    assertThat(humans.requests()).isEmpty();
  }

  @Test
  void failsWhenHumanRejectsRootCause() throws Exception {
    // given
    DemoTools demo = new DemoTools(false, line -> { });
    JabetRun<Investigation> run = start(demo, new Investigation("INC-7", DemoTools.CONVERSATION));

    // when
    humans.reject(runtime, awaitConfirmationRequest(), "alice", "deploy was rolled back already");

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.FAILED);
    assertThat(postedMessages()).isEmpty();
  }

  private JabetRun<Investigation> start(DemoTools demo, Investigation investigation) {
    runtime.register(IncidentInvestigationAgent.TREE_NAME,
        IncidentInvestigationAgent.tree(services, llm, demo.tools(), humans), Investigation.class);
    return runtime.start(IncidentInvestigationAgent.TREE_NAME, investigation);
  }

  private HumanRequest awaitConfirmationRequest() throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (humans.requests().isEmpty()) {
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError("no confirmation request within 10 seconds");
      }
      Thread.sleep(5);
    }
    return humans.requests().getFirst();
  }

  /** What the agent posted to its conversation (all of it went to the incident's channel). */
  private List<String> postedMessages() {
    assertThat(humans.notifications()).allSatisfy(notification ->
        assertThat(notification.conversation()).isEqualTo(DemoTools.CONVERSATION));
    return humans.notifications().stream().map(HumanNotification::message).toList();
  }
}
