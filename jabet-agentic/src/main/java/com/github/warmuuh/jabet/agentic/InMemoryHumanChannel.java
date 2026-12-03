package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * {@link HumanChannel} for tests and demos: collects requests and notifications of any
 * {@link HumanConversation} (e.g. {@link InMemoryConversation}) and keeps the conversation as it is;
 * the test answers requests through the runtime.
 */
public final class InMemoryHumanChannel implements HumanChannel {

  private final List<HumanRequest> requests = new CopyOnWriteArrayList<>();
  private final List<HumanNotification> notifications = new CopyOnWriteArrayList<>();

  @Override
  public HumanConversation send(HumanRequest request) {
    requests.add(request);
    return request.conversation();
  }

  @Override
  public HumanConversation notify(HumanNotification notification) {
    notifications.add(notification);
    return notification.conversation();
  }

  /** All requests sent so far, oldest first. */
  public List<HumanRequest> requests() {
    return List.copyOf(requests);
  }

  /** All notifications sent so far, oldest first. */
  public List<HumanNotification> notifications() {
    return List.copyOf(notifications);
  }

  public boolean approve(JabetRuntime runtime, HumanRequest request, String responder) {
    return runtime.signal(request.runId(), HumanResponse.approve(request, responder));
  }

  public boolean reject(JabetRuntime runtime, HumanRequest request, String responder, String reason) {
    return runtime.signal(request.runId(), HumanResponse.reject(request, responder, reason));
  }

  public boolean answer(JabetRuntime runtime, HumanRequest request, String answer, String responder) {
    return runtime.signal(request.runId(), HumanResponse.answer(request, answer, responder));
  }
}
