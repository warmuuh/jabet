package com.github.warmuuh.jabet.examples.bookwriter;

import java.util.List;
import java.util.stream.Collectors;

/** The finished book, handed to the {@link BookPublisher}. */
public record Book(BookRequest request, String title, List<Chapter> chapters) {

  /** The book as markdown. */
  public String text() {
    return "# " + title + "\n" + request.goal() + "\n\n" + chapters.stream()
        .map(chapter -> "## " + chapter.title() + "\n" + chapter.content())
        .collect(Collectors.joining("\n\n"));
  }
}
