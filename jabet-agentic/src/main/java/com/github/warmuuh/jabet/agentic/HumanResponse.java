package com.github.warmuuh.jabet.agentic;

/**
 * A human's answer, signalled to the run with {@code runtime.signal(runId, response)}.
 *
 * @param name the {@link HumanRequest#name()} this answers
 * @param approved the decision for approvals; true for inputs
 * @param answer free text: the input, or an optional comment on an approval
 * @param responder who answered, e.g. a Slack user name
 */
public record HumanResponse(String name, boolean approved, String answer, String responder) {

  public static HumanResponse approve(String name, String responder) {
    return new HumanResponse(name, true, null, responder);
  }

  public static HumanResponse reject(String name, String responder, String reason) {
    return new HumanResponse(name, false, reason, responder);
  }

  public static HumanResponse answer(String name, String answer, String responder) {
    return new HumanResponse(name, true, answer, responder);
  }
}
