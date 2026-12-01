package com.github.warmuuh.jabet.agentic.springai;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.LlmResult;
import com.github.warmuuh.jabet.agentic.LlmUsage;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;

/**
 * {@link LlmClient} on a Spring AI {@link ChatClient}, e.g. the auto-configured
 * {@code ChatClient.Builder} of Spring Boot: {@code new SpringAiLlmClient(builder.build())}.
 * Requires {@code org.springframework.ai:spring-ai-client-chat} on the classpath (optional
 * dependency of jabet-agentic). Structured output uses Spring AI's entity conversion; token usage
 * comes from the response metadata (prompt and completion tokens, summed over tool-calling rounds
 * as far as the model reports them).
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
    return completeWithUsage(prompt).value();
  }

  @Override
  public <T> T complete(LlmPrompt prompt, Class<T> type) {
    return completeWithUsage(prompt, type).value();
  }

  @Override
  public LlmResult<String> completeWithUsage(LlmPrompt prompt) {
    ChatResponse response = request(prompt).call().chatResponse();
    String text = response == null || response.getResult() == null ? null
        : response.getResult().getOutput().getText();
    return new LlmResult<>(text, usage(response));
  }

  @Override
  public <T> LlmResult<T> completeWithUsage(LlmPrompt prompt, Class<T> type) {
    ResponseEntity<ChatResponse, T> response = request(prompt).call().responseEntity(type);
    return new LlmResult<>(response.entity(), usage(response.response()));
  }

  private static LlmUsage usage(ChatResponse response) {
    if (response == null || response.getMetadata() == null || response.getMetadata().getUsage() == null) {
      return LlmUsage.NONE;
    }
    Usage usage = response.getMetadata().getUsage();
    return new LlmUsage(orZero(usage.getPromptTokens()), orZero(usage.getCompletionTokens()));
  }

  private static long orZero(Integer tokens) {
    return tokens == null ? 0 : tokens;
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
