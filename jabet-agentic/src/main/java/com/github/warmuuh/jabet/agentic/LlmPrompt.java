package com.github.warmuuh.jabet.agentic;

/**
 * A prompt for an {@link LlmClient}. It is the input of an async task, so it may be sent to another
 * pod: keep everything the call needs in here.
 *
 * @param system system prompt, may be null
 * @param user user prompt
 */
public record LlmPrompt(String system, String user) {

  public static LlmPrompt user(String user) {
    return new LlmPrompt(null, user);
  }

  public static LlmPrompt of(String system, String user) {
    return new LlmPrompt(system, user);
  }
}
