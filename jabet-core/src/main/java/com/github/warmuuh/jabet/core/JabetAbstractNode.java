package com.github.warmuuh.jabet.core;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public abstract sealed class JabetAbstractNode<BB, MEM extends NodeMemory> implements JabetNode<BB, MEM>
    permits JabetAction, JabetCondition, JabetAsyncAction, JabetAwaitEvent, JabetSequence, JabetSelector, JabetParallel,
    JabetReactiveSequence, JabetReactiveSelector,
    JabetDecorator {

  @Getter
  private final NodeId nodeId;
  @Getter
  private final MEM initialMemory;

  protected MEM getMemory(TreeState treeState) {
    return treeState.get(nodeId, initialMemory);
  }

  protected boolean hasMemory(TreeState treeState) {
    return treeState.contains(nodeId);
  }

  protected void setMemory(TreeState treeState, MEM memory) {
    treeState.put(nodeId, memory);
  }

  protected void resetMemory(TreeState treeState) {
    treeState.clear(nodeId);
  }

}
