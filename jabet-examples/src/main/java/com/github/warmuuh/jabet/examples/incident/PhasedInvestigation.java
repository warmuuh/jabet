package com.github.warmuuh.jabet.examples.incident;

import com.github.warmuuh.jabet.agentic.HumanConversation;

/**
 * Blackboard of {@link IncidentStateMachineAgent}: an investigation plus the phase the state
 * machine is in.
 */
public class PhasedInvestigation extends Investigation {

  /** The states of {@link IncidentStateMachineAgent}. */
  public enum Phase {
    LOAD, HYPOTHESIZE, GATHER_EVIDENCE, EVALUATE, CONFIRM, REPORT, ESCALATE, FALSE_ALARM,
    RESOLVED, ESCALATED, STOPPED
  }

  private Phase phase;

  public PhasedInvestigation() {
  }

  public PhasedInvestigation(String incidentId, HumanConversation humanConversation) {
    super(incidentId, humanConversation);
  }

  public Phase getPhase() {
    return phase;
  }

  public void setPhase(Phase phase) {
    this.phase = phase;
  }
}
