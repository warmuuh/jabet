package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;

/**
 * Notified (on any pod) when an event was appended for a run, a run's lease was released, or a run
 * finished.
 */
@FunctionalInterface
public interface RunEventListener {

  void eventAppended(RunId runId);

  /** The owner gave the run up (e.g. on shutdown), so another pod can take it over right away. */
  default void leaseReleased(RunId runId) {
  }

  /** The run was saved with a terminal status. */
  default void runFinished(RunId runId) {
  }
}
