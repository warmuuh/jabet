package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.TreeRef;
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
 */
public record RuntimeHealth(boolean running, String storeError, int activeRuns, int stuckRuns,
                            Set<TreeRef> trees) {

  /** Running and the store (if any) is reachable. Stuck runs are reported, but don't make it unhealthy. */
  public boolean healthy() {
    return running && storeError == null;
  }
}
