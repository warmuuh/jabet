package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.RunStatus;
import java.util.Optional;

/**
 * Outcome of a run, see {@link JabetRuntime#awaitResult}.
 *
 * @param status {@code SUCCEEDED}, {@code FAILED} or {@code CANCELLED}
 * @param blackboard the blackboard as the run left it
 * @param failure for a {@code FAILED} run: the most recent error a node (or the runtime) failed
 *     with, see {@link com.github.warmuuh.jabet.core.TreeState#recordFailure}; empty if the run
 *     failed without an error (e.g. a condition that didn't hold) and for other statuses
 */
public record FinishedRun<BB>(RunId runId, RunStatus status, BB blackboard, Optional<Failure> failure) {

  public FinishedRun(RunId runId, RunStatus status, BB blackboard) {
    this(runId, status, blackboard, Optional.empty());
  }
}
