package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.core.RunId;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Handle of a tree run: a plain reference (runtime + {@link RunId}) without a link to the run's
 * in-memory state. Every method goes through the runtime like {@link JabetRuntime#signal}, so a
 * handle works on any pod, whether the run is loaded, unloaded or owned by another pod. Get one from
 * {@link JabetRuntime#start} or, for any run id (e.g. from a REST request), {@link JabetRuntime#run}.
 *
 * <p>The blackboard is only touched by the run's thread: change it from outside by signalling an
 * event that the tree consumes ({@code awaitEvent} / {@code pollEvent}).
 */
public final class JabetRun<BB> {

  private final JabetRuntime runtime;
  private final RunId id;

  JabetRun(JabetRuntime runtime, RunId id) {
    this.runtime = Objects.requireNonNull(runtime, "runtime");
    this.id = Objects.requireNonNull(id, "id");
  }

  public RunId id() {
    return id;
  }

  /**
   * Waits for the run to finish wherever it finishes, see {@link JabetRuntime#awaitResult(RunId)}.
   *
   * @return completes with status, blackboard and failure; fails if the run is unknown, the library
   *     detects a misuse while ticking or the runtime is or gets closed
   */
  public CompletableFuture<FinishedRun<BB>> awaitResult() {
    return runtime.awaitResult(id);
  }

  /**
   * Delivers an event to the run, see {@link JabetRuntime#signal}.
   *
   * @return false if the run is unknown or has finished
   */
  public boolean signal(Object event) {
    return runtime.signal(id, event);
  }

  /**
   * Cancels whatever is running in the tree and ends the run as {@code CANCELLED}, see
   * {@link JabetRuntime#cancel}.
   *
   * @return false if the run is unknown or has finished
   */
  public boolean cancel() {
    return runtime.cancel(id);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof JabetRun<?> run && run.runtime == runtime && run.id.equals(id);
  }

  @Override
  public int hashCode() {
    return id.hashCode();
  }

  @Override
  public String toString() {
    return "JabetRun[" + id.id() + "]";
  }
}
