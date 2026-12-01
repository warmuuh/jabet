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

  /**
   * A client that lets the model call the given tools before it answers (the tool-calling loop runs
   * inside the client). What a tool object is depends on the implementation, e.g. objects with
   * Spring AI {@code @Tool} methods.
   *
   * @throws UnsupportedOperationException if the client doesn't support tools
   */
  default LlmClient withTools(Object... tools) {
    throw new UnsupportedOperationException(getClass().getSimpleName() + " does not support tools");
  }
}
