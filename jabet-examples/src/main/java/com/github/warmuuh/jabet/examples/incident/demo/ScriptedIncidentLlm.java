package com.github.warmuuh.jabet.examples.incident.demo;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.Verdict;
import com.github.warmuuh.jabet.examples.incident.Hypothesis;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * Stands in for a real LLM in the demo and tests: suspects the database first, then the deploy, and
 * judges by what the evidence in the prompt says. Replace it with {@code SpringAiLlmClient}.
 */
public final class ScriptedIncidentLlm implements LlmClient {

  private final List<LlmPrompt> prompts = new CopyOnWriteArrayList<>();
  private final Consumer<String> log;

  public ScriptedIncidentLlm(Consumer<String> log) {
    this.log = log;
  }

  @Override
  public String complete(LlmPrompt prompt) {
    throw new UnsupportedOperationException("the agent only uses structured output");
  }

  @Override
  public <T> T complete(LlmPrompt prompt, Class<T> type) {
    prompts.add(prompt);
    if (type == Hypothesis.class) {
      Hypothesis hypothesis = prompt.user().contains("Disproven so far: none")
          ? new Hypothesis("checkout-db is overloaded", "checkout")
          : new Hypothesis("deploy abc123 introduced a NullPointerException in checkout", "checkout");
      log.accept("LLM proposes: " + hypothesis.statement());
      return type.cast(hypothesis);
    }
    boolean proven = prompt.user().contains("Hypothesis: deploy abc123")
        && prompt.user().contains("NullPointerException since deploy abc123");
    Verdict verdict = new Verdict(proven, proven ? "logs show the exception right after the deploy"
        : "database metrics are normal");
    log.accept("LLM judges: " + (proven ? "proven" : "disproven") + " (" + verdict.reason() + ")");
    return type.cast(verdict);
  }

  /** All prompts sent so far, in order. */
  public List<LlmPrompt> prompts() {
    return List.copyOf(prompts);
  }
}
