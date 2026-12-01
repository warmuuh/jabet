package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * Leaf that is RUNNING until an event of the given type that matches arrives in the run's inbox
 * (see {@link TreeState#addEvent}); then removes it and returns what {@code apply} returns for it
 * ({@code SUCCESS} or {@code FAILURE}).
 * Events that arrived before the node was ticked count as well. Combine with {@code timeout} to
 * bound the wait.
 */
public final class JabetAwaitEvent<BB, E> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Class<E> type;
  private final BiPredicate<BB, ? super E> matches;
  private final BiFunction<BB, ? super E, TickResult> apply;

  public JabetAwaitEvent(NodeId nodeId, Class<E> type, BiPredicate<BB, ? super E> matches,
      BiFunction<BB, ? super E, TickResult> apply) {
    super(nodeId, NodeMemory.empty());
    this.type = type;
    this.matches = matches;
    this.apply = apply;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    Optional<E> event;
    try {
      event = treeState.takeEvent(type, candidate -> matches.test(blackboard, candidate));
    } catch (Exception e) {
      return TickResult.FAILURE;
    }
    if (event.isEmpty()) {
      return TickResult.RUNNING;
    }
    try {
      TickResult result = apply.apply(blackboard, event.get());
      return result == TickResult.RUNNING || result == null ? TickResult.FAILURE : result;
    } catch (Exception e) {
      return TickResult.FAILURE;
    }
  }

  @Override
  public void cancel(TreeState treeState) {
    // nothing running; events stay in the inbox
  }

  @Override
  public void reset(TreeState treeState) {
    // stateless
  }
}
