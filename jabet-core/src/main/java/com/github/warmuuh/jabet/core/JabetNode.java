package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;

/**
 * Sealed so that tooling (visualizers, validators, tracers) can switch exhaustively over all node
 * types. Users extend the tree via the open leaf wrappers (e.g. {@link JabetAction} with a lambda),
 * not by subclassing.
 */
public sealed interface JabetNode<BB, MEM extends NodeMemory> permits JabetAbstractNode {

  NodeId getNodeId();

  /** Label and kind for humans, tooling and LLMs; {@link NodeMetadata#NONE} if not described. */
  NodeMetadata getMetadata();

  List<JabetNode<BB, ?>> getChildren();

  TickResult onTick(BB blackboard, TreeState treeState) throws JabetException;

  /**
   * Stops work that is running in this subtree (e.g. interrupts async tasks) and clears its memory.
   * A no-op if the subtree is not running.
   */
  void cancel(TreeState treeState);

  /**
   * Clears the memory of this node and its whole subtree without side effects, so the next tick
   * starts fresh. Must only be called when nothing in the subtree is running; use
   * {@link #cancel(TreeState)} otherwise.
   */
  void reset(TreeState treeState);

}
