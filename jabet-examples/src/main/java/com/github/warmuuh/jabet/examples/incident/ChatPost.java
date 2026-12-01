package com.github.warmuuh.jabet.examples.incident;

/** A message the agent posts to the incident channel. */
public record ChatPost(String channelId, String text) {
}
