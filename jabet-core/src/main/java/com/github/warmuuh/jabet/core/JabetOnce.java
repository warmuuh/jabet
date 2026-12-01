package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetOnce.OnceMemory;

/**
 * Runs the child until it finishes, then returns that result on every later tick without ticking
 * the child again. Use it for side effects inside reactive composites, which re-tick children.
 *
 * <p>The cached result is kept until the node is reset: by an enclosing {@link JabetRetry} or
 * {@link JabetRepeat} starting a new iteration, or by resetting the tree for a new run.
 */
public final class JabetOnce<BB> extends JabetDecorator<BB, OnceMemory> {

  public record OnceMemory(TickResult result) implements NodeMemory {}

  public JabetOnce(NodeId nodeId, JabetNode<BB, ?> child) {
    super(nodeId, new OnceMemory(null), child);
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    TickResult cached = getMemory(treeState).result();
    if (cached != null) {
      return cached;
    }
    TickResult result = child.onTick(blackboard, treeState);
    if (result != TickResult.RUNNING) {
      setMemory(treeState, new OnceMemory(result));
    }
    return result;
  }

  @Override
  public void cancel(TreeState treeState) {
    if (getMemory(treeState).result() == null) {
      child.cancel(treeState); // only the child can be running; a cached result is kept
    }
  }
}
