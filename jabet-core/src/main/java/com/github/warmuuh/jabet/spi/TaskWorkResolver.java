package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.core.TreeRef;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Finds the work function of an async node, so that a worker can run a task it did not submit.
 * Implemented by the runtime from its registered trees.
 */
public interface TaskWorkResolver {

  /**
   * The trees whose tasks can be resolved; workers only claim tasks of these trees. A task matches
   * only a tree of the same name <em>and</em> fingerprint, as its node id may mean another node in a
   * tree of another shape.
   */
  Set<TreeRef> trees();

  Optional<Function<Object, ?>> resolve(TreeRef tree, NodeId nodeId);

  /** Metadata of the node, e.g. its kind for metrics; empty if unknown. */
  default Optional<NodeMetadata> metadata(TreeRef tree, NodeId nodeId) {
    return Optional.empty();
  }
}
