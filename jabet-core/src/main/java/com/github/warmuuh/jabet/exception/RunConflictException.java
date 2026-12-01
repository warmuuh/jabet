package com.github.warmuuh.jabet.exception;

import lombok.experimental.StandardException;

/** A run was changed or taken over by another runtime since it was loaded. */
@StandardException
public class RunConflictException extends JabetException {
}
