package com.github.warmuuh.jabet.spi;

import java.util.List;

/**
 * Holders and waiters of one key of a semaphore, see {@link RunStore#permitStatus}.
 *
 * @param limit the limit resolved by the most recent acquire of the key
 * @param waiters in queue order, the next to get a slot first
 */
public record PermitStatus(String name, String key, int limit, List<PermitHolder> holders,
    List<PermitHolder> waiters) {

  public PermitStatus {
    holders = List.copyOf(holders);
    waiters = List.copyOf(waiters);
  }
}
