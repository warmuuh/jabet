package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * {@link HumanChannel} for tests and demos: collects requests; the test answers them through the
 * runtime.
 */
public final class InMemoryHumanChannel implements HumanChannel {

  private final List<HumanRequest> requests = new CopyOnWriteArrayList<>();

  @Override
  public void send(HumanRequest request) {
    requests.add(request);
  }

  /** All requests sent so far, oldest first. */
  public List<HumanRequest> requests() {
    return List.copyOf(requests);
  }

  public boolean approve(JabetRuntime runtime, HumanRequest request, String responder) {
    return runtime.signal(request.runId(), HumanResponse.approve(request.name(), responder));
  }

  public boolean reject(JabetRuntime runtime, HumanRequest request, String responder, String reason) {
    return runtime.signal(request.runId(), HumanResponse.reject(request.name(), responder, reason));
  }

  public boolean answer(JabetRuntime runtime, HumanRequest request, String answer, String responder) {
    return runtime.signal(request.runId(), HumanResponse.answer(request.name(), answer, responder));
  }
}
