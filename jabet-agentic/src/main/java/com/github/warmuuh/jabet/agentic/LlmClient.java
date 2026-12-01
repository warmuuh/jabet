package com.github.warmuuh.jabet.agentic;

/**
 * Minimal LLM abstraction used by the {@link Llm} fragments. Implementations: {@code
 * springai.SpringAiLlmClient}, or your own. Calls run as task work, i.e. outside the tick and
 * possibly on another pod; they can be cancelled by interrupting the thread.
 */
public interface LlmClient {

  /**
   * Returns the model's answer as the prompt's {@link LlmPrompt#type() type}: the text answer if
   * the prompt {@link LlmPrompt#isText() asks for text}, else structured output.
   */
  <T> T complete(LlmPrompt<T> prompt);

  /**
   * Like {@link #complete}, with the tokens the call used. The {@link Llm} fragments call this; the
   * default reports {@link LlmUsage#NONE}.
   */
  default <T> LlmResult<T> completeWithUsage(LlmPrompt<T> prompt) {
    return new LlmResult<>(complete(prompt), LlmUsage.NONE);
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
