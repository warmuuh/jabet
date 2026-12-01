package com.github.warmuuh.jabet.builder;

import com.github.warmuuh.jabet.core.JabetAction;
import com.github.warmuuh.jabet.core.JabetCondition;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.JabetSelector;
import com.github.warmuuh.jabet.core.JabetSequence;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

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

  /** Action that succeeds unless it throws. */
  public SELF action(Consumer<BB> action) {
    return actionWithResult(blackboard -> {
      action.accept(blackboard);
      return TickResult.SUCCESS;
    });
  }

  /** Action that decides its own result, e.g. {@code RUNNING} while polling an external job. */
  public SELF actionWithResult(Function<BB, TickResult> action) {
    return add(new JabetAction<>(nextId(), action));
  }

  public SELF condition(Predicate<BB> condition) {
    return add(new JabetCondition<>(nextId(), condition));
  }

  /** Runs children in order until one fails (logical AND). */
  public SELF sequence(Consumer<CompositeBuilder<BB>> children) {
    return composite("sequence", children, JabetSequence::new);
  }

  /** Runs children in order until one succeeds (logical OR, fallback). */
  public SELF selector(Consumer<CompositeBuilder<BB>> children) {
    return composite("selector", children, JabetSelector::new);
  }

  private SELF composite(String type, Consumer<CompositeBuilder<BB>> children,
      BiFunction<NodeId, List<JabetNode<BB, ?>>, JabetNode<BB, ?>> factory) {
    NodeId id = nextId();
    CompositeBuilder<BB> childBuilder = new CompositeBuilder<>(id);
    children.accept(childBuilder);
    if (childBuilder.isEmpty()) {
      throw new JabetException(type + " " + id + " has no children");
    }
    return add(factory.apply(id, childBuilder.build()));
  }
}
