package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.util.Objects;

/**
 * Identifies the tree a run belongs to: the name it is registered under and the
 * {@link com.github.warmuuh.jabet.JabetTrees#fingerprint fingerprint} of its structure. Runs and
 * tasks carry it, so that a runtime only resumes a run, or runs a task, with a tree of exactly the
 * same shape; node ids and memory of a persisted state only fit that shape.
 *
 * @param fingerprint empty for data stored before fingerprints existed, which matches no tree
 */
public record TreeRef(String name, String fingerprint) implements Serializable {

  public TreeRef {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(fingerprint, "fingerprint");
  }

  @Override
  public String toString() {
    return name + "#" + fingerprint;
  }
}
