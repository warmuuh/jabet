package com.github.warmuuh.jabet.agentic;

/** Answer of an LLM selector, see {@link Llm#selector}. */
public record Selection(int option, String reason) {
}
