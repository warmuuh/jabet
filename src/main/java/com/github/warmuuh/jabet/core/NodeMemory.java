package com.github.warmuuh.jabet.core;

import java.io.Serializable;

public interface NodeMemory extends Serializable {
  record EmptyNodeMemory() implements NodeMemory {}

  static EmptyNodeMemory empty() {
    return new EmptyNodeMemory();
  }
}
