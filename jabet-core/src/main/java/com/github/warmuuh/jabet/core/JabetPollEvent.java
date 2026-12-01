package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;

/**
 * Non-blocking counterpart of {@link JabetAwaitEvent}, e.g. for guards in reactive composites:
 * takes all events of the given type from the run's inbox and applies each of them. Succeeds if
 * {@code apply} returned SUCCESS for at least one of them, fails otherwise (also if there were no
 * events). Never RUNNING.
 */
public final class JabetPollEvent<BB, E> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Class<E> type;
  private final BiFunction<BB, ? super E, TickResult> apply;

  public JabetPollEvent(NodeId nodeId, Class<E> type, BiFunction<BB, ? super E, TickResult> apply) {
    super(nodeId, NodeMemory.empty());
    this.type = type;
    this.apply = apply;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    boolean succeeded = false;
    Optional<E> event = treeState.takeEvent(type, candidate -> true);
    while (event.isPresent()) {
      try {
        succeeded |= apply.apply(blackboard, event.get()) == TickResult.SUCCESS;
      } catch (Exception e) {
        // a failing event counts as FAILURE; the others are still applied
      }
      event = treeState.takeEvent(type, candidate -> true);
    }
    return succeeded ? TickResult.SUCCESS : TickResult.FAILURE;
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
