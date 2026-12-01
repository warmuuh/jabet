package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.builder.CompositeBuilder;
import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.Choice;
import com.github.warmuuh.jabet.core.TickResult;
import java.util.Objects;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * LLM fragments on an {@link LlmClient}, added with {@code .subtree(...)}; their nodes have kind
 * {@code llm}, {@code llm-agent} (with tools), {@code llm-condition} or {@code llm-selector}. Calls
 * run as async tasks: the tick isn't blocked, reactive guards can cancel them, and with a
 * distributed executor they run on any pod. The answer is converted to the prompt's
 * {@link LlmPrompt#type() type}. If the blackboard implements {@link LlmUsageTracking}, every call
 * adds the tokens it used; see {@link #budget}.
 *
 * <pre>{@code
 * Llm<Incident> llm = Llm.using(client);
 * ...
 * .subtree("propose hypothesis", llm
 *     .call(bb -> LlmPrompt.of(SYSTEM, "Incident: " + bb.summary() + "\nPropose a root cause.",
 *         Hypothesis.class))
 *     .thenApply(Incident::addHypothesis))
 * .subtree("evaluate", llm.condition(
 *     bb -> LlmPrompt.user("Does this evidence confirm the hypothesis? " + bb.evidence()),
 *     Incident::recordVerdict))
 * }</pre>
 */
public final class Llm<BB> {

  static final String VERDICT_INSTRUCTION =
      "Answer whether the statement holds, as 'holds' (true or false) with a short 'reason'.";
  static final String SELECTOR_INSTRUCTION =
      "Pick the option that is most promising for the situation. "
          + "Answer with the 0-based 'option' index and a short 'reason'.";

  private final LlmClient client;
  private final String callKind;

  private Llm(LlmClient client, String callKind) {
    this.client = Objects.requireNonNull(client, "client");
    this.callKind = callKind;
  }

  /**
   * Fragments that call {@code client}, for trees on blackboard {@code BB}:
   * {@code Llm<Incident> llm = Llm.using(client)}. The blackboard type is bound here so that the
   * lambdas passed to {@link #call} know it.
   */
  public static <BB> Llm<BB> using(LlmClient client) {
    return new Llm<>(client, "llm");
  }

  /**
   * Fragments whose LLM may call {@code tools} (e.g. Grafana or Kibana clients with Spring AI
   * {@code @Tool} methods) as often as it needs before answering; the tool-calling loop runs inside
   * the client ({@link LlmClient#withTools}). Its {@link #call}s have kind {@code llm-agent}. The
   * tools are part of the tree, so every pod builds them itself.
   */
  public Llm<BB> withTools(Object... tools) {
    return new Llm<>(client.withTools(tools), "llm-agent");
  }

  /**
   * Calls the LLM with the prompt; the answer is converted to the prompt's type and applied with
   * {@link Call#thenApply}: {@code llm.call(Prompts::propose).thenApply(Incident::setHypothesis)}.
   */
  public <T> Call<BB, T> call(Function<BB, LlmPrompt<T>> prompt) {
    return new Call<>(this, prompt);
  }

  /** An LLM call that still needs to know what to do with the answer. */
  public static final class Call<BB, T> {

    private final Llm<BB> llm;
    private final Function<BB, LlmPrompt<T>> prompt;

    private Call(Llm<BB> llm, Function<BB, LlmPrompt<T>> prompt) {
      this.llm = llm;
      this.prompt = Objects.requireNonNull(prompt, "prompt");
    }

    /** The call as fragment: {@code apply} writes the answer to the blackboard. */
    public Fragment<BB> thenApply(BiConsumer<BB, T> apply) {
      return fragment -> fragment.<LlmPrompt<T>, LlmResult<T>>asyncAction(prompt,
          llm.client::completeWithUsage, tracked(apply)).kind(llm.callKind);
    }
  }

  /**
   * The LLM picks which one of the {@code options} (by their labels) to run for the situation;
   * only that one runs and its result is the result. Label every option.
   */
  public Fragment<BB> selector(Function<BB, String> situation,
      Consumer<CompositeBuilder<BB>> options) {
    return fragment -> fragment
        .choose(situation,
            choice -> client.completeWithUsage(selectionPrompt(choice)),
            (blackboard, result) -> {
              LlmUsageTracking.record(blackboard, result.usage());
              return result.value().option();
            },
            options)
        .kind("llm-selector");
  }

  static LlmPrompt<Selection> selectionPrompt(Choice choice) {
    StringBuilder user = new StringBuilder("Situation:\n").append(choice.situation()).append("\n\nOptions:");
    for (int i = 0; i < choice.options().size(); i++) {
      user.append("\n").append(i).append(". ").append(choice.options().get(i));
    }
    return LlmPrompt.of(SELECTOR_INSTRUCTION, user.toString(), Selection.class);
  }

  /**
   * LLM as judge: succeeds if the LLM's {@link Verdict} holds, fails otherwise. The answer type of
   * the question doesn't matter, the answer is always a {@code Verdict}.
   */
  public Fragment<BB> condition(Function<BB, ? extends LlmPrompt<?>> question) {
    return condition(question, (blackboard, verdict) -> { });
  }

  /** Like {@link #condition(Function)}, and hands the verdict to {@code onVerdict}. */
  public Fragment<BB> condition(Function<BB, ? extends LlmPrompt<?>> question,
      BiConsumer<BB, Verdict> onVerdict) {
    return fragment -> fragment.<LlmPrompt<Verdict>, LlmResult<Verdict>>asyncActionWithResult(
        blackboard -> withVerdictInstruction(question.apply(blackboard)),
        client::completeWithUsage,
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
  public static <B extends LlmUsageTracking> Fragment<B> budget(long maxTokens,
      Consumer<SingleNodeBuilder<B>> body) {
    if (maxTokens < 1) {
      throw new IllegalArgumentException("maxTokens must be >= 1, was " + maxTokens);
    }
    return fragment -> fragment
        .reactiveSequence(guarded -> guarded
            .condition("within " + maxTokens + " tokens",
                blackboard -> blackboard.getLlmUsage() == null
                    || blackboard.getLlmUsage().totalTokens() < maxTokens)
            .subtree(body))
        .kind("llm-budget");
  }

  private static <B, T> BiConsumer<B, LlmResult<T>> tracked(BiConsumer<B, T> apply) {
    return (blackboard, result) -> {
      LlmUsageTracking.record(blackboard, result.usage());
      apply.accept(blackboard, result.value());
    };
  }

  private static LlmPrompt<Verdict> withVerdictInstruction(LlmPrompt<?> prompt) {
    String system = prompt.system() == null ? VERDICT_INSTRUCTION
        : prompt.system() + "\n\n" + VERDICT_INSTRUCTION;
    return LlmPrompt.of(system, prompt.user(), Verdict.class);
  }
}
