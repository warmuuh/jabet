package com.github.warmuuh.jabet.agentic;

/** Answer of an {@link LlmClient} together with the tokens the call used. */
public record LlmResult<T>(T value, LlmUsage usage) {

  public LlmResult {
    usage = usage == null ? LlmUsage.NONE : usage;
  }
}
