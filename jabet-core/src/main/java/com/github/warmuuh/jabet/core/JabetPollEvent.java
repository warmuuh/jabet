package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;

/**
 * Non-blocking counterpart of {@link JabetAwaitEvent}, e.g. for guards in reactive composites:
 * takes all events of the given type that match from the run's inbox and applies each of them.
 * Succeeds if {@code apply} returned SUCCESS for at least one of them, fails otherwise (also if
 * there were no events). Events that don't match stay in the inbox, e.g. for an {@code awaitEvent}
 * elsewhere in the tree. Never RUNNING.
 */
public final class JabetPollEvent<BB, E> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Class<E> type;
  private final BiPredicate<BB, ? super E> matches;
  private final BiFunction<BB, ? super E, TickResult> apply;

  public JabetPollEvent(NodeId nodeId, Class<E> type, BiPredicate<BB, ? super E> matches,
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
    boolean succeeded = false;
    Optional<E> event = take(blackboard, treeState);
    while (event.isPresent()) {
      try {
        succeeded |= apply.apply(blackboard, event.get()) == TickResult.SUCCESS;
      } catch (Exception e) {
        fail(treeState, e); // a failing event counts as FAILURE; the others are still applied
      }
      event = take(blackboard, treeState);
    }
    return succeeded ? TickResult.SUCCESS : TickResult.FAILURE;
  }

  /** The next matching event; a throwing predicate ends the polling for this tick. */
  private Optional<E> take(BB blackboard, TreeState treeState) {
    try {
      return treeState.takeEvent(type, candidate -> matches.test(blackboard, candidate));
    } catch (Exception e) {
      fail(treeState, e);
      return Optional.empty();
    }
  }

  @Override
  public void cancel(TreeState treeState) {
    // never running
  }

  @Override
  public void reset(TreeState treeState) {
    // stateless
  }
}
