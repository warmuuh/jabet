package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.core.RunId;

/**
 * A question to a human.
 *
 * @param runId the run to signal the {@link HumanResponse} to
 * @param name identifies the question within the run; the response must carry the same name
 */
public record HumanRequest(RunId runId, String name, Kind kind, String question) {

  public enum Kind {
    /** Yes or no; see {@link HumanResponse#approved()}. */
    APPROVAL,
    /** Free text; see {@link HumanResponse#answer()}. */
    INPUT,
  }
}
