package com.github.warmuuh.jabet.fsm;

/**
 * A declared transition of a {@link StateMachine}, for documentation and tooling (see
 * {@link StateMachine#transitions()}).
 *
 * @param from the state the transition leaves
 * @param to the state it enters
 * @param kind how it is triggered
 * @param label what it says in diagrams, e.g. the guard's label or the event type; null if none
 */
public record Transition<S extends Enum<S>>(S from, S to, Kind kind, String label) {

  public enum Kind {
    /** {@code goTo(target, guard)}: taken after the body if the guard holds. */
    GUARDED,
    /** {@code goTo(target)}: taken after the body if no guarded transition before it was. */
    ALWAYS,
    /** {@code goToOneOf(targets, choose)}: one transition per allowed target. */
    CHOSEN,
    /** {@code onFailure(target)}: taken when the body fails. */
    FAILURE,
    /** {@code on(eventType, ..., target)}: an event that arrives while in {@code from}. */
    EVENT,
    /** {@code interrupt(eventType, ..., target)}: listed once for every state it can leave. */
    INTERRUPT
  }
}
