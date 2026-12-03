package com.github.warmuuh.jabet.examples.incident;

import static com.github.warmuuh.jabet.examples.incident.IncidentInvestigationAgent.evidence;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.Human;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.Llm;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.ParallelPolicy;
import com.github.warmuuh.jabet.examples.incident.PhasedInvestigation.Phase;
import com.github.warmuuh.jabet.fsm.StateMachine;

/**
 * The incident investigation of {@link IncidentInvestigationAgent} as a declared state machine
 * ({@code jabet-fsm}): the phases and their transitions are data, checked when the tree is built
 * and renderable with {@link StateMachine#toMermaid()}. In addition to the tree version, a rejected
 * root cause or running out of hypotheses escalates to a human instead of failing.
 *
 * <ul>
 *   <li>LOAD → HYPOTHESIZE → GATHER_EVIDENCE → EVALUATE;</li>
 *   <li>EVALUATE: proven → CONFIRM, hypotheses left → HYPOTHESIZE, else → ESCALATE;</li>
 *   <li>CONFIRM → REPORT → RESOLVED; rejected or unanswered → ESCALATE → ESCALATED;</li>
 *   <li>from any state: "false alarm" in the incident channel → FALSE_ALARM → STOPPED.</li>
 * </ul>
 */
public final class IncidentStateMachineAgent {

  public static final String TREE_NAME = "incident-state-machine";
  public static final String ESCALATION = "post-escalation";

  private IncidentStateMachineAgent() {
  }

  /** The state machine, e.g. to render it; {@link #tree} adds it as the tree's root. */
  public static StateMachine<PhasedInvestigation, Phase> machine(LlmClient client, Tools tools,
      HumanChannel humans) {
    Llm<PhasedInvestigation> llm = Llm.using(client);
    return StateMachine.over(PhasedInvestigation::getPhase, PhasedInvestigation::setPhase)
        .initial(Phase.LOAD)
        .finalStates(Phase.RESOLVED, Phase.ESCALATED, Phase.STOPPED)
        .maxTransitions(4 * IncidentInvestigationAgent.MAX_HYPOTHESES + 6)

        .state(Phase.LOAD, s -> s
            .run(load -> load.sequence(steps -> steps
                .asyncAction("load incident", Investigation::getIncidentId,
                    tools.grafana()::incident, Investigation::setIncident)
                .asyncAction("read incident channel", Investigation::channelId,
                    channelId -> new ChatHistory(tools.chat().history(channelId)),
                    Investigation::addChatHistory)))
            .goTo(Phase.HYPOTHESIZE))

        .state(Phase.HYPOTHESIZE, s -> s
            .run(llm.call(Prompts::proposeHypothesis).thenApply(Investigation::setHypothesis))
            .goTo(Phase.GATHER_EVIDENCE))

        .state(Phase.GATHER_EVIDENCE, s -> s
            .run(gather -> gather.parallel(ParallelPolicy.REQUIRE_ALL, evidence -> evidence
                .subtree("grafana metrics", evidence(tools.grafana()::metrics))
                .subtree("honeycomb traces", evidence(tools.honeycomb()::traces))
                .subtree("kibana logs", evidence(tools.kibana()::logs))
                .subtree("github deploys", evidence(tools.github()::recentDeploys))
                .subtree("jira issues", evidence(tools.jira()::relatedIssues))))
            .goTo(Phase.EVALUATE))

        .state(Phase.EVALUATE, s -> s
            .run(llm.call(Prompts::evaluate).thenApply(Investigation::recordVerdict))
            .goTo("proven", Phase.CONFIRM, bb -> bb.getRootCause() != null)
            .goTo("hypotheses left", Phase.HYPOTHESIZE,
                bb -> bb.getDisproven().size() < IncidentInvestigationAgent.MAX_HYPOTHESES)
            .goTo(Phase.ESCALATE))

        .state(Phase.CONFIRM, s -> s
            .run(confirm -> confirm.timeout(IncidentInvestigationAgent.CONFIRMATION_TIMEOUT, wait -> wait
                .subtree(Human.approval(humans, IncidentInvestigationAgent.CONFIRMATION,
                    Prompts::confirmation, Investigation::confirm))))
            .onFailure(Phase.ESCALATE) // rejected or no answer in time
            .goTo(Phase.REPORT))

        .state(Phase.REPORT, s -> s
            .run(Human.notify(humans, IncidentInvestigationAgent.ROOT_CAUSE, bb -> "Root cause: " + bb.getRootCause().statement()
                + " (confirmed by " + bb.getConfirmedBy() + ")"))
            .goTo(Phase.RESOLVED))

        .state(Phase.ESCALATE, s -> s
            .run(Human.notify(humans, ESCALATION, bb -> "No confirmed root cause, paging the on-call engineer. Disproven: "
                + String.join("; ", bb.getDisproven())))
            .goTo(Phase.ESCALATED))

        .state(Phase.FALSE_ALARM, s -> s
            .run(stop -> stop.forceSuccess(optional -> optional // also stop if the message can't be posted
                .subtree(Human.notify(humans, IncidentInvestigationAgent.STOPPED,
                    bb -> "Stopping the investigation: false alarm."))))
            .goTo(Phase.STOPPED))

        .interrupt("false alarm", ChatMessage.class, (bb, message) -> message.isFalseAlarm(),
            (bb, message) -> {
              bb.getChat().add(message);
              bb.abort();
            },
            Phase.FALSE_ALARM);
  }

  public static JabetNode<PhasedInvestigation, ?> tree(JabetServices services, LlmClient client,
      Tools tools, HumanChannel humans) {
    StateMachine<PhasedInvestigation, Phase> machine = machine(client, tools, humans);
    return Jabet.<PhasedInvestigation>tree(services, root -> root
        .subtree("incident investigation", machine.fragment()));
  }
}
