package com.github.warmuuh.jabet.core;


import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;

public final class JabetSequence<BB> extends JabetAbstractNode<BB, SequenceMemory> {

  public record SequenceMemory(int index) implements NodeMemory {}

  private final List<JabetNode<BB, ?>> nodes;

  public JabetSequence(NodeId nodeId, List<JabetNode<BB, ?>> nodes) {
    super(nodeId, new SequenceMemory(0));
    this.nodes = List.copyOf(nodes);
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return nodes;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) throws JabetException {
    int index = getMemory(treeState).index();
    while (index < nodes.size()) {
      TickResult tickResult = nodes.get(index).onTick(blackboard, treeState);
      if (tickResult == TickResult.RUNNING) {
        setMemory(treeState, new SequenceMemory(index)); // resume here on next tick
        return TickResult.RUNNING;
      }
      if (tickResult == TickResult.FAILURE) {
        resetMemory(treeState); // start fresh on next tick
        return TickResult.FAILURE;
      }
      index++;
    }

    resetMemory(treeState);
    return TickResult.SUCCESS;
  }

  @Override
  public void cancel(TreeState treeState) {
    if (hasMemory(treeState)) {
      nodes.get(getMemory(treeState).index()).cancel(treeState);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    nodes.forEach(node -> node.reset(treeState));
    resetMemory(treeState);
  }
}
