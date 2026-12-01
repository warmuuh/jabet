package com.github.warmuuh.jabet.agentic.springai;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import org.springframework.ai.chat.client.ChatClient;

/**
 * {@link LlmClient} on a Spring AI {@link ChatClient}, e.g. the auto-configured
 * {@code ChatClient.Builder} of Spring Boot: {@code new SpringAiLlmClient(builder.build())}.
 * Requires {@code org.springframework.ai:spring-ai-client-chat} on the classpath (optional
 * dependency of jabet-agentic). Structured output uses Spring AI's entity conversion.
 */
public final class SpringAiLlmClient implements LlmClient {

  private final ChatClient chatClient;
  private final Object[] tools;

  public SpringAiLlmClient(ChatClient chatClient) {
    this(chatClient, new Object[0]);
  }

  private SpringAiLlmClient(ChatClient chatClient, Object[] tools) {
    this.chatClient = chatClient;
    this.tools = tools.clone();
  }

  /** Tools are objects with Spring AI {@code @Tool} methods. */
  @Override
  public LlmClient withTools(Object... tools) {
    return new SpringAiLlmClient(chatClient, tools);
  }

  @Override
  public String complete(LlmPrompt prompt) {
    return request(prompt).call().content();
  }

  @Override
  public <T> T complete(LlmPrompt prompt, Class<T> type) {
    return request(prompt).call().entity(type);
  }

  private ChatClient.ChatClientRequestSpec request(LlmPrompt prompt) {
    ChatClient.ChatClientRequestSpec request = chatClient.prompt().user(prompt.user());
    if (prompt.system() != null) {
      request = request.system(prompt.system());
    }
    if (tools.length > 0) {
      request = request.tools(tools);
    }
    return request;
  }
}
