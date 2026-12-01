package com.github.warmuuh.jabet.examples.incident.demo;

import com.anthropic.models.messages.OutputConfig;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.springai.SpringAiLlmClient;
import org.springframework.ai.anthropic.AnthropicChatModel;
import org.springframework.ai.anthropic.AnthropicChatOptions;
import org.springframework.ai.chat.client.ChatClient;

/**
 * A real model for the demo: Claude through Spring AI, wrapped in {@link SpringAiLlmClient}.
 * Spring AI reads the credentials from {@code ANTHROPIC_API_KEY} (or {@code ANTHROPIC_AUTH_TOKEN});
 * {@code JABET_DEMO_MODEL} overrides the model.
 */
public final class ClaudeLlm {

  public static final String DEFAULT_MODEL = "claude-opus-5-5";

  private ClaudeLlm() {
  }

  public static LlmClient create() {
    String model = System.getenv().getOrDefault("JABET_DEMO_MODEL", DEFAULT_MODEL);
    AnthropicChatModel chatModel = AnthropicChatModel.builder()
        .options(AnthropicChatOptions.builder()
            .model(model)
            .maxTokens(16000)
            .effort(OutputConfig.Effort.HIGH) // root-cause analysis is reasoning-heavy
            .build())
        .build();
    return new SpringAiLlmClient(ChatClient.create(chatModel));
  }

  /** Whether credentials for the Claude API are configured. */
  public static boolean configured() {
    return isSet("ANTHROPIC_API_KEY") || isSet("ANTHROPIC_AUTH_TOKEN");
  }

  private static boolean isSet(String variable) {
    String value = System.getenv(variable);
    return value != null && !value.isBlank();
  }
}
