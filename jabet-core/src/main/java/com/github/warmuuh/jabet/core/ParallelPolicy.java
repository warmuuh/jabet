package com.github.warmuuh.jabet.core;

/** When a {@link JabetParallel} finishes. */
public enum ParallelPolicy {
  /** Succeeds when all children succeed; fails as soon as one fails. */
  REQUIRE_ALL,
  /** Succeeds as soon as one child succeeds; fails when all fail. */
  REQUIRE_ONE,
}
