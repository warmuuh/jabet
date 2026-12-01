package com.github.warmuuh.jabet.agentic;

/**
 * Minimal LLM abstraction used by the {@link Llm} fragments. Implementations: {@code
 * springai.SpringAiLlmClient}, or your own. Calls run as task work, i.e. outside the tick and
 * possibly on another pod; they can be cancelled by interrupting the thread.
 */
public interface LlmClient {

  /** Returns the model's text answer. */
  String complete(LlmPrompt prompt);

  /** Returns the model's answer converted to {@code type} (structured output). */
  <T> T complete(LlmPrompt prompt, Class<T> type);
}
