package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.spi.TaskStatus;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

@RequiredArgsConstructor
public abstract sealed class JabetAbstractNode<BB, MEM extends NodeMemory> implements JabetNode<BB, MEM>
    permits JabetAction, JabetCondition, JabetAsyncAction, JabetRequestReply, JabetAwaitEvent, JabetPollEvent, JabetDelay, JabetFireAndForget, JabetSequence, JabetSelector,
    JabetParallel, JabetReactiveSequence, JabetReactiveSelector, JabetChoose, JabetOnFailure, JabetEnsure, JabetDecorator {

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

  /** Records that user code of this node threw and returns {@link TickResult#FAILURE}. */
  protected TickResult fail(TreeState treeState, Throwable error) {
    return fail(treeState, Failure.of(nodeId, error));
  }

  /** Records the failure and returns {@link TickResult#FAILURE}. */
  protected TickResult fail(TreeState treeState, Failure failure) {
    treeState.recordFailure(failure);
    return TickResult.FAILURE;
  }

  /** Records why the node's task didn't succeed and returns {@link TickResult#FAILURE}. */
  protected TickResult failTask(TreeState treeState, TaskStatus status) {
    return fail(treeState, switch (status) {
      case TaskStatus.Failed failed -> Failure.of(nodeId, failed);
      case TaskStatus.Unknown unknown -> new Failure(nodeId, FailureKind.LOST, null,
          "the task executor doesn't know the task anymore");
      default -> throw new IllegalArgumentException("not a failed task: " + status);
    });
  }

}
