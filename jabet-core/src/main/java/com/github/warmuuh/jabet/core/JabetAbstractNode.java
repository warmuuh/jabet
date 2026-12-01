package com.github.warmuuh.jabet.core;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public abstract sealed class JabetAbstractNode<BB, MEM extends NodeMemory> implements JabetNode<BB, MEM>
    permits JabetAction, JabetCondition, JabetAsyncAction, JabetRequestReply, JabetAwaitEvent, JabetPollEvent, JabetSequence, JabetSelector,
    JabetParallel, JabetReactiveSequence, JabetReactiveSelector, JabetChoose, JabetDecorator {

  @Getter
  private final NodeId nodeId;
  @Getter
  private final MEM initialMemory;
  private volatile NodeMetadata metadata = NodeMetadata.NONE;

  @Override
  public NodeMetadata getMetadata() {
    return metadata;
  }

  /**
   * Sets the description while the tree is being built; called by the builder. Trees must not be
   * changed once they are in use.
   */
  public void describe(NodeMetadata metadata) {
    this.metadata = metadata;
  }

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
