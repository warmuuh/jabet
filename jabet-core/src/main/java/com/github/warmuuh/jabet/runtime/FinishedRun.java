package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.spi.RunStatus;

/**
 * Outcome of a run, see {@link JabetRuntime#awaitResult}.
 *
 * @param status {@code SUCCEEDED}, {@code FAILED} or {@code CANCELLED}
 * @param blackboard the blackboard as the run left it
 */
public record FinishedRun<BB>(RunId runId, RunStatus status, BB blackboard) {}
