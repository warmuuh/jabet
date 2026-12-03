package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;

/**
 * Everything needed to run an async node's work on any pod: the work function itself is found
 * through the registered {@code tree} (name and fingerprint) and the {@code nodeId}.
 *
 * @param tree null for trees that are not registered in a runtime (local execution only)
 * @param input the value returned by the node's input function; must be encodable by the
 *     {@link JabetCodec} when tasks run on other pods
 * @param skipNotify true if no node waits for the result (fire-and-forget): executors don't call
 *     completion listeners when the task finishes, so it doesn't wake the run up, and nobody polls it
 */
public record TaskRequest(RunId runId, TreeRef tree, NodeId nodeId, Object input, boolean skipNotify) {

  /** A request whose completion wakes the run up. */
  public TaskRequest(RunId runId, TreeRef tree, NodeId nodeId, Object input) {
    this(runId, tree, nodeId, input, false);
  }

  /** Name of {@link #tree()}, or null. */
  public String treeName() {
    return tree == null ? null : tree.name();
  }
}
