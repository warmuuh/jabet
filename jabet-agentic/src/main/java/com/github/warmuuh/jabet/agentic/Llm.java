package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.builder.CompositeBuilder;
import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.Choice;
import com.github.warmuuh.jabet.core.TickResult;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * LLM fragments, added with {@code .subtree(...)}; their nodes have kind {@code llm},
 * {@code llm-agent}, {@code llm-condition} or {@code llm-selector}. Calls run as async tasks: the tick isn't
 * blocked, reactive guards can cancel them, and with a distributed executor they run on any pod.
 * If the blackboard implements {@link LlmUsageTracking}, every call adds the tokens it used; see
 * {@link #budget}.
 *
 * <pre>{@code
 * .subtree(Llm.call(llm,
 *     bb -> LlmPrompt.of(SYSTEM, "Incident: " + bb.summary() + "\nPropose a root cause hypothesis."),
 *     Hypothesis.class,
 *     Incident::addHypothesis))
 * .subtree(Llm.condition(llm,
 *     bb -> LlmPrompt.user("Does this evidence confirm the hypothesis? " + bb.evidence()),
 *     Incident::recordVerdict))
 * }</pre>
 */
public final class Llm {

  static final String VERDICT_INSTRUCTION =
      "Answer whether the statement holds, as 'holds' (true or false) with a short 'reason'.";
  static final String SELECTOR_INSTRUCTION =
      "Pick the option that is most promising for the situation. "
          + "Answer with the 0-based 'option' index and a short 'reason'.";

  private Llm() {
  }

  /** Calls the LLM and applies its answer, converted to {@code type}, to the blackboard. */
  public static <BB, T> Consumer<SingleNodeBuilder<BB>> call(LlmClient client,
      Function<BB, LlmPrompt> prompt, Class<T> type, BiConsumer<BB, T> apply) {
    return fragment -> fragment.asyncAction(prompt, p -> client.completeWithUsage(p, type),
        tracked(apply)).kind("llm");
  }

  /**
   * Like {@link #call}, but the LLM may call {@code tools} (e.g. Grafana or Kibana clients with
   * Spring AI {@code @Tool} methods) as often as it needs before answering; the tool-calling loop
   * runs inside the client. The tools are part of the tree, so every pod builds them itself.
   */
  public static <BB, T> Consumer<SingleNodeBuilder<BB>> agent(LlmClient client, Object[] tools,
      Function<BB, LlmPrompt> prompt, Class<T> type, BiConsumer<BB, T> apply) {
    LlmClient withTools = client.withTools(tools);
    return fragment -> fragment.asyncAction(prompt, p -> withTools.completeWithUsage(p, type),
        tracked(apply)).kind("llm-agent");
  }

  /**
   * The LLM picks which one of the {@code options} (by their labels) to run for the situation;
   * only that one runs and its result is the result. Label every option.
   */
  public static <BB> Consumer<SingleNodeBuilder<BB>> selector(LlmClient client,
      Function<BB, String> situation, Consumer<CompositeBuilder<BB>> options) {
    return fragment -> fragment
        .choose(situation,
            choice -> client.completeWithUsage(selectionPrompt(choice), Selection.class),
            (blackboard, result) -> {
              LlmUsageTracking.record(blackboard, result.usage());
              return result.value().option();
            },
            options)
        .kind("llm-selector");
  }

  static LlmPrompt selectionPrompt(Choice choice) {
    StringBuilder user = new StringBuilder("Situation:\n").append(choice.situation()).append("\n\nOptions:");
    for (int i = 0; i < choice.options().size(); i++) {
      user.append("\n").append(i).append(". ").append(choice.options().get(i));
    }
    return new LlmPrompt(SELECTOR_INSTRUCTION, user.toString());
  }

  /** Calls the LLM and applies its text answer to the blackboard. */
  public static <BB> Consumer<SingleNodeBuilder<BB>> text(LlmClient client,
      Function<BB, LlmPrompt> prompt, BiConsumer<BB, String> apply) {
    return fragment -> fragment.<LlmPrompt, LlmResult<String>>asyncAction(prompt,
        client::completeWithUsage, tracked(apply)).kind("llm");
  }

  /** LLM as judge: succeeds if the LLM's {@link Verdict} holds, fails otherwise. */
  public static <BB> Consumer<SingleNodeBuilder<BB>> condition(LlmClient client,
      Function<BB, LlmPrompt> question) {
    return condition(client, question, (blackboard, verdict) -> { });
  }

  /** Like {@link #condition(LlmClient, Function)}, and hands the verdict to {@code onVerdict}. */
  public static <BB> Consumer<SingleNodeBuilder<BB>> condition(LlmClient client,
      Function<BB, LlmPrompt> question, BiConsumer<BB, Verdict> onVerdict) {
    return fragment -> fragment.asyncActionWithResult(
        question.andThen(Llm::withVerdictInstruction),
        p -> client.completeWithUsage(p, Verdict.class),
        (blackboard, result) -> {
          LlmUsageTracking.record(blackboard, result.usage());
          onVerdict.accept(blackboard, result.value());
          return result.value().holds() ? TickResult.SUCCESS : TickResult.FAILURE;
        })
        .kind("llm-condition");
  }

  /**
   * Runs {@code body} while the blackboard's {@link LlmUsageTracking#getLlmUsage() usage} stays
   * below {@code maxTokens}: a reactive guard checks it every tick and cancels the body (the
   * fragment fails) once the budget is used up. A call's usage is only known when it finishes, so
   * the call that crosses the budget still completes; calls still running then are cancelled.
   * Kind {@code llm-budget}.
   */
  public static <BB extends LlmUsageTracking> Consumer<SingleNodeBuilder<BB>> budget(long maxTokens,
      Consumer<SingleNodeBuilder<BB>> body) {
    if (maxTokens < 1) {
      throw new IllegalArgumentException("maxTokens must be >= 1, was " + maxTokens);
    }
    return fragment -> fragment
        .reactiveSequence(guarded -> guarded
            .condition(blackboard -> blackboard.getLlmUsage() == null
                || blackboard.getLlmUsage().totalTokens() < maxTokens)
            .label("within " + maxTokens + " tokens")
            .subtree(body))
        .kind("llm-budget");
  }

  private static <BB, T> BiConsumer<BB, LlmResult<T>> tracked(BiConsumer<BB, T> apply) {
    return (blackboard, result) -> {
      LlmUsageTracking.record(blackboard, result.usage());
      apply.accept(blackboard, result.value());
    };
  }

  private static LlmPrompt withVerdictInstruction(LlmPrompt prompt) {
    String system = prompt.system() == null ? VERDICT_INSTRUCTION
        : prompt.system() + "\n\n" + VERDICT_INSTRUCTION;
    return new LlmPrompt(system, prompt.user());
  }
}
