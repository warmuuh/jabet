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
   * run is cancelled, and completes exceptionally if the library detects a misuse while ticking. With
   * persistence it also completes exceptionally when the run leaves this runtime (handed over, taken
   * over, or {@link JabetRuntime.Builder#unloadAfter unloaded}); use {@link #awaitResult()} to wait
   * for the outcome wherever the run finishes.
   */
  CompletableFuture<TickResult> result();

  /**
   * Waits for the run to finish, like {@link JabetRuntime#awaitResult(RunId)}: with persistence also
   * if the run moves to another pod and finishes there.
   *
   * @return completes with the outcome; fails if the library detects a misuse while ticking or the
   *     runtime closes first
   */
  CompletableFuture<FinishedRun<BB>> awaitResult();

  /**
   * Applies {@code change} to the blackboard on the run's thread before the next tick, e.g. for a
   * new Slack message or a human's answer. The returned future completes once the change is applied,
   * and fails if the run is not loaded in this runtime anymore. Prefer
   * {@link JabetRuntime#signal}, which works on any pod and for unloaded runs.
   */
  CompletableFuture<Void> update(Consumer<BB> change);

  /**
   * Ticks the tree again as soon as possible, e.g. after an external system changed. No effect once
   * the run is not loaded in this runtime anymore.
   */
  void wakeUp();

  /** Cancels whatever is running in the tree and ends the run. */
  void cancel();
}
