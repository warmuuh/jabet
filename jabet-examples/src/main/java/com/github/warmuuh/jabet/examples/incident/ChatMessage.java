package com.github.warmuuh.jabet.examples.incident;

/** A message in the incident channel; new messages arrive as run events. */
public record ChatMessage(String author, String text) {

  public boolean isFalseAlarm() {
    return text.toLowerCase().contains("false alarm");
  }
}
