package com.github.warmuuh.jabet.core;

/** Wraps a checked exception thrown by {@link Work}; the node fails. */
public class WorkFailedException extends RuntimeException {

  public WorkFailedException(Exception cause) {
    super(cause.toString(), cause);
  }
}
