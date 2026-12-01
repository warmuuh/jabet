package com.github.warmuuh.jabet.examples.incident;

import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.agentic.Verdict;
import java.util.stream.Collectors;

/** The prompts of the agent; everything a call needs is in the prompt, as it may run on another pod. */
final class Prompts {

  static final String SYSTEM = """
      You are an SRE investigating a production incident. Work hypothesis-driven: propose one \
      concrete, testable root cause at a time and change direction when evidence disproves it.""";

  private Prompts() {
  }

  static LlmPrompt<Hypothesis> proposeHypothesis(Investigation investigation) {
    return LlmPrompt.of(SYSTEM, """
        Incident: %s (service %s)
        Incident channel:
        %s
        Disproven so far: %s

        Propose the most likely root cause that is not disproven yet, as 'statement' and the \
        affected 'service'.""".formatted(
        investigation.getIncident().title(), investigation.getIncident().service(),
        investigation.getChat().stream().map(m -> "- " + m.author() + ": " + m.text())
            .collect(Collectors.joining("\n")),
        investigation.getDisproven().isEmpty() ? "none" : String.join("; ", investigation.getDisproven())),
        Hypothesis.class);
  }

  static LlmPrompt<Verdict> evaluate(Investigation investigation) {
    return LlmPrompt.of(SYSTEM, """
        Hypothesis: %s
        Evidence:
        %s

        Statement to judge: the evidence proves the hypothesis.""".formatted(
        investigation.getHypothesis().statement(),
        investigation.getEvidence().stream().map(e -> "- " + e.source() + ": " + e.finding())
            .collect(Collectors.joining("\n"))), Verdict.class);
  }

  static String confirmation(Investigation investigation) {
    return "Root cause of " + investigation.getIncident().title() + ": "
        + investigation.getRootCause().statement() + ". Confirm?";
  }
}
