package com.github.warmuuh.jabet.fsm;

import lombok.experimental.StandardException;

/**
 * A {@code goToOneOf} transition chose a state outside its declared targets, e.g. an LLM proposed
 * a state it may not go to.
 */
@StandardException
public class IllegalTransitionException extends StateMachineException {
}
