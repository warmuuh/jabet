package com.github.warmuuh.jabet.core;

import lombok.experimental.StandardException;

/**
 * Thrown by user code (work functions, LLM clients, tools) for errors that may go away when tried
 * again later, e.g. a rate limit or a timeout. The node fails with {@link FailureKind#TRANSIENT},
 * which {@code retry} with {@code RetryPolicy.retryOn(Failure::isTransient)} can retry. An
 * exception <em>caused</em> by a {@code TransientException} counts as transient too.
 */
@StandardException
public class TransientException extends RuntimeException {
}
