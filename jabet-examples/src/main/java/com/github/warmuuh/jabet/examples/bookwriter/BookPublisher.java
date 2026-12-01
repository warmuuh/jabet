package com.github.warmuuh.jabet.examples.bookwriter;

import java.io.IOException;

/** Publishes a finished book; runs as task work, so it may run on another pod. */
@FunctionalInterface
public interface BookPublisher {

  /** Publishes the book and returns where it went, e.g. a file path. */
  String publish(Book book) throws IOException;
}
