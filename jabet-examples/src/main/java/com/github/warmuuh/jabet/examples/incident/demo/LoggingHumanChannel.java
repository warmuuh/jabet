package com.github.warmuuh.jabet.examples.incident.demo;

import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.HumanConversation;
import com.github.warmuuh.jabet.agentic.HumanNotification;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryConversation;
import java.util.function.Consumer;

/** Logs what the agent posts, then hands it to {@code delegate} (e.g. an in-memory channel). */
public record LoggingHumanChannel(HumanChannel delegate, Consumer<String> log) implements HumanChannel {

  @Override
  public HumanConversation send(HumanRequest request) {
    return delegate.send(request);
  }

  @Override
  public HumanConversation notify(HumanNotification notification) {
    String to = notification.conversation() instanceof InMemoryConversation chat
        ? chat.name() : String.valueOf(notification.conversation());
    log.accept("Chat: posted to " + to + ": " + notification.message());
    return delegate.notify(notification);
  }
}
