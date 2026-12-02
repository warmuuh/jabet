package com.github.warmuuh.jabet.core;

/** What kind of error made a node fail, e.g. to retry only {@link #TRANSIENT} ones. */
public enum FailureKind {

  /** User code threw (or a task failed) and did not mark the error as transient. */
  ERROR,

  /**
   * User code threw a {@link TransientException} (or one caused by it), e.g. for a rate limit or a
   * network timeout: trying again later may help.
   */
  TRANSIENT,

  /** The executor doesn't know the task anymore, e.g. it was lost in a restart. Retrying resubmits it. */
  LOST,

  /** The task was cancelled by someone other than the node, e.g. an operator. */
  CANCELLED
}
