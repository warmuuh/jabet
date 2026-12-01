package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;

/** Notified (on any pod) when an event was appended for a run. */
@FunctionalInterface
public interface RunEventListener {

  void eventAppended(RunId runId);
}
