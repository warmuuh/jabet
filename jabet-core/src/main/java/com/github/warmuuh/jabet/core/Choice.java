package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.util.List;

/**
 * Input of the decision of a {@link JabetChoose}: the situation and the options, i.e. the labels of
 * the children (or their node ids, if unlabeled). The decision returns the 0-based index of the
 * option to run.
 */
public record Choice(String situation, List<String> options) implements Serializable {

  public Choice {
    options = List.copyOf(options);
  }
}
