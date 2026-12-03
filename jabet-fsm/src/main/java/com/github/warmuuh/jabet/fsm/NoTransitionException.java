package com.github.warmuuh.jabet.fsm;

import lombok.experimental.StandardException;

/**
 * None of a state's transitions fired after its body succeeded, and the state has no {@code
 * on(...)} events to wait for.
 */
@StandardException
public class NoTransitionException extends StateMachineException {
}
