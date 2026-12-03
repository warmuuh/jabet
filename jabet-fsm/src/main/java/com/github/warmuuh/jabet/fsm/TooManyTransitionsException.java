package com.github.warmuuh.jabet.fsm;

import lombok.experimental.StandardException;

/** The state machine made {@code maxTransitions} transitions without reaching a final state. */
@StandardException
public class TooManyTransitionsException extends StateMachineException {
}
