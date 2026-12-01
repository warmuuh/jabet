package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;

/**
 * A persisted run. {@code state} and {@code blackboard} are encoded by the {@link JabetCodec};
 * {@code version} increases with every successful save (optimistic locking).
 */
public record StoredRun(RunId runId, String treeName, String state, String blackboard, long version,
                        RunStatus status) {
}
