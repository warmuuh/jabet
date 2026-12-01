package com.github.warmuuh.jabet.agentic;

/**
 * Sends questions to humans (Slack, a web UI, ...). The answer comes back asynchronously: the
 * channel's integration calls {@code runtime.signal(request.runId(), response)} with a
 * {@link HumanResponse} for the request's {@link HumanRequest#name() name}, on any pod.
 *
 * <p>{@link #send} runs as task work, i.e. possibly on another pod than the one that owns the run,
 * and at least once: implementations should tolerate duplicate requests.
 */
public interface HumanChannel {

  void send(HumanRequest request);
}
