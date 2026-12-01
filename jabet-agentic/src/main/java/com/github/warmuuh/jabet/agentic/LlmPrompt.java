package com.github.warmuuh.jabet.agentic;

import java.util.Objects;

/**
 * A prompt for an {@link LlmClient}, together with the type the answer is converted to
 * ({@code String} for the plain text answer):
 * {@code LlmPrompt.of(SYSTEM, "Propose a root cause.").returning(Hypothesis.class)}.
 *
 * <p>It is the input of an async task, so it may be sent to another pod: keep everything the call
 * needs in here. The codec stores the answer type by its class name.
 *
 * @param system system prompt, may be null
 * @param user user prompt
 * @param type type of the answer; {@code String} for text, else structured output
 */
public record LlmPrompt<T>(String system, String user, Class<T> type) {

  public LlmPrompt {
    Objects.requireNonNull(user, "user");
    Objects.requireNonNull(type, "type");
  }

  /** A prompt without system prompt that asks for a text answer. */
  public static LlmPrompt<String> user(String user) {
    return new LlmPrompt<>(null, user, String.class);
  }

  /** A prompt that asks for a text answer. */
  public static LlmPrompt<String> of(String system, String user) {
    return new LlmPrompt<>(system, user, String.class);
  }

  /** A prompt that asks for an answer converted to {@code type}. */
  public static <T> LlmPrompt<T> of(String system, String user, Class<T> type) {
    return new LlmPrompt<>(system, user, type);
  }

  /** The same prompt asking for an answer converted to {@code type}. */
  public <R> LlmPrompt<R> returning(Class<R> type) {
    return new LlmPrompt<>(system, user, type);
  }

  /** Whether the prompt asks for the plain text answer. */
  public boolean isText() {
    return type == String.class;
  }
}
