package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.core.RunId;

/**
 * A one-way message to humans (see {@link Human#notify}): nothing is expected back.
 *
 * @param runId the run that sends it
 * @param name the notification's name in the tree, e.g. for display or logs
 * @param conversation where to post it, from the blackboard's {@link HumanConversing}
 */
public record HumanNotification(RunId runId, String name, String message,
                                HumanConversation conversation) {
}
