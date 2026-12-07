package com.github.warmuuh.jabet.exception;

import lombok.experimental.StandardException;

/** A {@code semaphore} node didn't get a slot within the permit's {@code acquireTimeout}. */
@StandardException
public class PermitTimeoutException extends JabetExecutionException {
}
