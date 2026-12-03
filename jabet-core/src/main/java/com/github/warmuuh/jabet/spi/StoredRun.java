package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;

/**
 * A persisted run. {@code state} and {@code blackboard} are encoded by the {@link JabetCodec};
 * {@code version} increases with every successful save (optimistic locking). Stores keep
 * {@code tree} queryable, as runtimes only take over runs of trees they have registered.
 */
public record StoredRun(RunId runId, TreeRef tree, String state, String blackboard, long version,
                        RunStatus status) {
}
