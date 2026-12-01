package com.github.warmuuh.jabet.builder;

import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.function.Consumer;

/** Accepts exactly one root node, which gets id {@code root}. */
public final class TreeBuilder<BB> extends NodeBuilder<BB, TreeBuilder<BB>> {

  private JabetNode<BB, ?> root;

  private TreeBuilder() {
  }

  public static <BB> JabetNode<BB, ?> build(Consumer<TreeBuilder<BB>> definition) {
    TreeBuilder<BB> builder = new TreeBuilder<>();
    definition.accept(builder);
    if (builder.root == null) {
      throw new JabetException("tree has no root node");
    }
    return builder.root;
  }

  @Override
  protected NodeId nextId() {
    return NodeId.root();
  }

  @Override
  protected TreeBuilder<BB> add(JabetNode<BB, ?> node) {
    if (root != null) {
      throw new JabetException("tree can only have one root node; wrap them in a sequence");
    }
    root = node;
    return this;
  }
}
