package com.github.warmuuh.jabet.agentic;

/**
 * A human's answer, signalled to the run with {@code runtime.signal(request.runId(), response)}.
 *
 * @param requestId the {@link HumanRequest#requestId()} this answers
 * @param approved the decision for approvals; true for inputs
 * @param answer free text: the input, or an optional comment on an approval
 * @param responder who answered, e.g. a Slack user name
 */
public record HumanResponse(String requestId, boolean approved, String answer, String responder) {

  public static HumanResponse approve(HumanRequest request, String responder) {
    return new HumanResponse(request.requestId(), true, null, responder);
  }

  public static HumanResponse reject(HumanRequest request, String responder, String reason) {
    return new HumanResponse(request.requestId(), false, reason, responder);
  }

  public static HumanResponse answer(HumanRequest request, String answer, String responder) {
    return new HumanResponse(request.requestId(), true, answer, responder);
  }
}
