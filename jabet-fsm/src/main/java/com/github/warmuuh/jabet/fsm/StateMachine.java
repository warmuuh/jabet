package com.github.warmuuh.jabet.fsm;

import com.github.warmuuh.jabet.builder.CompositeBuilder;
import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.builder.NodeBuilder;
import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.fsm.Transition.Kind;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A state machine declared as data and compiled into core nodes, added to a tree with
 * {@code .subtree(machine.fragment())}. The current state is an enum in the blackboard; each state
 * has a body (any fragment) and transitions, which are checked when the tree is built.
 *
 * <pre>{@code
 * StateMachine<Incident, Phase> incident = StateMachine
 *     .over(Incident::getPhase, Incident::setPhase)
 *     .initial(Phase.TRIAGE)
 *     .finalStates(Phase.DONE, Phase.ABORTED)
 *     .maxTransitions(20)
 *     .state(Phase.TRIAGE, s -> s
 *         .run(llm.call(Prompts::triage).thenApply(Incident::setSeverity))
 *         .goTo("severe", Phase.INVESTIGATE, Incident::isSevere)   // guarded, first match wins
 *         .goTo(Phase.DONE))                                       // unguarded = else
 *     .state(Phase.INVESTIGATE, s -> s
 *         .run(llm.withTools(grafana).call(Prompts::investigate).thenApply(Incident::setFindings))
 *         .onFailure(Phase.ESCALATE)
 *         .on(Approval.class, (bb, approval) -> approval.approved(), Phase.REMEDIATE))
 *     ...
 *     .interrupt(Cancel.class, Phase.ABORTED);              // preempts whatever state is running
 *
 * Jabet.tree(services, root -> root.subtree("incident", incident.fragment()));
 * }</pre>
 *
 * <p>A state runs its body, then takes the first of its {@code goTo} transitions that matches.
 * {@link StateBuilder#on Events} of the state and {@link #interrupt interrupts} of the machine
 * preempt a running body (cancelling its tasks); if no {@code goTo} matches, a state with events
 * waits for them. A body that fails takes the {@code onFailure} transition (clearing the failure)
 * or fails the machine. The machine succeeds when it reaches a final state and fails with a
 * recorded {@link Failure} otherwise, e.g. a {@link TooManyTransitionsException} after
 * {@link #maxTransitions} transitions. If the state is null when the machine starts, it enters
 * {@link #initial}; otherwise it resumes in the state the blackboard holds.
 *
 * <p>The tree it builds (node kind {@code state-machine} at the top, {@code state} for states):
 * <pre>
 * OnFailure [state-machine]          handler: TooManyTransitionsException after maxTransitions
 * ├── RepeatWhile                    while not final; enters initial if the state is null
 * │   └── ReactiveSelector "interrupts"            (only with interrupts)
 * │       ├── PollEvent "interrupt Cancel → ABORTED"
 * │       └── Selector "dispatch"
 * │           ├── Sequence "TRIAGE" [state]
 * │           │   ├── Condition "in TRIAGE"
 * │           │   ├── OnFailure "body"          the body; handler: the onFailure transition
 * │           │   └── Selector "transitions"    goTos, then else / wait / NoTransitionException
 * │           ├── Sequence "AWAIT_APPROVAL" [state]
 * │           │   ├── Condition "in AWAIT_APPROVAL"
 * │           │   └── ReactiveSelector "events"   (only with on(...))
 * │           │       ├── PollEvent "on Approval → REMEDIATE"
 * │           │       └── Sequence "run"        body and transitions as above
 * │           └── Action "unknown state"
 * └── Action "failed"
 * </pre>
 *
 * <p>The state lives in the blackboard and a running body keeps its memory in the run's state, so
 * a run can wait in a state across restarts and pod takeovers. The machine is part of the tree's
 * structure: changing it (states, transitions, events) changes the tree's fingerprint, so register
 * the changed tree as a new version; runs in progress stay on the old one. Every visit of a state
 * starts clean: {@code once} caches in a body don't carry over to the next visit.
 *
 * <p>Instances are immutable: every method returns a new definition. {@link #states()},
 * {@link #transitions()} and {@link #toMermaid()} describe the machine for docs and tooling.
 *
 * @param <BB> blackboard type
 * @param <S> the states, an enum
 */
public final class StateMachine<BB, S extends Enum<S>> {

  /** Default bound of {@link #maxTransitions(int)}. */
  public static final int DEFAULT_MAX_TRANSITIONS = 100;

  /** Called for every transition, including entering the initial state ({@code from} is null). */
  @FunctionalInterface
  public interface TransitionListener<BB, S> {
    void onTransition(BB blackboard, S from, S to);
  }

  sealed interface Exit<BB, S extends Enum<S>> {

    record Always<BB, S extends Enum<S>>(S target) implements Exit<BB, S> {}

    record Guarded<BB, S extends Enum<S>>(String label, S target, Predicate<BB> guard)
        implements Exit<BB, S> {}

    record OneOf<BB, S extends Enum<S>>(String label, Set<S> targets, Function<BB, S> choose)
        implements Exit<BB, S> {}

    default boolean unconditional() {
      return !(this instanceof Guarded);
    }
  }

  record EventTransition<BB, S extends Enum<S>, E>(String label, Class<E> type,
      BiPredicate<BB, ? super E> matches, BiConsumer<BB, ? super E> apply, S target) {

    String describe() {
      return label != null ? label : type.getSimpleName();
    }
  }

  record State<BB, S extends Enum<S>>(S state, Consumer<SingleNodeBuilder<BB>> body,
      List<Exit<BB, S>> exits, List<EventTransition<BB, S, ?>> events, S failureTarget,
      BiConsumer<BB, ? super Failure> bindFailure) {

    boolean hasElse() {
      return exits.stream().anyMatch(Exit::unconditional);
    }
  }

  private final Function<BB, S> get;
  private final BiConsumer<BB, S> set;
  private S initial;
  private List<S> finalStates = List.of();
  private int maxTransitions = DEFAULT_MAX_TRANSITIONS;
  private List<State<BB, S>> states = List.of();
  private List<EventTransition<BB, S, ?>> interrupts = List.of();
  private TransitionListener<BB, S> onTransition = (blackboard, from, to) -> { };

  private StateMachine(Function<BB, S> get, BiConsumer<BB, S> set) {
    this.get = Objects.requireNonNull(get, "get");
    this.set = Objects.requireNonNull(set, "set");
  }

  private StateMachine<BB, S> copy() {
    StateMachine<BB, S> copy = new StateMachine<>(get, set);
    copy.initial = initial;
    copy.finalStates = finalStates;
    copy.maxTransitions = maxTransitions;
    copy.states = states;
    copy.interrupts = interrupts;
    copy.onTransition = onTransition;
    return copy;
  }

  /**
   * A state machine whose current state is read with {@code get} and written with {@code set},
   * e.g. {@code StateMachine.over(Incident::getPhase, Incident::setPhase)}.
   */
  public static <BB, S extends Enum<S>> StateMachine<BB, S> over(Function<BB, S> get,
      BiConsumer<BB, S> set) {
    return new StateMachine<>(get, set);
  }

  /** The state the machine enters if the blackboard holds none. Must be declared with {@link #state}. */
  public StateMachine<BB, S> initial(S initial) {
    StateMachine<BB, S> copy = copy();
    copy.initial = Objects.requireNonNull(initial, "initial");
    return copy;
  }

  /** The states in which the machine succeeds. They have no body and are not declared with {@link #state}. */
  @SafeVarargs
  public final StateMachine<BB, S> finalStates(S... finalStates) {
    StateMachine<BB, S> copy = copy();
    copy.finalStates = List.copyOf(new LinkedHashSet<>(Arrays.asList(finalStates)));
    return copy;
  }

  /**
   * Fails the machine with a {@link TooManyTransitionsException} once it made {@code max}
   * transitions without reaching a final state (default {@value #DEFAULT_MAX_TRANSITIONS}); keeps a
   * machine whose states finish synchronously from cycling forever inside one tick.
   */
  public StateMachine<BB, S> maxTransitions(int max) {
    StateMachine<BB, S> copy = copy();
    copy.maxTransitions = max;
    return copy;
  }

  /** Declares a state: its body and transitions (see {@link StateBuilder}). */
  public StateMachine<BB, S> state(S state, Consumer<StateBuilder<BB, S>> definition) {
    StateBuilder<BB, S> builder = new StateBuilder<>(Objects.requireNonNull(state, "state"));
    definition.accept(builder);
    StateMachine<BB, S> copy = copy();
    copy.states = append(states, builder.build());
    return copy;
  }

  /**
   * Global transition: an event of {@code type} that arrives for the run cancels the running state
   * (including its tasks) and goes to {@code target}. Ignored while the machine is in
   * {@code target} already.
   */
  public <E> StateMachine<BB, S> interrupt(Class<E> type, S target) {
    return interrupt(null, type, (blackboard, event) -> true, (blackboard, event) -> { }, target);
  }

  /** Like {@link #interrupt(Class, Enum)}, but only for events that match; the others stay in the inbox. */
  public <E> StateMachine<BB, S> interrupt(Class<E> type, BiPredicate<BB, ? super E> matches,
      S target) {
    return interrupt(null, type, matches, (blackboard, event) -> { }, target);
  }

  /** Like {@link #interrupt(Class, BiPredicate, Enum)}, and {@code apply} writes the event to the blackboard. */
  public <E> StateMachine<BB, S> interrupt(Class<E> type, BiPredicate<BB, ? super E> matches,
      BiConsumer<BB, ? super E> apply, S target) {
    return interrupt(null, type, matches, apply, target);
  }

  /** Like {@link #interrupt(Class, BiPredicate, Enum)}, with a label (shown in diagrams). */
  public <E> StateMachine<BB, S> interrupt(String label, Class<E> type,
      BiPredicate<BB, ? super E> matches, S target) {
    return interrupt(label, type, matches, (blackboard, event) -> { }, target);
  }

  /** Like {@link #interrupt(Class, BiPredicate, BiConsumer, Enum)}, with a label (shown in diagrams). */
  public <E> StateMachine<BB, S> interrupt(String label, Class<E> type,
      BiPredicate<BB, ? super E> matches, BiConsumer<BB, ? super E> apply, S target) {
    StateMachine<BB, S> copy = copy();
    copy.interrupts = append(interrupts, new EventTransition<>(label,
        Objects.requireNonNull(type, "type"), Objects.requireNonNull(matches, "matches"),
        Objects.requireNonNull(apply, "apply"), Objects.requireNonNull(target, "target")));
    return copy;
  }

  /**
   * Calls {@code listener} on the ticking thread for every transition, after the new state is set,
   * e.g. to keep a history that tells an LLM what it already tried. Replaces an earlier listener.
   */
  public StateMachine<BB, S> onTransition(TransitionListener<BB, S> listener) {
    StateMachine<BB, S> copy = copy();
    copy.onTransition = Objects.requireNonNull(listener, "listener");
    return copy;
  }

  public S initial() {
    return initial;
  }

  public List<S> finalStates() {
    return finalStates;
  }

  /** The declared (non-final) states, in declaration order. */
  public List<S> states() {
    return states.stream().map(State::state).toList();
  }

  /** All declared transitions, by state in declaration order, then the interrupts. */
  public List<Transition<S>> transitions() {
    List<Transition<S>> transitions = new ArrayList<>();
    for (State<BB, S> state : states) {
      for (Exit<BB, S> exit : state.exits()) {
        switch (exit) {
          case Exit.Guarded<BB, S> guarded ->
              transitions.add(new Transition<>(state.state(), guarded.target(), Kind.GUARDED, guarded.label()));
          case Exit.Always<BB, S> always ->
              transitions.add(new Transition<>(state.state(), always.target(), Kind.ALWAYS, null));
          case Exit.OneOf<BB, S> oneOf -> oneOf.targets().forEach(target ->
              transitions.add(new Transition<>(state.state(), target, Kind.CHOSEN, oneOf.label())));
        }
      }
      if (state.failureTarget() != null) {
        transitions.add(new Transition<>(state.state(), state.failureTarget(), Kind.FAILURE, null));
      }
      for (EventTransition<BB, S, ?> event : state.events()) {
        transitions.add(new Transition<>(state.state(), event.target(), Kind.EVENT, event.describe()));
      }
    }
    for (EventTransition<BB, S, ?> interrupt : interrupts) {
      for (State<BB, S> state : states) {
        if (state.state() != interrupt.target()) {
          transitions.add(new Transition<>(state.state(), interrupt.target(), Kind.INTERRUPT,
              interrupt.describe()));
        }
      }
    }
    return List.copyOf(transitions);
  }

  /** The machine as Mermaid state diagram ({@code stateDiagram-v2}), e.g. for docs. */
  public String toMermaid() {
    StringBuilder out = new StringBuilder("stateDiagram-v2\n");
    if (initial != null) {
      out.append("    [*] --> ").append(initial.name()).append('\n');
    }
    Set<S> guardedSeen = new LinkedHashSet<>();
    for (Transition<S> transition : transitions()) {
      String label = switch (transition.kind()) {
        case GUARDED -> transition.label() != null ? transition.label() : "guard";
        case ALWAYS -> guardedSeen.contains(transition.from()) ? "else" : null;
        case CHOSEN -> transition.label() != null ? transition.label() : "chosen";
        case FAILURE -> "failure";
        case EVENT, INTERRUPT -> transition.label();
      };
      if (transition.kind() == Kind.GUARDED) {
        guardedSeen.add(transition.from());
      }
      out.append("    ").append(transition.from().name()).append(" --> ").append(transition.to().name());
      if (label != null) {
        out.append(" : ").append(label);
      }
      out.append('\n');
    }
    for (S finalState : finalStates) {
      out.append("    ").append(finalState.name()).append(" --> [*]\n");
    }
    return out.toString();
  }

  /**
   * Checks the definition and throws a {@link JabetException} that names the problem: missing
   * initial or final states, states declared twice or as final, transitions to undeclared states,
   * states without transitions, guarded transitions after an unconditional one (they could never
   * fire), {@code onFailure} without a body, unreachable states, no reachable final state, or
   * {@code maxTransitions < 1}. {@link #fragment()} calls it.
   */
  public StateMachine<BB, S> validate() {
    if (initial == null) {
      throw new JabetException("state machine has no initial state");
    }
    if (finalStates.isEmpty()) {
      throw new JabetException("state machine has no final states");
    }
    if (maxTransitions < 1) {
      throw new JabetException("state machine needs maxTransitions >= 1, got " + maxTransitions);
    }
    if (finalStates.contains(initial)) {
      throw new JabetException("initial state " + initial + " is final");
    }
    Map<S, State<BB, S>> declared = new EnumMap<>(initial.getDeclaringClass());
    for (State<BB, S> state : states) {
      if (finalStates.contains(state.state())) {
        throw new JabetException("final state " + state.state() + " must not be declared with state(...)");
      }
      if (declared.put(state.state(), state) != null) {
        throw new JabetException("state " + state.state() + " is declared twice");
      }
      validateState(state);
    }
    if (!declared.containsKey(initial)) {
      throw new JabetException("initial state " + initial + " is not declared");
    }
    List<Transition<S>> transitions = transitions();
    for (EventTransition<BB, S, ?> interrupt : interrupts) {
      requireKnown(declared, interrupt.target(), "interrupt " + interrupt.describe());
    }
    for (Transition<S> transition : transitions) {
      requireKnown(declared, transition.to(), "state " + transition.from());
    }
    Set<S> reachable = reachableFromInitial(transitions);
    for (S state : declared.keySet()) {
      if (!reachable.contains(state)) {
        throw new JabetException("state " + state + " is not reachable from initial state " + initial);
      }
    }
    if (finalStates.stream().noneMatch(reachable::contains)) {
      throw new JabetException("no final state is reachable from initial state " + initial);
    }
    return this;
  }

  private void validateState(State<BB, S> state) {
    if (state.exits().isEmpty() && state.events().isEmpty()) {
      throw new JabetException("state " + state.state() + " has no transitions");
    }
    if (state.failureTarget() != null && state.body() == null) {
      throw new JabetException("state " + state.state() + " has onFailure but no body");
    }
    for (int i = 0; i < state.exits().size() - 1; i++) {
      if (state.exits().get(i).unconditional()) {
        throw new JabetException("state " + state.state() + " has transitions after an unconditional"
            + " one; they can never fire");
      }
    }
  }

  private void requireKnown(Map<S, State<BB, S>> declared, S target, String source) {
    if (!declared.containsKey(target) && !finalStates.contains(target)) {
      throw new JabetException(source + " goes to " + target + ", which is neither declared nor final");
    }
  }

  private Set<S> reachableFromInitial(List<Transition<S>> transitions) {
    Set<S> reachable = EnumSet.of(initial);
    Deque<S> open = new ArrayDeque<>(List.of(initial));
    while (!open.isEmpty()) {
      S from = open.pop();
      for (Transition<S> transition : transitions) {
        if (transition.from() == from && reachable.add(transition.to())) {
          open.push(transition.to());
        }
      }
    }
    return reachable;
  }

  /** Validates the machine and returns it as fragment, for {@code .subtree("label", machine.fragment())}. */
  public Fragment<BB> fragment() {
    validate();
    Set<S> finals = Collections.unmodifiableSet(EnumSet.copyOf(finalStates));
    Set<S> declared = Collections.unmodifiableSet(EnumSet.copyOf(states()));
    int max = maxTransitions;
    return machine -> machine
        .onFailure(
            loop -> loop.repeatWhile(blackboard -> enterOrContinue(blackboard, finals), max,
                iteration -> iteration(iteration, declared)),
            (failure, failed) -> failed.actionWithResult("failed", blackboard -> {
              if (failure.get() == null) { // every other way to fail records a failure
                throw new TooManyTransitionsException("no final state reached after " + max
                    + " transitions, still in " + get.apply(blackboard));
              }
              return TickResult.FAILURE;
            }))
        .kind("state-machine");
  }

  private boolean enterOrContinue(BB blackboard, Set<S> finals) {
    S state = get.apply(blackboard);
    if (state == null) {
      transition(blackboard, null, initial);
      state = initial;
    }
    return !finals.contains(state);
  }

  private void transition(BB blackboard, S from, S to) {
    set.accept(blackboard, to);
    onTransition.onTransition(blackboard, from, to);
  }

  private void iteration(SingleNodeBuilder<BB> node, Set<S> declared) {
    if (interrupts.isEmpty()) {
      dispatch(node, declared);
      return;
    }
    node.reactiveSelector("interrupts", alternatives -> {
      for (EventTransition<BB, S, ?> interrupt : interrupts) {
        poll(alternatives, "interrupt ", interrupt, blackboard -> get.apply(blackboard) != interrupt.target());
      }
      dispatch(alternatives, declared);
    });
  }

  private <B extends NodeBuilder<BB, B>> void dispatch(B node, Set<S> declared) {
    node.selector("dispatch", dispatch -> {
      states.forEach(state -> state(dispatch, state));
      dispatch.actionWithResult("unknown state", blackboard -> {
        S state = get.apply(blackboard);
        if (declared.contains(state)) {
          return TickResult.FAILURE; // the state failed, its failure is recorded
        }
        throw new StateMachineException("state " + state + " is neither declared nor final");
      });
    });
  }

  private void state(CompositeBuilder<BB> dispatch, State<BB, S> state) {
    dispatch.sequence(state.state().name(), steps -> {
      steps.condition("in " + state.state(), blackboard -> get.apply(blackboard) == state.state());
      if (state.events().isEmpty()) {
        work(steps, state);
      } else {
        steps.reactiveSelector("events", alternatives -> {
          for (EventTransition<BB, S, ?> event : state.events()) {
            poll(alternatives, "on ", event, blackboard -> get.apply(blackboard) == state.state());
          }
          alternatives.sequence("run", run -> work(run, state));
        });
      }
    }).kind("state");
  }

  /** The body (if any), then the transitions. */
  private void work(CompositeBuilder<BB> steps, State<BB, S> state) {
    if (state.body() != null) {
      body(steps, state);
    }
    transitions(steps, state);
  }

  private void body(CompositeBuilder<BB> steps, State<BB, S> state) {
    S target = state.failureTarget();
    if (target != null) {
      // the target state is outside the handler, so the failure goes to the blackboard
      steps.onFailure("body", state.body(), (failure, handler) -> handler
          .action("→ " + target, blackboard -> {
            state.bindFailure().accept(blackboard, failure.get());
            transition(blackboard, state.state(), target);
          }));
    } else {
      // record plain FAILUREs too, so that the machine can tell them from too many transitions
      steps.onFailure("body", state.body(), (failure, failed) -> failed
          .actionWithResult("failed", blackboard -> {
            if (failure.get() == null) {
              throw new StateFailedException("state " + state.state() + " failed");
            }
            return TickResult.FAILURE;
          }));
    }
  }

  private void transitions(CompositeBuilder<BB> steps, State<BB, S> state) {
    S from = state.state();
    steps.selector("transitions", transitions -> {
      // the body's onFailure transition already left the state
      transitions.condition("left " + from, blackboard -> get.apply(blackboard) != from);
      for (Exit<BB, S> exit : state.exits()) {
        switch (exit) {
          case Exit.Guarded<BB, S> guarded -> transitions.sequence(branch -> {
            if (guarded.label() != null) {
              branch.condition(guarded.label(), guarded.guard());
            } else {
              branch.condition(guarded.guard());
            }
            branch.action("→ " + guarded.target(),
                blackboard -> transition(blackboard, from, guarded.target()));
          });
          case Exit.Always<BB, S> always -> transitions.action("→ " + always.target(),
              blackboard -> transition(blackboard, from, always.target()));
          case Exit.OneOf<BB, S> oneOf -> transitions.action("→ one of " + oneOf.targets(), blackboard -> {
            S to = oneOf.choose().apply(blackboard);
            if (to == null || !oneOf.targets().contains(to)) {
              throw new IllegalTransitionException("state " + from + " may only go to one of "
                  + oneOf.targets() + ", not to " + to);
            }
            transition(blackboard, from, to);
          });
        }
      }
      if (!state.hasElse()) {
        if (!state.events().isEmpty()) {
          transitions.actionWithResult("wait for events", blackboard -> TickResult.RUNNING);
        } else {
          transitions.action("no transition", blackboard -> {
            throw new NoTransitionException("no transition of state " + from + " matched");
          });
        }
      }
    });
  }

  private <E, B extends NodeBuilder<BB, B>> void poll(B node, String prefix,
      EventTransition<BB, S, E> event, Predicate<BB> active) {
    node.pollEvent(prefix + event.describe() + " → " + event.target(), event.type(),
        (blackboard, received) -> active.test(blackboard) && event.matches().test(blackboard, received),
        (blackboard, received) -> {
          S from = get.apply(blackboard);
          event.apply().accept(blackboard, received);
          transition(blackboard, from, event.target());
          return TickResult.SUCCESS;
        });
  }

  private static <T> List<T> append(List<T> list, T element) {
    List<T> copy = new ArrayList<>(list);
    copy.add(element);
    return List.copyOf(copy);
  }
}
