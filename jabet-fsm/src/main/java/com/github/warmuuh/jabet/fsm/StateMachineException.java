package com.github.warmuuh.jabet.fsm;

import com.github.warmuuh.jabet.exception.JabetExecutionException;
import lombok.experimental.StandardException;

/**
 * A state machine could not go on at run time; the subtypes say why. Recorded as the run's
 * {@code Failure}.
 */
@StandardException
public class StateMachineException extends JabetExecutionException {
}
