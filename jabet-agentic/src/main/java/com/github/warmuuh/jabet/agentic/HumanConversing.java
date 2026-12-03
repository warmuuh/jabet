package com.github.warmuuh.jabet.agentic;

/**
 * Implemented by blackboards of trees that talk to humans ({@link Human}): names the run's
 * {@link HumanConversation}, which every question and notification is sent to.
 *
 * <pre>{@code
 * public class Investigation implements HumanConversing {
 *   private HumanConversation humanConversation;
 *   ...
 * }
 *
 * runtime.start("incident", new Investigation(incidentId, new SlackConversation(channel, ts)));
 * }</pre>
 */
public interface HumanConversing {

  /** The conversation to talk to humans in; must not be null when a {@link Human} fragment runs. */
  HumanConversation getHumanConversation();

  /**
   * Called when the channel moved the conversation on, e.g. when the first question opened a
   * thread that later questions should go to.
   */
  void setHumanConversation(HumanConversation conversation);
}
