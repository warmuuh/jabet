package com.github.warmuuh.jabet.agentic;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Function;

/** Test client: answers with a function of the prompt and records all prompts. */
final class ScriptedLlmClient implements LlmClient {

  private final Function<LlmPrompt, Object> answer;
  private final List<LlmPrompt> prompts = new CopyOnWriteArrayList<>();
  private final List<Object> tools = new CopyOnWriteArrayList<>();

  ScriptedLlmClient(Function<LlmPrompt, Object> answer) {
    this.answer = answer;
  }

  @Override
  public String complete(LlmPrompt prompt) {
    prompts.add(prompt);
    return (String) answer.apply(prompt);
  }

  @Override
  public <T> T complete(LlmPrompt prompt, Class<T> type) {
    prompts.add(prompt);
    return type.cast(answer.apply(prompt));
  }

  @Override
  public LlmClient withTools(Object... tools) {
    this.tools.addAll(List.of(tools));
    return this;
  }

  List<Object> tools() {
    return List.copyOf(tools);
  }

  List<LlmPrompt> prompts() {
    return List.copyOf(prompts);
  }
}
