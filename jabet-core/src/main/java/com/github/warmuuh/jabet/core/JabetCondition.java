package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import java.util.List;
import java.util.function.Predicate;

/**
 * Stateless leaf that checks a predicate on the blackboard: {@link TickResult#SUCCESS} if it holds,
 * {@link TickResult#FAILURE} if not or if the predicate throws. Never returns
 * {@link TickResult#RUNNING}. Predicates should be free of side effects, as reactive composites
 * re-evaluate them on every tick.
 */
public final class JabetCondition<BB> extends JabetAbstractNode<BB, EmptyNodeMemory> {

  private final Predicate<BB> condition;

  public JabetCondition(NodeId nodeId, Predicate<BB> condition) {
    super(nodeId, NodeMemory.empty());
    this.condition = condition;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    try {
      return condition.test(blackboard) ? TickResult.SUCCESS : TickResult.FAILURE;
    } catch (Exception e) {
      return TickResult.FAILURE;
    }
  }

  @Override
  public void cancel(TreeState treeState) {
    // synchronous and stateless: nothing to cancel
  }

  @Override
  public void reset(TreeState treeState) {
    // stateless: nothing to reset
  }
}
