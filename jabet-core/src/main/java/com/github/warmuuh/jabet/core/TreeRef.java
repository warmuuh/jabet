package com.github.warmuuh.jabet.core;

import java.io.Serializable;
import java.util.Objects;

/**
 * Identifies the tree a run belongs to: the name and version it is registered under and the
 * {@link com.github.warmuuh.jabet.JabetTrees#fingerprint fingerprint} of its structure. Runs and
 * tasks carry it, so that a runtime only resumes a run, or runs a task, with exactly the tree
 * version it started with; node ids and memory of a persisted state only fit that tree.
 *
 * @param version starts at 1; a run stays on the version it started with
 * @param fingerprint empty for data stored before fingerprints existed, which matches no tree
 */
public record TreeRef(String name, int version, String fingerprint) implements Serializable {

  public TreeRef {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(fingerprint, "fingerprint");
    if (version < 1) {
      throw new IllegalArgumentException("version of tree " + name + " must be at least 1, was " + version);
    }
  }

  @Override
  public String toString() {
    return name + "@" + version + "#" + fingerprint;
  }
}
