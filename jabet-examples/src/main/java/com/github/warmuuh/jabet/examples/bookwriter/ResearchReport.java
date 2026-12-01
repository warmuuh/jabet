package com.github.warmuuh.jabet.examples.bookwriter;

import java.util.List;

/** Research findings, for the whole book or one chapter. */
public record ResearchReport(String summary, List<String> keyPoints) {

  String describe() {
    return summary + "\n" + String.join("\n", keyPoints.stream().map(p -> "- " + p).toList());
  }
}
