package com.github.warmuuh.jabet.agentic;

/** Answer of an LLM judge, see {@link Llm#condition}. */
public record Verdict(boolean holds, String reason) {
}
