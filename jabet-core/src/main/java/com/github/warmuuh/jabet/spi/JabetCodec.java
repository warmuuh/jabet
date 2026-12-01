package com.github.warmuuh.jabet.spi;

import com.github.warmuuh.jabet.core.TreeState;

/** Turns run state and task values into strings for a {@link RunStore} or distributed executor. */
public interface JabetCodec {

  String encodeState(TreeState state);

  TreeState decodeState(String encoded);

  String encodeBlackboard(Object blackboard);

  <BB> BB decodeBlackboard(String encoded, Class<BB> type);

  /** Encodes a task input or result, including enough type information to decode it again. */
  String encodeValue(Object value);

  Object decodeValue(String encoded);
}
