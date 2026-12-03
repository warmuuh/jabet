package com.github.warmuuh.jabet.examples.incident;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.Human;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.Llm;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.ParallelPolicy;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.Work;
import java.time.Duration;
import java.util.function.Function;

/**
 * Hypothesis-driven incident investigation, triggered for a new Grafana incident:
 * <ol>
 *   <li>load the incident and read what was discussed in the incident channel;</li>
 *   <li>up to {@value #MAX_HYPOTHESES} times: the LLM proposes a hypothesis, Grafana, Honeycomb,
 *       Kibana, GitHub and Jira gather evidence in parallel, and an LLM judge proves or disproves
 *       it; disproven hypotheses feed into the next proposal;</li>
 *   <li>a human confirms the root cause, which is then posted to the channel.</li>
 * </ol>
 * All the time, a chat message saying "false alarm" (signalled to the run as {@link ChatMessage})
 * stops the investigation and cancels running queries.
 */
public final class IncidentInvestigationAgent {

  public static final String TREE_NAME = "incident-investigation";
  public static final String CONFIRMATION = "confirm-root-cause";
  static final int MAX_HYPOTHESES = 4;
  static final Duration TOOL_TIMEOUT = Duration.ofSeconds(30);
  static final Duration CONFIRMATION_TIMEOUT = Duration.ofHours(4);

  private IncidentInvestigationAgent() {
  }

  public static JabetNode<Investigation, ?> tree(JabetServices services, LlmClient client,
      Tools tools, HumanChannel humans) {
    Llm<Investigation> llm = Llm.using(client);
    return Jabet.<Investigation>tree(services, root -> root
        .reactiveSelector(top -> top
            .sequence("stop on false alarm", abort -> abort
                .selector(falseAlarm -> falseAlarm
                    .condition(Investigation::isAborted)
                    .pollEvent(ChatMessage.class, (bb, message) -> {
                      bb.getChat().add(message);
                      if (!message.isFalseAlarm()) {
                        return TickResult.FAILURE;
                      }
                      bb.abort();
                      return TickResult.SUCCESS;
                    }))
                .forceSuccess(optional -> optional // also stop if the incident isn't loaded yet
                    .subtree(post(tools, bb -> "Stopping the investigation: false alarm."))))
            .sequence("investigate", investigate -> investigate
                .asyncAction("load incident", Investigation::getIncidentId,
                    tools.grafana()::incident, Investigation::setIncident)
                .asyncAction("read incident channel", Investigation::channelId,
                    channelId -> new ChatHistory(tools.chat().history(channelId)),
                    Investigation::addChatHistory)
                .retry("hypothesis cycle", MAX_HYPOTHESES, attempt -> attempt
                    .sequence(cycle -> cycle
                        .subtree("propose hypothesis",
                            llm.call(Prompts::proposeHypothesis).thenApply(Investigation::setHypothesis))
                        .parallel("gather evidence", ParallelPolicy.REQUIRE_ALL, evidence -> evidence
                            .subtree("grafana metrics", evidence(tools.grafana()::metrics))
                            .subtree("honeycomb traces", evidence(tools.honeycomb()::traces))
                            .subtree("kibana logs", evidence(tools.kibana()::logs))
                            .subtree("github deploys", evidence(tools.github()::recentDeploys))
                            .subtree("jira issues", evidence(tools.jira()::relatedIssues)))
                        .subtree("prove or disprove",
                            llm.condition(Prompts::evaluate, Investigation::recordVerdict))))
                .timeout(CONFIRMATION_TIMEOUT, wait -> wait
                    .subtree(Human.approval(humans, CONFIRMATION, Prompts::confirmation,
                        Investigation::confirm)))
                .subtree("post root cause", post(tools, bb -> "Root cause: "
                    + bb.getRootCause().statement() + " (confirmed by " + bb.getConfirmedBy() + ")")))));
  }

  /** One evidence source: optional (the investigation goes on without it) and time-boxed. */
  static <BB extends Investigation> Fragment<BB> evidence(Work<Hypothesis, Evidence> query) {
    return source -> source
        .forceSuccess(optional -> optional
            .timeout(TOOL_TIMEOUT, bounded -> bounded
                .asyncAction(Investigation::getHypothesis, query, Investigation::addEvidence)));
  }

  static <BB extends Investigation> Fragment<BB> post(Tools tools, Function<? super BB, String> text) {
    return message -> message.asyncAction(bb -> new ChatPost(bb.channelId(), text.apply(bb)),
        post -> {
          tools.chat().post(post);
          return post;
        }, (bb, post) -> { });
  }
}
