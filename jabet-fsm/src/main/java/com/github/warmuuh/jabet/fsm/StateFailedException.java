package com.github.warmuuh.jabet.fsm;

import lombok.experimental.StandardException;

/** A state's body failed without an error (a plain {@code FAILURE}) and the state has no {@code onFailure} transition. */
@StandardException
public class StateFailedException extends StateMachineException {
}
