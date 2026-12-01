package com.github.warmuuh.jabet.agentic;

/**
 * Tokens used by LLM calls, as reported by the {@link LlmClient}; {@link #NONE} if the client
 * doesn't report usage.
 */
public record LlmUsage(long inputTokens, long outputTokens) {

  public static final LlmUsage NONE = new LlmUsage(0, 0);

  public LlmUsage plus(LlmUsage other) {
    return new LlmUsage(inputTokens + other.inputTokens, outputTokens + other.outputTokens);
  }

  public long totalTokens() {
    return inputTokens + outputTokens;
  }
}
