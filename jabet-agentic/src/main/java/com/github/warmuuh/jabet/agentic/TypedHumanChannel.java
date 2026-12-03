package com.github.warmuuh.jabet.agentic;

/**
 * A {@link HumanChannel} for one type of {@link HumanConversation}, registered with
 * {@link HumanChannels.Builder#on}. Gets the conversation already typed.
 *
 * @param <C> the conversation type this channel talks in
 */
public interface TypedHumanChannel<C extends HumanConversation> {

  /** Asks the question in {@code conversation}; returns the conversation to use from now on. */
  C send(HumanRequest request, C conversation);

  /** Posts the message in {@code conversation}; returns the conversation to use from now on. */
  C notify(HumanNotification notification, C conversation);
}
