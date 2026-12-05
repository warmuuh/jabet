package com.github.warmuuh.jabet.examples.incident.demo;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.examples.incident.ChatMessage;
import com.github.warmuuh.jabet.examples.incident.IncidentInvestigationAgent;
import com.github.warmuuh.jabet.examples.incident.Investigation;
import com.github.warmuuh.jabet.runtime.FinishedRun;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.time.Duration;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Runs the incident investigation with fake tools and a scripted LLM and prints what happens:
 * <pre>
 * mvn -q -pl jabet-examples -am install -DskipTests
 * mvn -q -pl jabet-examples exec:java                         # finds the root cause
 * mvn -q -pl jabet-examples exec:java -Dexec.args=false-alarm # aborted by a chat message
 * mvn -q -pl jabet-examples exec:java -Dexec.args=claude      # with Claude instead of the script
 * </pre>
 * The human confirmation is answered automatically. With {@code claude}, the agent's LLM calls go
 * to Claude through {@code SpringAiLlmClient} ({@link ClaudeLlm}; needs {@code ANTHROPIC_API_KEY},
 * {@code JABET_DEMO_MODEL} overrides the model); the tools stay fake, so the model investigates
 * the same staged incident. It may then take other turns than the script.
 */
public final class IncidentInvestigationDemo {

  private IncidentInvestigationDemo() {
  }

  public static void main(String[] args) throws Exception {
    List<String> options = List.of(args);
    boolean falseAlarm = options.contains("false-alarm");
    boolean claude = options.contains("claude");
    if (claude && !ClaudeLlm.configured()) {
      System.err.println("Set ANTHROPIC_API_KEY (or ANTHROPIC_AUTH_TOKEN) to run the demo with Claude.");
      System.exit(1);
    }
    Consumer<String> log = line ->
        System.out.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + "  " + line);
    LlmClient llm = claude ? new LoggingLlmClient(ClaudeLlm.create(), log) : new ScriptedIncidentLlm(log);
    Duration patience = claude ? Duration.ofMinutes(10) : Duration.ofSeconds(30);

    DemoTools demoTools = new DemoTools(falseAlarm, log);
    InMemoryHumanChannel humans = new InMemoryHumanChannel();
    try (InMemoryTaskExecutor executor = new InMemoryTaskExecutor()) {
      JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
      JabetNode<Investigation, ?> tree = IncidentInvestigationAgent.tree(services, llm,
          demoTools.tools(), new LoggingHumanChannel(humans, log));
      System.out.println(JabetTrees.render(tree));

      try (JabetRuntime runtime = new JabetRuntime(services)) {
        runtime.register(IncidentInvestigationAgent.TREE_NAME, tree, Investigation.class);
        Investigation investigation = new Investigation("INC-7", DemoTools.CONVERSATION);
        JabetRun<Investigation> run = runtime.start(IncidentInvestigationAgent.TREE_NAME, investigation);

        if (falseAlarm) {
          demoTools.slowQueryStarted().await(10, TimeUnit.SECONDS);
          log.accept("Chat: carol writes \"False alarm, this is the chaos test\"");
          runtime.signal(run.id(), new ChatMessage("carol", "False alarm, this is the chaos test"));
        } else {
          Optional<HumanRequest> confirmation = awaitConfirmation(humans, run, patience);
          if (confirmation.isPresent()) {
            log.accept("Human asked: " + confirmation.get().question());
            log.accept("Human: alice approves");
            humans.approve(runtime, confirmation.get(), "alice");
          }
        }

        FinishedRun<Investigation> finished = run.awaitResult().get(patience.toSeconds(), TimeUnit.SECONDS);
        log.accept("Run finished with " + finished.status());
        log.accept("Disproven: " + investigation.getDisproven());
        log.accept("Root cause: " + (investigation.getRootCause() == null ? "-"
            : investigation.getRootCause().statement()) + ", aborted: " + investigation.isAborted());
        log.accept("LLM tokens: " + investigation.getLlmUsage().totalTokens());
      }
    }
  }

  /** The confirmation request, or empty if the run finished without asking (no root cause found). */
  private static Optional<HumanRequest> awaitConfirmation(InMemoryHumanChannel humans,
      JabetRun<Investigation> run, Duration patience) throws InterruptedException {
    long deadline = System.nanoTime() + patience.toNanos();
    while (humans.requests().isEmpty()) {
      if (run.awaitResult().isDone()) {
        return Optional.empty();
      }
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("no confirmation request within " + patience);
      }
      Thread.sleep(10);
    }
    return Optional.of(humans.requests().getFirst());
  }
}
