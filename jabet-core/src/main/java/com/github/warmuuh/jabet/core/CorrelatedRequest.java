package com.github.warmuuh.jabet.core;

import java.io.Serializable;

/**
 * Task input of a {@code requestReply} node: the request to send and the id that the reply has to
 * carry. Like every task input, it may be sent to another pod.
 *
 * @param correlationId created by the node for this request; unique per request
 * @param payload what the node's input function read from the blackboard
 */
public record CorrelatedRequest<I>(String correlationId, I payload) implements Serializable {}
