package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.core.RunId;

/**
 * A question to a human.
 *
 * @param runId the run to signal the {@link HumanResponse} to
 * @param requestId identifies this request; the response must carry it (create it with
 *     {@link HumanResponse#approve} etc.). Asking the same question again (e.g. in the next
 *     {@code retry} attempt) creates a new id, so a late answer to the old one is ignored.
 * @param name the question's name in the tree, e.g. for display or logs
 * @param conversation where to ask, from the blackboard's {@link HumanConversing}
 */
public record HumanRequest(RunId runId, String requestId, String name, Kind kind, String question,
                           HumanConversation conversation) {

  public enum Kind {
    /** Yes or no; see {@link HumanResponse#approved()}. */
    APPROVAL,
    /** Free text; see {@link HumanResponse#answer()}. */
    INPUT,
  }
}
