package com.github.warmuuh.jabet.core;

/**
 * A node whose slow part runs as a task, possibly on another pod. Workers find the node by tree
 * name and node id and call {@link #execute}.
 */
public interface TaskNode {

  /** Runs the node's work on a task input that the node submitted. */
  Object execute(Object taskInput);
}
