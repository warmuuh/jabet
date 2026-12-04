package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;
import java.util.Set;

/**
 * A parked (unloaded) run that may have to be loaded again, see {@link RunStore#findParkedRuns}.
 *
 * @param due whether its wake-up time has come or events are pending for it
 * @param waitingTasks the tasks it waits for; whether one of them has finished, only the
 *     {@link TaskExecutor} knows ({@link TaskExecutor#finishedTasks})
 */
public record ParkedRun(RunId runId, boolean due, Set<TaskId> waitingTasks) {

  public ParkedRun {
    waitingTasks = Set.copyOf(waitingTasks);
  }
}
