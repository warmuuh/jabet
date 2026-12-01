package com.github.warmuuh.jabet.core;

/**
 * Description of a node for humans, tooling and LLMs, set in the builder: the label as first
 * argument of a factory method ({@code .action("load incident", ...)}), the kind with
 * {@code .kind(...)}.
 *
 * @param kind what the node is beyond its Java type, e.g. {@code "human-approval"} for a fragment
 *     of {@code jabet-agentic}; null if not set
 * @param label what the node does, e.g. {@code "check recent deploys"}; null if not set
 */
public record NodeMetadata(String kind, String label) {

  public static final NodeMetadata NONE = new NodeMetadata(null, null);

  public NodeMetadata withKind(String kind) {
    return new NodeMetadata(kind, label);
  }

  public NodeMetadata withLabel(String label) {
    return new NodeMetadata(kind, label);
  }
}
