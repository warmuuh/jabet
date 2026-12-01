package com.github.warmuuh.jabet.examples.incident;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.Human;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.Llm;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.ParallelPolicy;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.Work;
import java.time.Duration;
import java.util.function.Consumer;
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

  public static JabetNode<Investigation, ?> tree(JabetServices services, LlmClient llm, Tools tools,
      HumanChannel humans) {
    return Jabet.<Investigation>tree(services, root -> root
        .reactiveSelector(top -> top
            .sequence(abort -> abort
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
            .label("stop on false alarm")
            .sequence(investigate -> investigate
                .asyncAction(Investigation::getIncidentId, tools.grafana()::incident,
                    Investigation::setIncident).label("load incident")
                .asyncAction(Investigation::channelId,
                    channelId -> new ChatHistory(tools.chat().history(channelId)),
                    Investigation::addChatHistory).label("read incident channel")
                .retry(MAX_HYPOTHESES, attempt -> attempt
                    .sequence(cycle -> cycle
                        .subtree(Llm.call(llm, Prompts::proposeHypothesis, Hypothesis.class,
                            Investigation::setHypothesis)).label("propose hypothesis")
                        .parallel(ParallelPolicy.REQUIRE_ALL, evidence -> evidence
                            .subtree(evidence(tools.grafana()::metrics)).label("grafana metrics")
                            .subtree(evidence(tools.honeycomb()::traces)).label("honeycomb traces")
                            .subtree(evidence(tools.kibana()::logs)).label("kibana logs")
                            .subtree(evidence(tools.github()::recentDeploys)).label("github deploys")
                            .subtree(evidence(tools.jira()::relatedIssues)).label("jira issues"))
                        .label("gather evidence")
                        .subtree(Llm.condition(llm, Prompts::evaluate, Investigation::recordVerdict))
                        .label("prove or disprove")))
                .label("hypothesis cycle")
                .timeout(CONFIRMATION_TIMEOUT, wait -> wait
                    .subtree(Human.approval(humans, CONFIRMATION, Prompts::confirmation,
                        Investigation::confirm)))
                .subtree(post(tools, bb -> "Root cause: " + bb.getRootCause().statement()
                    + " (confirmed by " + bb.getConfirmedBy() + ")")).label("post root cause"))
            .label("investigate")));
  }

  /** One evidence source: optional (the investigation goes on without it) and time-boxed. */
  private static Consumer<SingleNodeBuilder<Investigation>> evidence(Work<Hypothesis, Evidence> query) {
    return source -> source
        .forceSuccess(optional -> optional
            .timeout(TOOL_TIMEOUT, bounded -> bounded
                .asyncAction(Investigation::getHypothesis, query, Investigation::addEvidence)));
  }

  private static Consumer<SingleNodeBuilder<Investigation>> post(Tools tools,
      Function<Investigation, String> text) {
    return message -> message.asyncAction(bb -> new ChatPost(bb.channelId(), text.apply(bb)),
        post -> {
          tools.chat().post(post);
          return post;
        }, (bb, post) -> { });
  }
}
