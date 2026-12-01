package com.github.warmuuh.jabet.agentic.springai;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.annotation.Tool;

class SpringAiLlmClientTest {

  record Hypothesis(String cause, double confidence) {}

  /** Chat model that answers with a fixed text and records the prompts it got. */
  private static final class FakeChatModel implements ChatModel {
    private final String answer;
    private final List<Prompt> prompts = new CopyOnWriteArrayList<>();

    private FakeChatModel(String answer) {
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
      return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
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
    Hypothesis hypothesis = client.complete(LlmPrompt.user("Propose a cause"), Hypothesis.class);

    // then
    assertThat(hypothesis).isEqualTo(new Hypothesis("bad deploy", 0.8));
  }
}
