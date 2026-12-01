package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import java.util.Optional;
import java.util.function.Function;

/**
 * Finds the work function of an async node, so that a worker can run a task it did not submit.
 * Implemented by the runtime from its registered trees.
 */
@FunctionalInterface
public interface TaskWorkResolver {

  Optional<Function<Object, ?>> resolve(String treeName, NodeId nodeId);
}
