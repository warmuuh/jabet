package com.github.warmuuh.jabet.builder;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.function.Consumer;

/**
 * Accepts exactly one node: the root of a tree (id {@code root}) or the child of a decorator
 * (id {@code <decorator>/0}).
 */
public final class SingleNodeBuilder<BB> extends NodeBuilder<BB, SingleNodeBuilder<BB>> {

  private final NodeId id;
  private final String owner;
  private JabetNode<BB, ?> node;

  private SingleNodeBuilder(NodeId id, String owner, JabetServices services) {
    super(services);
    this.id = id;
    this.owner = owner;
  }

  public static <BB> JabetNode<BB, ?> buildTree(JabetServices services,
      Consumer<SingleNodeBuilder<BB>> definition) {
    return build(NodeId.root(), "tree", services, definition);
  }

  static <BB> JabetNode<BB, ?> buildChild(NodeId parentId, String parentType, JabetServices services,
      Consumer<SingleNodeBuilder<BB>> definition) {
    return build(parentId.child(0), parentType + " " + parentId, services, definition);
  }

  static <BB> JabetNode<BB, ?> buildAt(NodeId id, String type, JabetServices services,
      Consumer<SingleNodeBuilder<BB>> definition) {
    return build(id, type + " " + id, services, definition);
  }

  private static <BB> JabetNode<BB, ?> build(NodeId id, String owner, JabetServices services,
      Consumer<SingleNodeBuilder<BB>> definition) {
    SingleNodeBuilder<BB> builder = new SingleNodeBuilder<>(id, owner, services);
    definition.accept(builder);
    if (builder.node == null) {
      throw new JabetException(owner + " has no node");
    }
    return builder.node;
  }

  @Override
  protected NodeId nextId() {
    return id;
  }

  @Override
  protected SingleNodeBuilder<BB> append(JabetNode<BB, ?> node) {
    if (this.node != null) {
      throw new JabetException(owner + " can only have one node; wrap them in a sequence");
    }
    this.node = node;
    return this;
  }
}
