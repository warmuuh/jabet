package com.github.warmuuh.jabet.examples.bookwriter;

import java.util.List;
import java.util.stream.Collectors;

/** The book's title and its chapters in reading order. */
public record BookOutline(String title, List<ChapterOutline> chapterOutlines) {

  String describe() {
    return "Title: " + title + "\n" + chapterOutlines.stream()
        .map(chapter -> chapter.title() + "\n" + chapter.content())
        .collect(Collectors.joining("\n\n"));
  }
}
