package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.spi.PermitAcquisition;

/**
 * Where a semaphore node takes and frees its slots: the handle the runtime puts on the
 * {@link TreeState} ({@link TreeState#usePermits}), backed by the {@code RunStore} with persistence
 * and by {@link InMemoryPermits} without. Semantics as in
 * {@link com.github.warmuuh.jabet.spi.RunStore#acquirePermit}.
 */
public interface Permits {

  PermitAcquisition acquire(String name, String key, int limit, RunId runId, NodeId nodeId);

  void release(String name, String key, RunId runId, NodeId nodeId);
}
