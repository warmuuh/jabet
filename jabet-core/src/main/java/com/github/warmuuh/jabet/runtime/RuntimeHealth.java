package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.TreeRef;
import java.util.Map;
import java.util.Set;

/**
 * Health of a {@link JabetRuntime}, see {@link JabetRuntime#health()}.
 *
 * @param running false once the runtime is closed
 * @param storeError why the store could not be reached; null if it could, or without persistence
 * @param activeRuns runs loaded in this runtime
 * @param stuckRuns runs whose current tick takes longer than the lease duration, e.g. because a leaf
 *     blocks; with persistence they lose their lease
 * @param trees the registered tree versions
 * @param orphanedRuns active runs (of all pods) per tree version that no live pod has registered, as
 *     of the last {@link JabetRuntime#refreshClusterMetrics cluster refresh}; empty without cluster
 *     metrics
 * @param orphanedTasks pending tasks per tree version that no live pod has registered, like
 *     {@code orphanedRuns}; only from executors that report {@code queueStats}
 */
public record RuntimeHealth(boolean running, String storeError, int activeRuns, int stuckRuns,
                            Set<TreeRef> trees, Map<TreeRef, Long> orphanedRuns,
                            Map<TreeRef, Long> orphanedTasks) {

  public RuntimeHealth {
    orphanedRuns = Map.copyOf(orphanedRuns);
    orphanedTasks = Map.copyOf(orphanedTasks);
  }

  /**
   * Running and the store (if any) is reachable. Stuck runs and orphaned work are reported, but
   * don't make it unhealthy: restarting this runtime wouldn't fix them.
   */
  public boolean healthy() {
    return running && storeError == null;
  }
}
