package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;

/** Notified when a task of a run has finished. */
@FunctionalInterface
public interface TaskCompletionListener {

  void taskFinished(RunId runId, TaskId taskId);
}
