package com.github.warmuuh.jabet.spi;

/** Lifecycle of a persisted run. Only {@link #ACTIVE} runs are ticked or taken over. */
public enum RunStatus {
  ACTIVE,
  SUCCEEDED,
  FAILED,
  CANCELLED,
}
