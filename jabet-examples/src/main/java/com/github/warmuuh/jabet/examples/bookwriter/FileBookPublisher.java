package com.github.warmuuh.jabet.examples.bookwriter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Saves books as markdown files into {@code <directory>/books}. */
public record FileBookPublisher(Path directory) implements BookPublisher {

  @Override
  public String publish(Book book) throws IOException {
    String fileName = book.title()
        .replaceAll("[<>:\"|*?/\\\\]", "_")
        .replace(" ", "_")
        .toLowerCase(Locale.ROOT) + ".md";
    Path file = directory.resolve("books").resolve(fileName);
    Files.createDirectories(file.getParent());
    Files.writeString(file, book.text());
    return file.toString();
  }
}
