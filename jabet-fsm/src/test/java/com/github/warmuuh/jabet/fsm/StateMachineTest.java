package com.github.warmuuh.jabet.fsm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.fsm.Transition.Kind;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class StateMachineTest {

  enum Phase { TRIAGE, INVESTIGATE, AWAIT_APPROVAL, REMEDIATE, ESCALATE, DONE, ABORTED }

  record Approval(boolean approved, String by) {}

  record Cancel() {}

  static final class Incident {
    Phase phase;
    boolean severe;
    String findings;
    String approvedBy;
    Phase proposed;
    Failure failure;
    final List<String> log = new ArrayList<>();

    Phase getPhase() {
      return phase;
    }

    void setPhase(Phase phase) {
      this.phase = phase;
    }
  }

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final Incident incident = new Incident();
  private final TreeState treeState = new TreeState();

  private static StateMachine<Incident, Phase> machine() {
    return StateMachine.<Incident, Phase>over(Incident::getPhase, Incident::setPhase)
        .initial(Phase.TRIAGE)
        .finalStates(Phase.DONE, Phase.ABORTED);
  }

  private JabetNode<Incident, ?> tree(StateMachine<Incident, Phase> machine) {
    return Jabet.tree(services, root -> root.subtree("incident", machine.fragment()));
  }

  private TickResult tick(JabetNode<Incident, ?> tree) {
    return tree.onTick(incident, treeState);
  }

  @Test
  void runsStatesUntilFinalStateAndReportsTransitions() {
    // given
    List<String> transitions = new ArrayList<>();
    JabetNode<Incident, ?> tree = tree(machine()
        .onTransition((bb, from, to) -> transitions.add(from + "->" + to))
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.action(bb -> bb.severe = true))
            .goTo("severe", Phase.INVESTIGATE, bb -> bb.severe)
            .goTo(Phase.DONE))
        .state(Phase.INVESTIGATE, s -> s
            .run(n -> n.action(bb -> bb.log.add("investigate")))
            .goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.phase).isEqualTo(Phase.DONE);
    assertThat(incident.log).containsExactly("investigate");
    assertThat(transitions).containsExactly("null->TRIAGE", "TRIAGE->INVESTIGATE", "INVESTIGATE->DONE");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void takesElseWhenNoGuardHolds() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .goTo(Phase.INVESTIGATE, bb -> bb.severe)
            .goTo(Phase.ABORTED))
        .state(Phase.INVESTIGATE, s -> s.goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.phase).isEqualTo(Phase.ABORTED);
  }

  @Test
  void resumesInTheStateTheBlackboardHolds() {
    // given
    incident.phase = Phase.INVESTIGATE;
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.action(bb -> bb.log.add("triage")))
            .goTo(Phase.INVESTIGATE))
        .state(Phase.INVESTIGATE, s -> s
            .run(n -> n.action(bb -> bb.log.add("investigate")))
            .goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.log).containsExactly("investigate");
  }

  @Test
  void waitsInStateWhileItsBodyRuns() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.asyncAction(bb -> "alert", alert -> "db overloaded", (bb, findings) -> bb.findings = findings))
            .goTo(Phase.DONE)));

    // when
    TickResult first = tick(tree);
    executor.completeAll();
    TickResult second = tick(tree);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.findings).isEqualTo("db overloaded");
    assertThat(incident.phase).isEqualTo(Phase.DONE);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void decisionStateWithoutBodyOnlyEvaluatesTransitions() {
    // given
    incident.severe = true;
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .goTo(Phase.ESCALATE, bb -> bb.severe)
            .goTo(Phase.DONE))
        .state(Phase.ESCALATE, s -> s
            .run(n -> n.action(bb -> bb.log.add("page")))
            .goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.log).containsExactly("page");
  }

  @Test
  void failingBodyTakesOnFailureTransitionAndClearsFailure() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.action(bb -> {
              throw new IllegalStateException("Grafana down");
            }))
            .onFailure(Phase.ESCALATE, (bb, failure) -> bb.failure = failure)
            .goTo(Phase.DONE))
        .state(Phase.ESCALATE, s -> s
            .run(n -> n.action(bb -> bb.log.add("page: " + bb.failure.message())))
            .goTo(Phase.ABORTED)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.phase).isEqualTo(Phase.ABORTED);
    assertThat(incident.log).containsExactly("page: Grafana down");
    assertThat(treeState.lastFailure()).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failingBodyWithoutOnFailureFailsMachineWithItsError() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.action(bb -> {
              throw new IllegalStateException("Grafana down");
            }))
            .goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(incident.phase).isEqualTo(Phase.TRIAGE);
    assertThat(treeState.lastFailure()).get()
        .returns(IllegalStateException.class.getName(), Failure::type)
        .returns("Grafana down", Failure::message);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void bodyFailingWithoutErrorRecordsStateFailure() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.condition(bb -> bb.severe))
            .goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).get()
        .returns(StateFailedException.class.getName(), Failure::type)
        .returns("state TRIAGE failed", Failure::message);
  }

  @Test
  void failsWhenNoTransitionMatches() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE, bb -> bb.severe)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).get()
        .returns(NoTransitionException.class.getName(), Failure::type)
        .returns("no transition of state TRIAGE matched", Failure::message);
  }

  @Test
  void goesToChosenStateIfItIsAllowed() {
    // given
    incident.proposed = Phase.ABORTED;
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s.goToOneOf(Set.of(Phase.DONE, Phase.ABORTED), bb -> bb.proposed)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.phase).isEqualTo(Phase.ABORTED);
  }

  @Test
  void failsWhenChosenStateIsNotAllowed() {
    // given
    incident.proposed = Phase.REMEDIATE;
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s.goToOneOf(Set.of(Phase.DONE, Phase.ABORTED), bb -> bb.proposed)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(incident.phase).isEqualTo(Phase.TRIAGE);
    assertThat(treeState.lastFailure()).get()
        .returns(IllegalTransitionException.class.getName(), Failure::type)
        .returns("state TRIAGE may only go to one of [DONE, ABORTED], not to REMEDIATE", Failure::message);
  }

  @Test
  void failsAfterMaxTransitions() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .maxTransitions(5)
        .state(Phase.TRIAGE, s -> s
            .goTo(Phase.DONE, bb -> bb.severe)
            .goTo(Phase.INVESTIGATE))
        .state(Phase.INVESTIGATE, s -> s.goTo(Phase.TRIAGE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).get()
        .returns(TooManyTransitionsException.class.getName(), Failure::type)
        .returns("no final state reached after 5 transitions, still in INVESTIGATE", Failure::message);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsWhenBlackboardHoldsUndeclaredState() {
    // given
    incident.phase = Phase.REMEDIATE;
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE)));

    // when
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).get()
        .returns(StateMachineException.class.getName(), Failure::type)
        .returns("state REMEDIATE is neither declared nor final", Failure::message);
  }

  @Test
  void interruptCancelsRunningStateAndGoesToTarget() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.<String, String>asyncAction(bb -> "alert", alert -> "slow", (bb, r) -> { }))
            .goTo(Phase.DONE))
        .interrupt(Cancel.class, Phase.ABORTED));
    tick(tree);
    var task = executor.pendingTasks().getFirst();

    // when
    treeState.addEvent(new Cancel());
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.phase).isEqualTo(Phase.ABORTED);
    assertThat(executor.cancelledTasks()).containsExactly(task);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void interruptToNonFinalStateContinuesThere() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.actionWithResult(bb -> TickResult.RUNNING))
            .goTo(Phase.DONE))
        .state(Phase.ESCALATE, s -> s
            .run(n -> n.action(bb -> bb.log.add("page")))
            .goTo(Phase.ABORTED))
        .interrupt(Cancel.class, Phase.ESCALATE));
    tick(tree);

    // when
    treeState.addEvent(new Cancel());
    treeState.addEvent(new Cancel());
    TickResult result = tick(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.log).containsExactly("page");
    assertThat(incident.phase).isEqualTo(Phase.ABORTED);
  }

  @Test
  void eventPreemptsRunningBody() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s
            .run(n -> n.<String, String>asyncAction(bb -> "alert", alert -> "slow", (bb, r) -> { }))
            .on(Approval.class, (bb, approval) -> approval.approved(),
                (bb, approval) -> bb.approvedBy = approval.by(), Phase.DONE)
            .goTo(Phase.ABORTED)));
    tick(tree);
    var task = executor.pendingTasks().getFirst();

    // when
    treeState.addEvent(new Approval(false, "bob"));
    TickResult afterRejection = tick(tree);
    treeState.addEvent(new Approval(true, "alice"));
    TickResult afterApproval = tick(tree);

    // then
    assertThat(afterRejection).isEqualTo(TickResult.RUNNING); // didn't match
    assertThat(afterApproval).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.approvedBy).isEqualTo("alice");
    assertThat(incident.phase).isEqualTo(Phase.DONE);
    assertThat(executor.cancelledTasks()).containsExactly(task);
    assertThat(treeState.eventsSnapshot()).containsExactly(new Approval(false, "bob"));
  }

  @Test
  void waitsForEventsWhenNoTransitionMatchesAfterBody() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.AWAIT_APPROVAL, s -> s
            .run(n -> n.action(bb -> bb.log.add("ask")))
            .goTo(Phase.DONE, bb -> bb.approvedBy != null)
            .on(Approval.class, (bb, approval) -> approval.approved(), Phase.REMEDIATE)
            .on(Approval.class, (bb, approval) -> !approval.approved(), Phase.ABORTED))
        .state(Phase.REMEDIATE, s -> s
            .run(n -> n.action(bb -> bb.log.add("fix")))
            .goTo(Phase.DONE))
        .initial(Phase.AWAIT_APPROVAL));

    // when
    TickResult first = tick(tree);
    TickResult stillWaiting = tick(tree);
    treeState.addEvent(new Approval(true, "alice"));
    TickResult afterApproval = tick(tree);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(stillWaiting).isEqualTo(TickResult.RUNNING);
    assertThat(afterApproval).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.log).containsExactly("ask", "fix");
    assertThat(incident.phase).isEqualTo(Phase.DONE);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void stateWithOnlyEventsWaitsForThem() {
    // given
    JabetNode<Incident, ?> tree = tree(machine()
        .state(Phase.TRIAGE, s -> s.on(Cancel.class, Phase.ABORTED)));

    // when
    TickResult first = tick(tree);
    treeState.addEvent(new Cancel());
    TickResult second = tick(tree);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(second).isEqualTo(TickResult.SUCCESS);
    assertThat(incident.phase).isEqualTo(Phase.ABORTED);
  }

  @Test
  void listsStatesAndTransitions() {
    // given
    StateMachine<Incident, Phase> machine = machine()
        .state(Phase.TRIAGE, s -> s
            .goTo("severe", Phase.INVESTIGATE, bb -> bb.severe)
            .goTo(Phase.DONE))
        .state(Phase.INVESTIGATE, s -> s
            .run(n -> n.action(bb -> { }))
            .onFailure(Phase.ESCALATE)
            .on(Approval.class, Phase.DONE)
            .goTo(Phase.DONE))
        .state(Phase.ESCALATE, s -> s.goToOneOf(Set.of(Phase.ABORTED, Phase.INVESTIGATE), bb -> bb.proposed))
        .interrupt(Cancel.class, Phase.ABORTED);

    // when
    List<Transition<Phase>> transitions = machine.transitions();

    // then
    assertThat(machine.states()).containsExactly(Phase.TRIAGE, Phase.INVESTIGATE, Phase.ESCALATE);
    assertThat(transitions).containsExactly(
        new Transition<>(Phase.TRIAGE, Phase.INVESTIGATE, Kind.GUARDED, "severe"),
        new Transition<>(Phase.TRIAGE, Phase.DONE, Kind.ALWAYS, null),
        new Transition<>(Phase.INVESTIGATE, Phase.DONE, Kind.ALWAYS, null),
        new Transition<>(Phase.INVESTIGATE, Phase.ESCALATE, Kind.FAILURE, null),
        new Transition<>(Phase.INVESTIGATE, Phase.DONE, Kind.EVENT, "Approval"),
        new Transition<>(Phase.ESCALATE, Phase.INVESTIGATE, Kind.CHOSEN, null),
        new Transition<>(Phase.ESCALATE, Phase.ABORTED, Kind.CHOSEN, null),
        new Transition<>(Phase.TRIAGE, Phase.ABORTED, Kind.INTERRUPT, "Cancel"),
        new Transition<>(Phase.INVESTIGATE, Phase.ABORTED, Kind.INTERRUPT, "Cancel"),
        new Transition<>(Phase.ESCALATE, Phase.ABORTED, Kind.INTERRUPT, "Cancel"));
  }

  @Test
  void rendersMermaidDiagram() {
    // given
    StateMachine<Incident, Phase> machine = machine()
        .state(Phase.TRIAGE, s -> s
            .goTo("severe", Phase.INVESTIGATE, bb -> bb.severe)
            .goTo(Phase.DONE))
        .state(Phase.INVESTIGATE, s -> s
            .run(n -> n.action(bb -> { }))
            .onFailure(Phase.ABORTED)
            .goTo(Phase.DONE))
        .interrupt(Cancel.class, Phase.ABORTED);

    // when
    String mermaid = machine.toMermaid();

    // then
    assertThat(mermaid).isEqualTo("""
        stateDiagram-v2
            [*] --> TRIAGE
            TRIAGE --> INVESTIGATE : severe
            TRIAGE --> DONE : else
            INVESTIGATE --> DONE
            INVESTIGATE --> ABORTED : failure
            TRIAGE --> ABORTED : Cancel
            INVESTIGATE --> ABORTED : Cancel
            DONE --> [*]
            ABORTED --> [*]
        """);
  }

  @Test
  void rejectsInvalidDefinitions() {
    assertInvalid(StateMachine.<Incident, Phase>over(Incident::getPhase, Incident::setPhase)
        .finalStates(Phase.DONE).state(Phase.TRIAGE, s -> s.goTo(Phase.DONE)), "state machine has no initial state");
    assertInvalid(StateMachine.<Incident, Phase>over(Incident::getPhase, Incident::setPhase)
        .initial(Phase.TRIAGE).state(Phase.TRIAGE, s -> s.goTo(Phase.DONE)), "state machine has no final states");
    assertInvalid(machine(), "initial state TRIAGE is not declared");
    assertInvalid(machine().maxTransitions(0).state(Phase.TRIAGE, s -> s.goTo(Phase.DONE)),
        "state machine needs maxTransitions >= 1, got 0");
    assertInvalid(machine().initial(Phase.DONE), "initial state DONE is final");
    assertInvalid(machine()
            .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE))
            .state(Phase.DONE, s -> s.goTo(Phase.ABORTED)),
        "final state DONE must not be declared with state(...)");
    assertInvalid(machine()
            .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE))
            .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE)),
        "state TRIAGE is declared twice");
    assertInvalid(machine().state(Phase.TRIAGE, s -> s.goTo(Phase.INVESTIGATE)),
        "state TRIAGE goes to INVESTIGATE, which is neither declared nor final");
    assertInvalid(machine()
            .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE))
            .interrupt(Cancel.class, Phase.ESCALATE),
        "interrupt Cancel goes to ESCALATE, which is neither declared nor final");
    assertInvalid(machine().state(Phase.TRIAGE, s -> s.run(n -> n.action(bb -> { }))),
        "state TRIAGE has no transitions");
    assertInvalid(machine().state(Phase.TRIAGE, s -> s.onFailure(Phase.ABORTED).goTo(Phase.DONE)),
        "state TRIAGE has onFailure but no body");
    assertInvalid(machine().state(Phase.TRIAGE, s -> s
            .goTo(Phase.DONE)
            .goTo(Phase.ABORTED, bb -> bb.severe)),
        "state TRIAGE has transitions after an unconditional one; they can never fire");
    assertInvalid(machine()
            .state(Phase.TRIAGE, s -> s.goTo(Phase.DONE))
            .state(Phase.ESCALATE, s -> s.goTo(Phase.DONE)),
        "state ESCALATE is not reachable from initial state TRIAGE");
    assertInvalid(machine()
            .state(Phase.TRIAGE, s -> s.goTo(Phase.INVESTIGATE))
            .state(Phase.INVESTIGATE, s -> s.goTo(Phase.TRIAGE)),
        "no final state is reachable from initial state TRIAGE");
  }

  @Test
  void rejectsSecondBody() {
    assertThatThrownBy(() -> machine().state(Phase.TRIAGE, s -> s
        .run(n -> n.action(bb -> { }))
        .run(n -> n.action(bb -> { }))))
        .isInstanceOf(JabetException.class)
        .hasMessage("state TRIAGE already has a body; wrap the steps in a sequence");
  }

  private static void assertInvalid(StateMachine<Incident, Phase> machine, String message) {
    assertThatThrownBy(machine::fragment)
        .isInstanceOf(JabetException.class)
        .hasMessageContaining(message);
  }
}
