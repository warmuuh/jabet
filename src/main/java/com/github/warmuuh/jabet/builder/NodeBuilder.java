package com.github.warmuuh.jabet.builder;

import com.github.warmuuh.jabet.core.JabetAction;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.JabetSequence;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.function.Consumer;

/**
 * Shared node factory methods of the fluent builder. Each method creates one node at the next
 * position and assigns its path-based {@link NodeId}.
 *
 * @param <SELF> concrete builder type, returned for chaining
 */
public abstract sealed class NodeBuilder<BB, SELF extends NodeBuilder<BB, SELF>>
    permits TreeBuilder, CompositeBuilder {

  /** Id of the node that the next factory call will create. */
  protected abstract NodeId nextId();

  protected abstract SELF add(JabetNode<BB, ?> node);

  public SELF action(Runnable action) {
    return add(new JabetAction<>(nextId(), action));
  }

  public SELF sequence(Consumer<CompositeBuilder<BB>> children) {
    NodeId id = nextId();
    CompositeBuilder<BB> childBuilder = new CompositeBuilder<>(id);
    children.accept(childBuilder);
    if (childBuilder.isEmpty()) {
      throw new JabetException("sequence " + id + " has no children");
    }
    return add(new JabetSequence<>(id, childBuilder.build()));
  }
}
