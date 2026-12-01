package com.github.warmuuh.jabet.examples.bookwriter;

/** What book to write. */
public record BookRequest(String topic, String goal, int wordsPerChapter) {

  String describe() {
    return """
        Topic: %s
        Goal: %s
        Maximum words per chapter: %d""".formatted(topic, goal, wordsPerChapter);
  }
}
