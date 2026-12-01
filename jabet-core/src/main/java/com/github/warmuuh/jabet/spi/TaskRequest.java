package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;

/**
 * Everything needed to run an async node's work on any pod: the work function itself is found
 * through the tree registered under {@code treeName} and the {@code nodeId}.
 *
 * @param treeName null for trees that are not registered in a runtime (local execution only)
 * @param input the value returned by the node's input function; must be encodable by the
 *     {@link JabetCodec} when tasks run on other pods
 */
public record TaskRequest(RunId runId, String treeName, NodeId nodeId, Object input) {
}
