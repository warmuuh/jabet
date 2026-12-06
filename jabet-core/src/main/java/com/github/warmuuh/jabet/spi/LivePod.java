package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.TreeRef;
import java.time.Instant;
import java.util.Set;

/**
 * A runtime (pod) that sent a heartbeat recently, see {@link RunStore#livePods}.
 *
 * @param owner the runtime's lease owner name
 * @param trees the tree versions it had registered at its last heartbeat
 * @param lastSeen when its last heartbeat arrived, in the store's own time
 */
public record LivePod(String owner, Set<TreeRef> trees, Instant lastSeen) {

  public LivePod {
    trees = Set.copyOf(trees);
  }
}
