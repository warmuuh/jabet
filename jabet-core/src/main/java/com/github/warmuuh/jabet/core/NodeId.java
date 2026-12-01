package com.github.warmuuh.jabet.core;

import java.io.Serializable;

/**
 * Path-based node identifier: the root is {@code root}, its children {@code root/0},
 * {@code root/1}, grandchildren {@code root/1/0} and so on. Stable as long as the tree structure
 * does not change, so persisted {@link TreeState} can be matched to a rebuilt tree.
 */
public record NodeId(String id) implements Serializable {

  private static final NodeId ROOT = new NodeId("root");

  public static NodeId root() {
    return ROOT;
  }

  public NodeId child(int index) {
    return new NodeId(id + "/" + index);
  }

  @Override
  public String toString() {
    return id;
  }
}
