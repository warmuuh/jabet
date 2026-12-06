package com.github.warmuuh.jabet.core;

/** A node that owns a {@link Local}'s value: it keeps the value in its memory in a run. */
sealed interface LocalScope permits JabetWithLocal, JabetForEach, JabetRepeat,
    JabetOnFailure {

  Object read(TreeState treeState);

  void write(TreeState treeState, Object value);
}
