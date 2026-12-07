package com.github.warmuuh.jabet.spi;

/**
 * Outcome of {@link RunStore#acquirePermit}: the holder has a slot now, or waits in the key's queue.
 */
public sealed interface PermitAcquisition {

  /** The holder has a slot (taken now, handed over by a release, or held already). */
  record Granted() implements PermitAcquisition {}

  /** The holder waits; {@code position} is its place in the key's FIFO queue, starting at 1. */
  record Waiting(int position) implements PermitAcquisition {}

  static PermitAcquisition granted() {
    return new Granted();
  }

  static PermitAcquisition waiting(int position) {
    return new Waiting(position);
  }
}
