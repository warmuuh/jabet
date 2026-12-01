package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetReactiveSequence.ReactiveSequenceMemory;
import java.util.List;

/**
 * Sequence that re-checks all children from the first one on every tick, so earlier conditions keep
 * guarding a running child: as soon as one of them fails, the running child is cancelled and the
 * node fails.
 *
 * <p>Children before the running one are ticked again on every tick. That is intended for
 * conditions; wrap actions there in {@code once(...)} so their side effects don't repeat.
 */
public final class JabetReactiveSequence<BB> extends JabetAbstractNode<BB, ReactiveSequenceMemory> {

  /** Index of the child that returned RUNNING on the previous tick. */
  public record ReactiveSequenceMemory(int runningIndex) implements NodeMemory {}

  private final List<JabetNode<BB, ?>> nodes;

  public JabetReactiveSequence(NodeId nodeId, List<JabetNode<BB, ?>> nodes) {
    super(nodeId, new ReactiveSequenceMemory(-1));
    this.nodes = List.copyOf(nodes);
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return nodes;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    int previouslyRunning = getMemory(treeState).runningIndex();
    for (int i = 0; i < nodes.size(); i++) {
      TickResult result = nodes.get(i).onTick(blackboard, treeState);
      if (result == TickResult.SUCCESS) {
        continue;
      }
      if (previouslyRunning > i) {
        // an earlier child took over while a later one was running: preempt it
        nodes.get(previouslyRunning).cancel(treeState);
      }
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new ReactiveSequenceMemory(i));
      } else {
        resetMemory(treeState);
      }
      return result;
    }
    resetMemory(treeState);
    return TickResult.SUCCESS;
  }

  @Override
  public void cancel(TreeState treeState) {
    int running = getMemory(treeState).runningIndex();
    if (running != -1) {
      nodes.get(running).cancel(treeState);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    nodes.forEach(node -> node.reset(treeState));
    resetMemory(treeState);
  }
}
