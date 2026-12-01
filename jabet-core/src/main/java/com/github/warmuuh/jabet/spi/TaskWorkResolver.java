package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Finds the work function of an async node, so that a worker can run a task it did not submit.
 * Implemented by the runtime from its registered trees.
 */
public interface TaskWorkResolver {

  /** Names of the trees whose tasks can be resolved; workers only claim tasks of these trees. */
  Set<String> treeNames();

  Optional<Function<Object, ?>> resolve(String treeName, NodeId nodeId);
}
