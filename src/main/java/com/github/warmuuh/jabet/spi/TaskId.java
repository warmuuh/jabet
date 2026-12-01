package com.github.warmuuh.jabet.spi;

import java.io.Serializable;
import java.util.UUID;

/** Handle of a task submitted to a {@link TaskExecutor}; stored in node memory instead of a future. */
public record TaskId(String id) implements Serializable {

  public static TaskId random() {
    return new TaskId(UUID.randomUUID().toString());
  }

  @Override
  public String toString() {
    return id;
  }
}
