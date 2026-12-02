package com.github.warmuuh.jabet.agentic.springai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.LlmResult;
import com.github.warmuuh.jabet.agentic.LlmUsage;
import com.github.warmuuh.jabet.core.TransientException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.retry.TransientAiException;
import org.springframework.ai.tool.annotation.Tool;

class SpringAiLlmClientTest {

  record Hypothesis(String cause, double confidence) {}

  /** Chat model that answers with a fixed text and records the prompts it got. */
  private static class FakeChatModel implements ChatModel {
    private final String answer;
    private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

    FakeChatModel(String answer) {
      this.answer = answer;
    }

    /** Like real tool-capable models; Spring AI only attaches tools to tool-calling options. */
    @Override
    public ChatOptions getOptions() {
      return ToolCallingChatOptions.builder().build();
    }

    @Override
    public ChatResponse call(Prompt prompt) {
      prompts.add(prompt);
      return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))),
          ChatResponseMetadata.builder().usage(new DefaultUsage(120, 30)).build());
    }
  }

  @Test
  void returnsTextAnswer() {
    // given
    FakeChatModel model = new FakeChatModel("probably the deploy");
    SpringAiLlmClient client = new SpringAiLlmClient(ChatClient.create(model));

    // when
    String answer = client.complete(LlmPrompt.of("You investigate incidents.", "What happened?"));

    // then
    assertThat(answer).isEqualTo("probably the deploy");
    List<Message> messages = model.prompts.getFirst().getInstructions();
    assertThat(messages).extracting(Message::getMessageType)
        .containsExactly(MessageType.SYSTEM, MessageType.USER);
    assertThat(messages).extracting(Message::getText)
        .containsExactly("You investigate incidents.", "What happened?");
  }

  @Test
  void reportsTransientSpringAiErrorAsTransient() {
    // given: a model that is rate limited
    ChatModel model = new FakeChatModel("unused") {
      @Override
      public ChatResponse call(Prompt prompt) {
        throw new TransientAiException("429 Too Many Requests");
      }
    };
    SpringAiLlmClient client = new SpringAiLlmClient(ChatClient.create(model));

    // when / then
    assertThatThrownBy(() -> client.complete(LlmPrompt.user("hi")))
        .isInstanceOf(TransientException.class)
        .hasMessageContaining("429")
        .hasCauseInstanceOf(TransientAiException.class);
  }

  @Test
  void omitsMissingSystemPrompt() {
    // given
    FakeChatModel model = new FakeChatModel("ok");
    SpringAiLlmClient client = new SpringAiLlmClient(ChatClient.create(model));

    // when
    client.complete(LlmPrompt.user("hi"));

    // then
    assertThat(model.prompts.getFirst().getInstructions()).extracting(Message::getMessageType)
        .containsExactly(MessageType.USER);
  }

  /** Tool as Spring AI expects it. */
  static final class IncidentTools {
    @Tool(description = "Error rate of a service in the last hour")
    double errorRate(String service) {
      return 0.12;
    }
  }

  @Test
  void registersToolsWithRequest() {
    // given
    FakeChatModel model = new FakeChatModel("done");
    LlmClient client = new SpringAiLlmClient(ChatClient.create(model)).withTools(new IncidentTools());

    // when
    client.complete(LlmPrompt.user("Investigate checkout"));

    // then
    assertThat(model.prompts.getFirst().getOptions())
        .isInstanceOfSatisfying(ToolCallingChatOptions.class, options ->
            assertThat(options.getToolCallbacks())
                .extracting(callback -> callback.getToolDefinition().name())
                .containsExactly("errorRate"));
  }

  @Test
  void convertsStructuredAnswer() {
    // given
    FakeChatModel model = new FakeChatModel("{\"cause\": \"bad deploy\", \"confidence\": 0.8}");
    SpringAiLlmClient client = new SpringAiLlmClient(ChatClient.create(model));

    // when
    Hypothesis hypothesis = client.complete(LlmPrompt.user("Propose a cause").returning(Hypothesis.class));

    // then
    assertThat(hypothesis).isEqualTo(new Hypothesis("bad deploy", 0.8));
  }

  @Test
  void reportsTokenUsage() {
    // given
    FakeChatModel model = new FakeChatModel("{\"cause\": \"bad deploy\", \"confidence\": 0.8}");
    SpringAiLlmClient client = new SpringAiLlmClient(ChatClient.create(model));

    // when
    LlmResult<Hypothesis> structured = client.completeWithUsage(
        LlmPrompt.user("Propose a cause").returning(Hypothesis.class));
    LlmResult<String> text = client.completeWithUsage(LlmPrompt.user("Propose a cause"));

    // then
    assertThat(structured).isEqualTo(new LlmResult<>(new Hypothesis("bad deploy", 0.8), new LlmUsage(120, 30)));
    assertThat(text.usage()).isEqualTo(new LlmUsage(120, 30));
    assertThat(text.value()).contains("bad deploy");
  }
}
