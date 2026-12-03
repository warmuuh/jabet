package com.github.warmuuh.jabet.agentic;

import java.io.Serializable;

/**
 * Where a run talks to humans, e.g. a Slack thread or a web UI session. The tree only sees this
 * interface; concrete conversations are records defined next to their {@link HumanChannel}, e.g.
 * {@code record SlackConversation(String channel, String threadTs) implements HumanConversation}.
 *
 * <p>A conversation is data: it is kept in the blackboard (see {@link HumanConversing}) and sent with
 * every request as task input, so it must be serializable by the run's codec and must not hold live
 * objects like clients or connections. Whoever starts a run decides the conversation, and with it
 * the transport.
 */
public interface HumanConversation extends Serializable {
}
