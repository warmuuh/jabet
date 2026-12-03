package com.github.warmuuh.jabet.agentic;

/**
 * Talks to humans (Slack, a web UI, ...) in the {@link HumanConversation} of a request. A channel is
 * infrastructure: it is wired into the tree once, the conversation comes with every request. To
 * support several transports, route by conversation type with {@link HumanChannels}.
 *
 * <p>Answers come back asynchronously: the channel's integration calls
 * {@code runtime.signal(request.runId(), response)} with a {@link HumanResponse} for the request
 * (e.g. {@code HumanResponse.approve(request, user)}, which carries the
 * {@link HumanRequest#requestId() request id}), on any pod. The integration has to keep the request
 * id with the question, e.g. in a Slack button's value.
 *
 * <p>Both methods run as task work, i.e. possibly on another pod than the one that owns the run,
 * and at least once: implementations should tolerate duplicates. They return the conversation to
 * use from now on: the given one, or a moved-on one (e.g. with the thread the message opened),
 * which is written back to the blackboard.
 */
public interface HumanChannel {

  /** Asks the question; returns the conversation to use from now on. */
  HumanConversation send(HumanRequest request);

  /** Posts the message; returns the conversation to use from now on. */
  HumanConversation notify(HumanNotification notification);
}
