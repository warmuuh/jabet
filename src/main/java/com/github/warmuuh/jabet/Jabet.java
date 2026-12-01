package com.github.warmuuh.jabet;

import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.JabetNode;
import java.util.function.Consumer;

/**
 * Entry point for building behavior trees.
 *
 * <pre>{@code
 * JabetNode<MyBlackboard, ?> tree = Jabet.<MyBlackboard>tree(root -> root
 *     .sequence(seq -> seq
 *         .action(bb -> bb.fetchIncident())
 *         .action(bb -> bb.fetchChat())));
 * }</pre>
 */
public final class Jabet {

  private Jabet() {
  }

  public static <BB> JabetNode<BB, ?> tree(Consumer<SingleNodeBuilder<BB>> definition) {
    return SingleNodeBuilder.buildTree(definition);
  }

}
