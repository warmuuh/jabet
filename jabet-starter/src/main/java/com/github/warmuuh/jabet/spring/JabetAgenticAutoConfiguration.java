package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.springai.SpringAiLlmClient;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigureOrder;
import org.springframework.boot.autoconfigure.condition.AnyNestedCondition;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;

/**
 * Beans for the {@code jabet-agentic} fragments: an {@link LlmClient} on Spring AI's chat client
 * (when Spring AI is on the classpath and a chat model is configured), and an
 * {@link InMemoryHumanChannel} unless the application provides a {@link HumanChannel}.
 *
 * <p>Ordered last: Spring AI's model auto-configurations (Anthropic, OpenAI, ...) declare no order,
 * and the {@link ChatModel} they define must be known when the conditions are evaluated.
 */
@AutoConfiguration(
    afterName = "org.springframework.ai.model.chat.client.autoconfigure.ChatClientAutoConfiguration")
@AutoConfigureOrder(Ordered.LOWEST_PRECEDENCE)
@ConditionalOnClass(LlmClient.class)
public class JabetAgenticAutoConfiguration {

  private static final Log log = LogFactory.getLog(JabetAgenticAutoConfiguration.class);

  /**
   * Keeps questions in memory only, so that an application starts without an integration; nobody
   * is notified. Define a {@link HumanChannel} bean (Slack, a web UI, ...) for real use.
   */
  @Bean
  @ConditionalOnMissingBean(HumanChannel.class)
  InMemoryHumanChannel jabetHumanChannel() {
    log.info("No HumanChannel bean defined, questions to humans are only kept in memory "
        + "(InMemoryHumanChannel)");
    return new InMemoryHumanChannel();
  }

  @Configuration(proxyBeanMethods = false)
  @ConditionalOnClass({ChatClient.class, SpringAiLlmClient.class})
  static class SpringAiConfiguration {

    /**
     * Uses the application's {@link ChatClient} if there is exactly one, else builds one with
     * Spring AI's auto-configured {@link ChatClient.Builder} (with its customizers and
     * {@code spring.ai.chat.client.*} settings), or directly on the {@link ChatModel}.
     */
    @Bean
    @ConditionalOnMissingBean(LlmClient.class)
    @Conditional(OnChatClientOrModel.class)
    SpringAiLlmClient jabetLlmClient(ObjectProvider<ChatClient> chatClient,
        ObjectProvider<ChatClient.Builder> chatClientBuilder, ObjectProvider<ChatModel> chatModel) {
      return new SpringAiLlmClient(chatClient.getIfUnique(() -> {
        ChatClient.Builder builder = chatClientBuilder.getIfUnique();
        return builder != null ? builder.build() : ChatClient.create(chatModel.getObject());
      }));
    }
  }

  /** A chat client builder alone is no evidence: Spring AI defines one even without a model. */
  static final class OnChatClientOrModel extends AnyNestedCondition {

    OnChatClientOrModel() {
      super(ConfigurationPhase.REGISTER_BEAN);
    }

    @ConditionalOnBean(ChatClient.class)
    static final class HasChatClient {
    }

    @ConditionalOnBean(ChatModel.class)
    static final class HasChatModel {
    }
  }
}
