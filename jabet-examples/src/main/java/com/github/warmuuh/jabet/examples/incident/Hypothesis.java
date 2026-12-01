package com.github.warmuuh.jabet.examples.incident;

/** A possible root cause, proposed by the LLM. */
public record Hypothesis(String statement, String service) {
}
