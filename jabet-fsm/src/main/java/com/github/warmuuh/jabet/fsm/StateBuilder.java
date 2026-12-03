package com.github.warmuuh.jabet.fsm;

import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.fsm.StateMachine.EventTransition;
import com.github.warmuuh.jabet.fsm.StateMachine.Exit;
import com.github.warmuuh.jabet.fsm.StateMachine.State;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * Declares one state of a {@link StateMachine}: what it does ({@link #run}) and where it goes
 * next. After the body succeeds, the {@code goTo} transitions are checked in order and the first
 * that matches is taken. Events declared with {@link #on} preempt the body; if no {@code goTo}
 * matches, the state waits for them.
 */
public final class StateBuilder<BB, S extends Enum<S>> {

  private final S state;
  private Consumer<SingleNodeBuilder<BB>> body;
  private final List<Exit<BB, S>> exits = new ArrayList<>();
  private final List<EventTransition<BB, S, ?>> events = new ArrayList<>();
  private S failureTarget;
  private BiConsumer<BB, ? super Failure> bindFailure;

  StateBuilder(S state) {
    this.state = state;
  }

  /**
   * What the state does, e.g. {@code .run(llm.call(Prompts::triage).thenApply(Incident::setSeverity))}.
   * Without a body, the state only evaluates its transitions (a decision state) or waits for its
   * events.
   */
  public StateBuilder<BB, S> run(Consumer<SingleNodeBuilder<BB>> body) {
    if (this.body != null) {
      throw new JabetException("state " + state + " already has a body; wrap the steps in a sequence");
    }
    this.body = Objects.requireNonNull(body, "body");
    return this;
  }

  /** Goes to {@code target} unconditionally: as the only transition, or as the else after guarded ones. */
  public StateBuilder<BB, S> goTo(S target) {
    exits.add(new Exit.Always<>(Objects.requireNonNull(target, "target")));
    return this;
  }

  /** Goes to {@code target} if {@code guard} holds after the body. */
  public StateBuilder<BB, S> goTo(S target, Predicate<BB> guard) {
    return goTo(null, target, guard);
  }

  /** Like {@link #goTo(Enum, Predicate)}, with a label for the guard (shown in diagrams). */
  public StateBuilder<BB, S> goTo(String label, S target, Predicate<BB> guard) {
    exits.add(new Exit.Guarded<>(label, Objects.requireNonNull(target, "target"),
        Objects.requireNonNull(guard, "guard")));
    return this;
  }

  /**
   * Goes to the state {@code choose} returns, which must be one of {@code targets}, e.g. one an LLM
   * proposed and the body wrote to the blackboard. Any other state fails the machine with an
   * {@link IllegalTransitionException}.
   */
  public StateBuilder<BB, S> goToOneOf(Set<S> targets, Function<BB, S> choose) {
    return goToOneOf(null, targets, choose);
  }

  /** Like {@link #goToOneOf(Set, Function)}, with a label (shown in diagrams). */
  public StateBuilder<BB, S> goToOneOf(String label, Set<S> targets, Function<BB, S> choose) {
    if (targets.isEmpty()) {
      throw new JabetException("goToOneOf in state " + state + " needs at least one target");
    }
    exits.add(new Exit.OneOf<>(label, Collections.unmodifiableSet(EnumSet.copyOf(targets)),
        Objects.requireNonNull(choose, "choose")));
    return this;
  }

  /**
   * Goes to {@code target} if the body fails; the failure is cleared. Without it, a failing body
   * fails the whole machine.
   */
  public StateBuilder<BB, S> onFailure(S target) {
    return onFailure(target, (blackboard, failure) -> { });
  }

  /**
   * Like {@link #onFailure(Enum)}, and {@code bind} writes the body's {@link Failure} to the
   * blackboard first (null if it failed without an error), e.g. to tell the next state why.
   */
  public StateBuilder<BB, S> onFailure(S target, BiConsumer<BB, ? super Failure> bind) {
    if (failureTarget != null) {
      throw new JabetException("state " + state + " already has an onFailure transition");
    }
    this.failureTarget = Objects.requireNonNull(target, "target");
    this.bindFailure = Objects.requireNonNull(bind, "bind");
    return this;
  }

  /**
   * Goes to {@code target} as soon as an event of {@code type} arrives for the run while in this
   * state (see {@code JabetRuntime.signal}); a running body is cancelled.
   */
  public <E> StateBuilder<BB, S> on(Class<E> type, S target) {
    return on(null, type, (blackboard, event) -> true, (blackboard, event) -> { }, target);
  }

  /** Like {@link #on(Class, Enum)}, but only for events that match; the others stay in the inbox. */
  public <E> StateBuilder<BB, S> on(Class<E> type, BiPredicate<BB, ? super E> matches, S target) {
    return on(null, type, matches, (blackboard, event) -> { }, target);
  }

  /** Like {@link #on(Class, BiPredicate, Enum)}, and {@code apply} writes the event to the blackboard. */
  public <E> StateBuilder<BB, S> on(Class<E> type, BiPredicate<BB, ? super E> matches,
      BiConsumer<BB, ? super E> apply, S target) {
    return on(null, type, matches, apply, target);
  }

  /** Like {@link #on(Class, BiPredicate, Enum)}, with a label (shown in diagrams). */
  public <E> StateBuilder<BB, S> on(String label, Class<E> type, BiPredicate<BB, ? super E> matches,
      S target) {
    return on(label, type, matches, (blackboard, event) -> { }, target);
  }

  /** Like {@link #on(Class, BiPredicate, BiConsumer, Enum)}, with a label (shown in diagrams). */
  public <E> StateBuilder<BB, S> on(String label, Class<E> type, BiPredicate<BB, ? super E> matches,
      BiConsumer<BB, ? super E> apply, S target) {
    events.add(new EventTransition<>(label, Objects.requireNonNull(type, "type"),
        Objects.requireNonNull(matches, "matches"), Objects.requireNonNull(apply, "apply"),
        Objects.requireNonNull(target, "target")));
    return this;
  }

  State<BB, S> build() {
    return new State<>(state, body, List.copyOf(exits), List.copyOf(events), failureTarget, bindFailure);
  }
}
