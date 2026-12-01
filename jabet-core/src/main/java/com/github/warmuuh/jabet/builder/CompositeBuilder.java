package com.github.warmuuh.jabet.builder;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import java.util.ArrayList;
import java.util.List;

/** Collects the children of a composite node; child {@code i} gets id {@code <parent>/i}. */
public final class CompositeBuilder<BB> extends NodeBuilder<BB, CompositeBuilder<BB>> {

  private final NodeId parentId;
  private final List<JabetNode<BB, ?>> children = new ArrayList<>();

  CompositeBuilder(NodeId parentId, JabetServices services) {
    super(services);
    this.parentId = parentId;
  }

  @Override
  protected NodeId nextId() {
    return parentId.child(children.size());
  }

  @Override
  protected CompositeBuilder<BB> append(JabetNode<BB, ?> node) {
    children.add(node);
    return this;
  }

  boolean isEmpty() {
    return children.isEmpty();
  }

  List<JabetNode<BB, ?>> build() {
    return List.copyOf(children);
  }
}
