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
   * Like {@link #complete(LlmPrompt)}, with the tokens the call used. The {@link Llm} fragments call
   * this; the default reports {@link LlmUsage#NONE}.
   */
  default LlmResult<String> completeWithUsage(LlmPrompt prompt) {
    return new LlmResult<>(complete(prompt), LlmUsage.NONE);
  }

  /** Like {@link #complete(LlmPrompt, Class)}, with the tokens the call used. */
  default <T> LlmResult<T> completeWithUsage(LlmPrompt prompt, Class<T> type) {
    return new LlmResult<>(complete(prompt, type), LlmUsage.NONE);
  }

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
