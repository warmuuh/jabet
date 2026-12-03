package com.github.warmuuh.jabet.examples.incident;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.examples.incident.PhasedInvestigation.Phase;
import com.github.warmuuh.jabet.examples.incident.demo.DemoTools;
import com.github.warmuuh.jabet.examples.incident.demo.ScriptedIncidentLlm;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The scenario of {@link IncidentInvestigationAgentTest}, run by the state machine variant. */
class IncidentStateMachineAgentTest {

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
    PhasedInvestigation investigation = new PhasedInvestigation("INC-7");
    JabetRun<PhasedInvestigation> run = start(demo, investigation);

    // when
    humans.approve(runtime, awaitConfirmationRequest(), "alice");

    // then
    assertThat(run.result().get(10, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.getPhase()).isEqualTo(Phase.RESOLVED);
    assertThat(investigation.getDisproven())
        .containsExactly("checkout-db is overloaded (database metrics are normal)");
    assertThat(demo.posts()).containsExactly(new ChatPost("#inc-7",
        "Root cause: deploy abc123 introduced a NullPointerException in checkout (confirmed by alice)"));
  }

  @Test
  void escalatesWhenHumanRejectsRootCause() throws Exception {
    // given
    DemoTools demo = new DemoTools(false, line -> { });
    PhasedInvestigation investigation = new PhasedInvestigation("INC-7");
    JabetRun<PhasedInvestigation> run = start(demo, investigation);

    // when
    humans.reject(runtime, awaitConfirmationRequest(), "alice", "deploy was rolled back already");

    // then
    assertThat(run.result().get(10, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.getPhase()).isEqualTo(Phase.ESCALATED);
    assertThat(demo.posts()).containsExactly(new ChatPost("#inc-7",
        "No confirmed root cause, paging the on-call engineer. Disproven: "
            + "checkout-db is overloaded (database metrics are normal)"));
  }

  @Test
  void stopsOnFalseAlarmAndCancelsRunningQueries() throws Exception {
    // given
    DemoTools demo = new DemoTools(true, line -> { });
    PhasedInvestigation investigation = new PhasedInvestigation("INC-7");
    JabetRun<PhasedInvestigation> run = start(demo, investigation);
    assertThat(demo.slowQueryStarted().await(10, TimeUnit.SECONDS)).isTrue();

    // when
    runtime.signal(run.id(), new ChatMessage("carol", "False alarm, this is the chaos test"));

    // then
    assertThat(run.result().get(10, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.getPhase()).isEqualTo(Phase.STOPPED);
    assertThat(investigation.isAborted()).isTrue();
    assertThat(demo.slowQueryInterrupted().await(10, TimeUnit.SECONDS)).isTrue();
    assertThat(demo.posts()).containsExactly(
        new ChatPost("#inc-7", "Stopping the investigation: false alarm."));
    assertThat(humans.requests()).isEmpty();
  }

  @Test
  void rendersPhasesAsMermaidDiagram() {
    // given
    DemoTools demo = new DemoTools(false, line -> { });

    // when
    String mermaid = IncidentStateMachineAgent.machine(llm, demo.tools(), humans).toMermaid();

    // then
    assertThat(mermaid.lines()).contains(
        "    [*] --> LOAD",
        "    EVALUATE --> CONFIRM : proven",
        "    EVALUATE --> HYPOTHESIZE : hypotheses left",
        "    EVALUATE --> ESCALATE : else",
        "    CONFIRM --> ESCALATE : failure",
        "    REPORT --> FALSE_ALARM : false alarm",
        "    RESOLVED --> [*]");
  }

  private JabetRun<PhasedInvestigation> start(DemoTools demo, PhasedInvestigation investigation) {
    runtime.register(IncidentStateMachineAgent.TREE_NAME,
        IncidentStateMachineAgent.tree(services, llm, demo.tools(), humans), PhasedInvestigation.class);
    return runtime.start(IncidentStateMachineAgent.TREE_NAME, investigation);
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
}
