package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.exception.JabetException;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * A {@link HumanChannel} that sends every request to the channel registered for the type of its
 * {@link HumanConversation}, so one tree can talk over different transports in different runs:
 *
 * <pre>{@code
 * HumanChannel humans = HumanChannels.routing()
 *     .on(SlackConversation.class, new SlackHumanChannel(slack))
 *     .on(WebConversation.class, new WebHumanChannel(...))
 *     .build();
 * }</pre>
 *
 * A conversation is routed to the channel of its class, otherwise to the first registered type it
 * is assignable to. A conversation without a channel fails the request (and the node).
 */
public final class HumanChannels implements HumanChannel {

  private final Map<Class<? extends HumanConversation>, TypedHumanChannel<?>> channels;

  /** In registration order. */
  private HumanChannels(Map<Class<? extends HumanConversation>, TypedHumanChannel<?>> channels) {
    this.channels = Collections.unmodifiableMap(new LinkedHashMap<>(channels));
  }

  public static Builder routing() {
    return new Builder();
  }

  @Override
  public HumanConversation send(HumanRequest request) {
    return route(request.conversation()).send(request, request.conversation());
  }

  @Override
  public HumanConversation notify(HumanNotification notification) {
    return route(notification.conversation()).notify(notification, notification.conversation());
  }

  @SuppressWarnings("unchecked")
  private TypedHumanChannel<HumanConversation> route(HumanConversation conversation) {
    if (conversation == null) {
      throw new JabetException("no human conversation to route");
    }
    TypedHumanChannel<?> channel = channels.get(conversation.getClass());
    if (channel == null) {
      channel = channels.entrySet().stream()
          .filter(entry -> entry.getKey().isInstance(conversation))
          .map(Map.Entry::getValue)
          .findFirst()
          .orElse(null);
    }
    if (channel == null) {
      throw new JabetException("no human channel for conversation " + conversation.getClass().getName()
          + ", known: " + channels.keySet().stream().map(Class::getName).toList());
    }
    return (TypedHumanChannel<HumanConversation>) channel;
  }

  public static final class Builder {

    private final Map<Class<? extends HumanConversation>, TypedHumanChannel<?>> channels =
        new LinkedHashMap<>();

    private Builder() {
    }

    /** Sends requests in conversations of {@code type} (and its subtypes) to {@code channel}. */
    public <C extends HumanConversation> Builder on(Class<C> type, TypedHumanChannel<C> channel) {
      if (channels.putIfAbsent(type, channel) != null) {
        throw new JabetException("human channel for " + type.getName() + " registered twice");
      }
      return this;
    }

    public HumanChannels build() {
      if (channels.isEmpty()) {
        throw new JabetException("no human channels registered");
      }
      return new HumanChannels(channels);
    }
  }
}
