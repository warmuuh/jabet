package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.TickResult;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * LLM fragments, added with {@code .subtree(...)}. Calls run as async tasks: the tick isn't
 * blocked, reactive guards can cancel them, and with a distributed executor they run on any pod.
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

  private Llm() {
  }

  /** Calls the LLM and applies its answer, converted to {@code type}, to the blackboard. */
  public static <BB, T> Consumer<SingleNodeBuilder<BB>> call(LlmClient client,
      Function<BB, LlmPrompt> prompt, Class<T> type, BiConsumer<BB, T> apply) {
    return fragment -> fragment.asyncAction(prompt, p -> client.complete(p, type), apply);
  }

  /** Calls the LLM and applies its text answer to the blackboard. */
  public static <BB> Consumer<SingleNodeBuilder<BB>> text(LlmClient client,
      Function<BB, LlmPrompt> prompt, BiConsumer<BB, String> apply) {
    return fragment -> fragment.<LlmPrompt, String>asyncAction(prompt, client::complete, apply);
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
        p -> client.complete(p, Verdict.class),
        (blackboard, verdict) -> {
          onVerdict.accept(blackboard, verdict);
          return verdict.holds() ? TickResult.SUCCESS : TickResult.FAILURE;
        });
  }

  private static LlmPrompt withVerdictInstruction(LlmPrompt prompt) {
    String system = prompt.system() == null ? VERDICT_INSTRUCTION
        : prompt.system() + "\n\n" + VERDICT_INSTRUCTION;
    return new LlmPrompt(system, prompt.user());
  }
}
