package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TickResult;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

/**
 * Handle of a tree run started by {@link JabetRuntime}. The run ticks on its own virtual thread;
 * all interaction goes through this handle so that the blackboard is only touched by that thread.
 */
public interface JabetRun<BB> {

  RunId id();

  /**
   * Completes with {@code SUCCESS} or {@code FAILURE} when the tree finishes, is cancelled when the
   * run is cancelled, and completes exceptionally if the library detects a misuse while ticking.
   */
  CompletableFuture<TickResult> result();

  /**
   * Applies {@code change} to the blackboard on the run's thread before the next tick, e.g. for a
   * new Slack message or a human's answer. The returned future completes once the change is applied.
   */
  CompletableFuture<Void> update(Consumer<BB> change);

  /** Ticks the tree again as soon as possible, e.g. after an external system changed. */
  void wakeUp();

  /** Cancels whatever is running in the tree and ends the run. */
  void cancel();
}
