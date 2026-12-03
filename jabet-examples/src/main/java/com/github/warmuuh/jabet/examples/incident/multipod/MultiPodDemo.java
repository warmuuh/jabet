package com.github.warmuuh.jabet.examples.incident.multipod;

import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.examples.incident.IncidentInvestigationAgent;
import com.github.warmuuh.jabet.examples.incident.Investigation;
import com.github.warmuuh.jabet.examples.incident.demo.DemoTools;
import com.github.warmuuh.jabet.jackson.JacksonCodec;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.spi.JabetCodec;
import java.time.Duration;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The incident investigation on two pods sharing a Postgres database (started with Testcontainers,
 * so Docker must be running):
 * <pre>
 * mvn -q install -DskipTests
 * mvn -q -pl jabet-examples exec:java -Dexec.mainClass=com.github.warmuuh.jabet.examples.incident.multipod.MultiPodDemo
 * </pre>
 * <ol>
 *   <li>pod-a starts the run; its tasks (LLM calls, tool queries) are picked up by the workers of
 *       both pods, the log shows which pod ran what;</li>
 *   <li>while the run waits for the human, pod-a is shut down (rolling deployment): it saves the
 *       run and releases its lease;</li>
 *   <li>pod-b takes the run over from the database, the human's answer arrives on pod-b, and pod-b
 *       finishes the run. The question is not asked again: the run's state moved with it.</li>
 * </ol>
 * If pod-a crashed instead, pod-b would take over the same way once the lease expired.
 */
public final class MultiPodDemo {

  private MultiPodDemo() {
  }

  public static void main(String[] args) throws Exception {
    Consumer<String> log = line ->
        System.out.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + "  " + line);
    JabetCodec codec = new JacksonCodec();
    InMemoryHumanChannel humans = new InMemoryHumanChannel(); // stands in for Slack, reachable from every pod

    log.accept("Starting Postgres...");
    try (DemoDatabase database = new DemoDatabase();
         IncidentPod podA = new IncidentPod("pod-a", database.dataSource(), codec, humans, log);
         IncidentPod podB = new IncidentPod("pod-b", database.dataSource(), codec, humans, log)) {

      JabetRun<Investigation> run = podA.runtime()
          .start(IncidentInvestigationAgent.TREE_NAME, new Investigation("INC-7", DemoTools.CONVERSATION));
      log.accept("pod-a started run " + run.id().id());

      HumanRequest confirmation = awaitConfirmation(humans);
      log.accept("Human asked: " + confirmation.question());

      log.accept("pod-a shuts down (rolling deployment), the run waits in the database");
      podA.close();
      JabetRun<Investigation> runOnB = podB.awaitRun(run.id(), Duration.ofSeconds(30));
      log.accept("pod-b took over run " + run.id().id());

      log.accept("Human: alice approves, the answer arrives on pod-b");
      humans.approve(podB.runtime(), confirmation, "alice");

      TickResult result = runOnB.result().get(30, TimeUnit.SECONDS);
      Investigation investigation = codec.decodeBlackboard(
          podB.store().load(run.id()).orElseThrow().blackboard(), Investigation.class);
      log.accept("Run finished on pod-b with " + result);
      log.accept("Disproven: " + investigation.getDisproven());
      log.accept("Root cause: " + investigation.getRootCause().statement()
          + ", confirmed by " + investigation.getConfirmedBy());
    }
  }

  private static HumanRequest awaitConfirmation(InMemoryHumanChannel humans) throws InterruptedException {
    long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
    while (humans.requests().isEmpty()) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("no confirmation request within 30 seconds");
      }
      Thread.sleep(10);
    }
    return humans.requests().getFirst();
  }
}
