package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.TreeState;

/** Turns run state and task values into strings for a {@link RunStore} or distributed executor. */
public interface JabetCodec {

  String encodeState(TreeState state);

  TreeState decodeState(String encoded);

  String encodeBlackboard(Object blackboard);

  <BB> BB decodeBlackboard(String encoded, Class<BB> type);

  /**
   * Checks that blackboards of {@code type} survive encoding, e.g. that no field is written but
   * silently skipped when decoding. The runtime calls it when a tree is registered, so a bad
   * blackboard fails at startup instead of losing data when a run moves to another pod.
   *
   * @throws com.github.warmuuh.jabet.exception.JabetException describing what would be lost
   */
  default void checkBlackboardType(Class<?> type) {
  }

  /** Encodes a task input or result, including enough type information to decode it again. */
  String encodeValue(Object value);

  Object decodeValue(String encoded);
}
