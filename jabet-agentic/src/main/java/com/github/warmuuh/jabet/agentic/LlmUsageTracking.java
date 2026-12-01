package com.github.warmuuh.jabet.agentic;

/**
 * Implemented by blackboards that track the tokens their LLM calls use: every {@link Llm} fragment
 * adds the usage of its call (on the ticking thread, so it is persisted with the blackboard). Bound
 * the usage with {@link Llm#budget}.
 *
 * <pre>{@code
 * private LlmUsage llmUsage = LlmUsage.NONE;
 * public LlmUsage getLlmUsage() { return llmUsage; }
 * public void setLlmUsage(LlmUsage llmUsage) { this.llmUsage = llmUsage; }
 * }</pre>
 */
public interface LlmUsageTracking {

  LlmUsage getLlmUsage();

  void setLlmUsage(LlmUsage usage);

  /** Adds {@code usage} if the blackboard tracks usage. */
  static void record(Object blackboard, LlmUsage usage) {
    if (blackboard instanceof LlmUsageTracking tracking) {
      LlmUsage current = tracking.getLlmUsage();
      tracking.setLlmUsage(current == null ? usage : current.plus(usage));
    }
  }
}
