package com.github.warmuuh.jabet.examples.incident;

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

  public PhasedInvestigation(String incidentId) {
    super(incidentId);
  }

  public Phase getPhase() {
    return phase;
  }

  public void setPhase(Phase phase) {
    this.phase = phase;
  }
}
