package com.github.warmuuh.jabet.examples.incident.multipod;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.agentic.HumanNotification;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.examples.incident.IncidentInvestigationAgent;
import com.github.warmuuh.jabet.examples.incident.Investigation;
import com.github.warmuuh.jabet.examples.incident.demo.DemoTools;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.StoredRun;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** The incident investigation moving from one pod to another while it waits for the human (needs Docker). */
class MultiPodIncidentTest {

  private static final DemoDatabase DATABASE = new DemoDatabase();

  private final JabetCodec codec = new JacksonCodec();
  private final InMemoryHumanChannel humans = new InMemoryHumanChannel();
  private final IncidentPod podA = new IncidentPod("pod-a", DATABASE.dataSource(), codec, humans, line -> { });
  private final IncidentPod podB = new IncidentPod("pod-b", DATABASE.dataSource(), codec, humans, line -> { });

  @AfterEach
  void close() {
    podA.close();
    podB.close();
  }

  @AfterAll
  static void stopDatabase() {
    DATABASE.close();
  }

  @Test
  void anotherPodFinishesRunAfterRollingDeployment() throws Exception {
    // given: pod A started the run, which now waits for the human
    JabetRun<Investigation> runOnA = podA.runtime()
        .start(IncidentInvestigationAgent.TREE_NAME, new Investigation("INC-7", DemoTools.CONVERSATION));
    HumanRequest confirmation = awaitConfirmationRequest();

    // when: pod A shuts down, pod B takes over and receives the answer
    podA.close();
    JabetRun<Investigation> runOnB = podB.awaitRun(runOnA.id(), Duration.ofSeconds(10));
    humans.approve(podB.runtime(), confirmation, "alice");

    // then
    assertThatThrownBy(() -> runOnA.result().get(5, TimeUnit.SECONDS))
        .isInstanceOf(ExecutionException.class)
        .hasMessageContaining("handed over");
    assertThat(runOnB.result().get(20, TimeUnit.SECONDS)).isEqualTo(TickResult.SUCCESS);
    StoredRun stored = podB.store().load(runOnA.id()).orElseThrow();
    assertThat(stored.status()).isEqualTo(RunStatus.SUCCEEDED);
    Investigation investigation = codec.decodeBlackboard(stored.blackboard(), Investigation.class);
    assertThat(investigation.getDisproven())
        .containsExactly("checkout-db is overloaded (database metrics are normal)");
    assertThat(investigation.getRootCause().statement())
        .isEqualTo("deploy abc123 introduced a NullPointerException in checkout");
    assertThat(investigation.getConfirmedBy()).isEqualTo("alice");
    assertThat(investigation.getChat()).isNotEmpty(); // chat history survived the codec
    assertThat(investigation.getHumanConversation()).isEqualTo(DemoTools.CONVERSATION); // survived the codec
    // the question was asked once, and the result posted once (by pod B, the only one left)
    assertThat(humans.requests()).hasSize(1);
    assertThat(humans.notifications()).extracting(HumanNotification::message).containsExactly(
        "Root cause: deploy abc123 introduced a NullPointerException in checkout (confirmed by alice)");
  }

  private HumanRequest awaitConfirmationRequest() throws InterruptedException {
    for (int i = 0; i < 500; i++) {
      if (!humans.requests().isEmpty()) {
        return humans.requests().getFirst();
      }
      Thread.sleep(20);
    }
    throw new AssertionError("no confirmation request");
  }
}
