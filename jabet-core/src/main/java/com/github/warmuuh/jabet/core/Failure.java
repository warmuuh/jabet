package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.spi.TaskStatus;
import java.io.Serializable;
import java.util.concurrent.CompletionException;

/**
 * Why a node failed with an error: user code threw, or the node's task failed or got lost. A plain
 * {@link TickResult#FAILURE} (a condition that doesn't hold, an action returning FAILURE) has no
 * failure. Nodes record it in the run's {@link TreeState#recordFailure TreeState}, so it is
 * persisted with the run, shown on {@code FinishedRun} and readable by {@code onFailure} handlers.
 *
 * @param nodeId the node that failed; null if the runtime itself failed the run (e.g. a codec error)
 * @param type class name of the exception, if known
 * @param message the exception's message, may be null
 */
public record Failure(NodeId nodeId, FailureKind kind, String type, String message)
    implements Serializable {

  public boolean isTransient() {
    return kind == FailureKind.TRANSIENT;
  }

  /** Failure of {@code nodeId} because of {@code error}; see {@link #kindOf}. */
  public static Failure of(NodeId nodeId, Throwable error) {
    Throwable cause = unwrap(error);
    return new Failure(nodeId, kindOf(cause), cause.getClass().getName(), cause.getMessage());
  }

  /** Failure of {@code nodeId} because its task failed. */
  public static Failure of(NodeId nodeId, TaskStatus.Failed failed) {
    return new Failure(nodeId, failed.kind(), failed.type(), failed.message());
  }

  /** {@link FailureKind#TRANSIENT} if the error or one of its causes is a {@link TransientException}. */
  public static FailureKind kindOf(Throwable error) {
    for (Throwable current = error; current != null; current = current.getCause()) {
      if (current instanceof TransientException) {
        return FailureKind.TRANSIENT;
      }
      if (current.getCause() == current) {
        break;
      }
    }
    return FailureKind.ERROR;
  }

  /** Strips the wrappers the library adds around user exceptions. */
  public static Throwable unwrap(Throwable error) {
    Throwable current = error;
    while ((current instanceof WorkFailedException || current instanceof CompletionException)
        && current.getCause() != null) {
      current = current.getCause();
    }
    return current;
  }

  @Override
  public String toString() {
    return (nodeId == null ? "run" : nodeId.id()) + ": " + kind
        + (type == null ? "" : " " + type) + (message == null ? "" : ": " + message);
  }
}
