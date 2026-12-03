package com.github.warmuuh.jabet.spring;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.HumanConversation;
import com.github.warmuuh.jabet.agentic.HumanNotification;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.springai.SpringAiLlmClient;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;

class JabetAgenticAutoConfigurationTest {

  /** Chat model that always answers with the same text. */
  private record FixedChatModel(String answer) implements ChatModel {
    @Override
    public ChatResponse call(Prompt prompt) {
      return new ChatResponse(List.of(new Generation(new AssistantMessage(answer))));
    }
  }

  /** Like Spring AI's model auto-configurations: no declared order, sorts after jabet's. */
  @AutoConfiguration
  static class ModelAutoConfiguration {
    @Bean
    ChatModel chatModel() {
      return new FixedChatModel("from the model auto-configuration");
    }
  }

  private final ApplicationContextRunner runner = new ApplicationContextRunner()
      .withConfiguration(AutoConfigurations.of(ChatClientAutoConfiguration.class,
          JabetAgenticAutoConfiguration.class));

  @Test
  void createsLlmClientOnSpringAiChatModel() {
    runner.withBean(ChatModel.class, () -> new FixedChatModel("probably the deploy"))
        .run(context -> {
          // when
          LlmClient llm = context.getBean(LlmClient.class);

          // then
          assertThat(llm).isInstanceOf(SpringAiLlmClient.class);
          assertThat(llm.complete(LlmPrompt.user("What happened?"))).isEqualTo("probably the deploy");
        });
  }

  @Test
  void seesChatModelOfLaterAutoConfiguration() {
    runner.withConfiguration(AutoConfigurations.of(ModelAutoConfiguration.class))
        .run(context -> assertThat(context.getBean(LlmClient.class)
            .complete(LlmPrompt.user("hi"))).isEqualTo("from the model auto-configuration"));
  }

  @Test
  void usesApplicationChatClient() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JabetAgenticAutoConfiguration.class))
        .withBean(ChatClient.class, () -> ChatClient.create(new FixedChatModel("from my client")))
        .run(context -> assertThat(context.getBean(LlmClient.class)
            .complete(LlmPrompt.user("hi"))).isEqualTo("from my client"));
  }

  @Test
  void noLlmClientWithoutChatModel() {
    runner.run(context -> assertThat(context).doesNotHaveBean(LlmClient.class));
  }

  @Test
  void noLlmClientWithoutSpringAi() {
    new ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(JabetAgenticAutoConfiguration.class))
        .withClassLoader(new FilteredClassLoader(ChatClient.class))
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(LlmClient.class));
  }

  @Test
  void backsOffIfApplicationDefinesLlmClient() {
    // given
    LlmClient custom = new SpringAiLlmClient(ChatClient.create(new FixedChatModel("custom")));

    runner.withBean(ChatModel.class, () -> new FixedChatModel("auto-configured"))
        .withBean(LlmClient.class, () -> custom)
        .run(context -> assertThat(context.getBean(LlmClient.class)).isSameAs(custom));
  }

  @Test
  void usesInMemoryHumanChannelByDefault() {
    runner.run(context -> assertThat(context.getBean(HumanChannel.class))
        .isInstanceOf(InMemoryHumanChannel.class));
  }

  @Test
  void backsOffIfApplicationDefinesHumanChannel() {
    // given
    HumanChannel slack = new HumanChannel() {
      @Override
      public HumanConversation send(HumanRequest request) {
        return request.conversation();
      }

      @Override
      public HumanConversation notify(HumanNotification notification) {
        return notification.conversation();
      }
    };

    runner.withBean(HumanChannel.class, () -> slack)
        .run(context -> assertThat(context.getBean(HumanChannel.class)).isSameAs(slack));
  }

  @Test
  void disabledWithoutJabetAgentic() {
    runner.withClassLoader(new FilteredClassLoader(LlmClient.class))
        .withBean(ChatModel.class, () -> new FixedChatModel("unused"))
        .run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(HumanChannel.class));
  }
}
