package com.github.warmuuh.jabet.examples.incident;

import java.util.List;

/**
 * Messages read from the incident channel. A record instead of a plain {@code List<ChatMessage>}
 * because it is a task result: the JSON codec would lose the element type of a bare list.
 */
public record ChatHistory(List<ChatMessage> messages) {
}
