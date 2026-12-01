package com.github.warmuuh.jabet.examples.incident.demo;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.examples.incident.ChatMessage;
import com.github.warmuuh.jabet.examples.incident.IncidentInvestigationAgent;
import com.github.warmuuh.jabet.examples.incident.Investigation;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.time.Duration;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs the incident investigation with fake tools and a scripted LLM and prints what happens:
 * <pre>
 * mvn -q -pl jabet-examples -am install -DskipTests
 * mvn -q -pl jabet-examples exec:java                         # finds the root cause
 * mvn -q -pl jabet-examples exec:java -Dexec.args=false-alarm # aborted by a chat message
 * </pre>
 * The human confirmation is answered automatically. To use a real model, replace the
 * {@link ScriptedIncidentLlm} with {@code new SpringAiLlmClient(chatClient)}.
 */
public final class IncidentInvestigationDemo {

  private IncidentInvestigationDemo() {
  }

  public static void main(String[] args) throws Exception {
    boolean falseAlarm = args.length > 0 && args[0].equals("false-alarm");
    Consumer<String> log = line ->
        System.out.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + "  " + line);

    DemoTools demoTools = new DemoTools(falseAlarm, log);
    InMemoryHumanChannel humans = new InMemoryHumanChannel();
    try (InMemoryTaskExecutor executor = new InMemoryTaskExecutor()) {
      JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
      JabetNode<Investigation, ?> tree = IncidentInvestigationAgent.tree(services,
          new ScriptedIncidentLlm(log), demoTools.tools(), humans);
      System.out.println(JabetTrees.render(tree));

      try (JabetRuntime runtime = new JabetRuntime(services)) {
        runtime.register(IncidentInvestigationAgent.TREE_NAME, tree, Investigation.class);
        Investigation investigation = new Investigation("INC-7");
        JabetRun<Investigation> run = runtime.start(IncidentInvestigationAgent.TREE_NAME, investigation);

        if (falseAlarm) {
          demoTools.slowQueryStarted().await(10, TimeUnit.SECONDS);
          log.accept("Chat: carol writes \"False alarm, this is the chaos test\"");
          runtime.signal(run.id(), new ChatMessage("carol", "False alarm, this is the chaos test"));
        } else {
          HumanRequest confirmation = awaitConfirmation(humans);
          log.accept("Human asked: " + confirmation.question());
          log.accept("Human: alice approves");
          humans.approve(runtime, confirmation, "alice");
        }

        TickResult result = run.result().get(30, TimeUnit.SECONDS);
        log.accept("Run finished with " + result);
        log.accept("Disproven: " + investigation.getDisproven());
        log.accept("Root cause: " + (investigation.getRootCause() == null ? "-"
            : investigation.getRootCause().statement()) + ", aborted: " + investigation.isAborted());
      }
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
