package com.github.warmuuh.jabet.agentic;

/**
 * A {@link HumanConversation} for tests and demos, e.g. with {@link InMemoryHumanChannel}.
 *
 * @param name tells conversations apart, e.g. to check which run asked
 */
public record InMemoryConversation(String name) implements HumanConversation {
}
