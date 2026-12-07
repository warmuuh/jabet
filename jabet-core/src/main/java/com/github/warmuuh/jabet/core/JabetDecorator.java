package com.github.warmuuh.jabet.core;

import java.util.List;

/** Base of all nodes that wrap exactly one child and modify its result or how often it runs. */
public abstract sealed class JabetDecorator<BB, MEM extends NodeMemory> extends JabetAbstractNode<BB, MEM>
    permits JabetInverter, JabetForceSuccess, JabetForceFailure, JabetOnce, JabetRetry, JabetRepeat,
    JabetRepeatWhile, JabetForEach, JabetTimeout, JabetCooldown, JabetWithLocal, JabetSemaphore {

  protected final JabetNode<BB, ?> child;

  protected JabetDecorator(NodeId nodeId, MEM initialMemory, JabetNode<BB, ?> child) {
    super(nodeId, initialMemory);
    this.child = child;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of(child);
  }

  @Override
  public void cancel(TreeState treeState) {
    child.cancel(treeState);
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    child.reset(treeState);
    resetMemory(treeState);
  }
}
