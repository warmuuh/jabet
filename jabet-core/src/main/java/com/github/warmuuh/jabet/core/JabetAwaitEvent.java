package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import java.util.List;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;

/**
 * Leaf that is RUNNING until an event of the given type that matches arrives in the run's inbox
 * (see {@link TreeState#addEvent}); then removes it, applies it to the blackboard and succeeds.
 * Events that arrived before the node was ticked count as well. Combine with {@code timeout} to
 * bound the wait.
 */
public final class JabetAwaitEvent<BB, E> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Class<E> type;
  private final BiPredicate<BB, ? super E> matches;
  private final BiConsumer<BB, ? super E> apply;

  public JabetAwaitEvent(NodeId nodeId, Class<E> type, BiPredicate<BB, ? super E> matches,
      BiConsumer<BB, ? super E> apply) {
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
      apply.accept(blackboard, event.get());
      return TickResult.SUCCESS;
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
