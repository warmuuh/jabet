package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.spi.TaskId;
import java.util.Optional;

/**
 * A node whose slow part runs as a task, possibly on another pod. Workers find the node by tree
 * name and node id and call {@link #execute}.
 */
public interface TaskNode {

  /** Runs the node's work on a task input that the node submitted. */
  Object execute(Object taskInput);

  /** The task this node waits for in this run, if any (e.g. to find tasks no node waits for). */
  Optional<TaskId> pendingTask(TreeState treeState);
}
