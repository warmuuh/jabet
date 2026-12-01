package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.util.UUID;

/** Identifies one run of a tree, i.e. one {@link TreeState}. */
public record RunId(String id) implements Serializable {

  public static RunId random() {
    return new RunId(UUID.randomUUID().toString());
  }

  @Override
  public String toString() {
    return id;
  }
}
