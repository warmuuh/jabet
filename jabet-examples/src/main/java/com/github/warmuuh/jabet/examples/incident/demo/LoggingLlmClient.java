package com.github.warmuuh.jabet.examples.incident.demo;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.LlmResult;
import com.github.warmuuh.jabet.agentic.Verdict;
import com.github.warmuuh.jabet.examples.incident.Hypothesis;
import java.util.function.Consumer;

/** Logs what a real model proposes and judges, like {@link ScriptedIncidentLlm} does. */
final class LoggingLlmClient implements LlmClient {

  private final LlmClient delegate;
  private final Consumer<String> log;

  LoggingLlmClient(LlmClient delegate, Consumer<String> log) {
    this.delegate = delegate;
    this.log = log;
  }

  @Override
  public String complete(LlmPrompt prompt) {
    return completeWithUsage(prompt).value();
  }

  @Override
  public <T> T complete(LlmPrompt prompt, Class<T> type) {
    return completeWithUsage(prompt, type).value();
  }

  @Override
  public LlmResult<String> completeWithUsage(LlmPrompt prompt) {
    return logged(delegate.completeWithUsage(prompt));
  }

  @Override
  public <T> LlmResult<T> completeWithUsage(LlmPrompt prompt, Class<T> type) {
    return logged(delegate.completeWithUsage(prompt, type));
  }

  private <T> LlmResult<T> logged(LlmResult<T> result) {
    String tokens = " [" + result.usage().totalTokens() + " tokens]";
    switch (result.value()) {
      case Hypothesis hypothesis -> log.accept("LLM proposes: " + hypothesis.statement() + tokens);
      case Verdict verdict -> log.accept("LLM judges: " + (verdict.holds() ? "proven" : "disproven")
          + " (" + verdict.reason() + ")" + tokens);
      case null, default -> log.accept("LLM answers: " + result.value() + tokens);
    }
    return result;
  }
}
