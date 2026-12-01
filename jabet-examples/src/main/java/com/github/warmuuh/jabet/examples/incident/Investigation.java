package com.github.warmuuh.jabet.examples.incident;

import com.github.warmuuh.jabet.agentic.HumanResponse;
import com.github.warmuuh.jabet.agentic.LlmUsage;
import com.github.warmuuh.jabet.agentic.LlmUsageTracking;
import com.github.warmuuh.jabet.agentic.Verdict;
import java.util.ArrayList;
import java.util.List;

/**
 * Blackboard of one incident investigation. Only the run's thread touches it. With persistence it
 * is stored as JSON, so fields are not final: Jackson fills them on decoding (it silently skips final
 * fields without setter).
 */
public class Investigation implements LlmUsageTracking {

  private String incidentId;
  private Incident incident;
  private List<ChatMessage> chat = new ArrayList<>();
  private Hypothesis hypothesis;
  private List<Evidence> evidence = new ArrayList<>();
  private List<String> disproven = new ArrayList<>();
  private Hypothesis rootCause;
  private String confirmedBy;
  private boolean aborted;
  private LlmUsage llmUsage = LlmUsage.NONE;

  @Override
  public LlmUsage getLlmUsage() {
    return llmUsage;
  }

  @Override
  public void setLlmUsage(LlmUsage llmUsage) {
    this.llmUsage = llmUsage;
  }

  public Investigation() {
  }

  public Investigation(String incidentId) {
    this.incidentId = incidentId;
  }

  public String getIncidentId() {
    return incidentId;
  }

  public Incident getIncident() {
    return incident;
  }

  public void setIncident(Incident incident) {
    this.incident = incident;
  }

  public String channelId() {
    return incident.channelId();
  }

  public List<ChatMessage> getChat() {
    return chat;
  }

  public void addChatHistory(ChatHistory history) {
    chat.addAll(history.messages());
  }

  public Hypothesis getHypothesis() {
    return hypothesis;
  }

  /** Starts testing a new hypothesis: evidence of the previous one is dropped. */
  public void setHypothesis(Hypothesis hypothesis) {
    this.hypothesis = hypothesis;
    evidence.clear();
  }

  public List<Evidence> getEvidence() {
    return evidence;
  }

  public void addEvidence(Evidence finding) {
    evidence.add(finding);
  }

  public List<String> getDisproven() {
    return disproven;
  }

  /** Proven hypotheses become the root cause; disproven ones are remembered for the next proposal. */
  public void recordVerdict(Verdict verdict) {
    if (verdict.holds()) {
      rootCause = hypothesis;
    } else {
      disproven.add(hypothesis.statement() + " (" + verdict.reason() + ")");
    }
  }

  public Hypothesis getRootCause() {
    return rootCause;
  }

  public String getConfirmedBy() {
    return confirmedBy;
  }

  public void confirm(HumanResponse response) {
    confirmedBy = response.approved() ? response.responder() : null;
  }

  public boolean isAborted() {
    return aborted;
  }

  public void abort() {
    aborted = true;
  }
}
