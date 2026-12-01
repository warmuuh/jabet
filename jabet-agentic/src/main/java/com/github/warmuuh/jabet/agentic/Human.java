package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.CorrelatedRequest;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import com.github.warmuuh.jabet.spi.TaskContext;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Human-in-the-loop fragments, added with {@code .subtree(...)}:
 *
 * <pre>{@code
 * .timeout(Duration.ofHours(4), t -> t
 *     .subtree(Human.approval(channel, "deploy-fix",
 *         bb -> "Roll back " + bb.suspectedDeploy() + "?",
 *         (bb, response) -> bb.setApprovedBy(response.responder()))))
 * }</pre>
 *
 * The fragment's node has kind {@code human-approval} / {@code human-input} and the question's name
 * as label. Each fragment sends the question once through the {@link HumanChannel} (as a task, so a slow
 * channel doesn't block the tick) and then waits for the {@link HumanResponse} to that request
 * ({@code requestReply}, matched by {@link HumanRequest#requestId()}). The wait survives restarts
 * and moves between pods with the run. Inside a {@code retry}, every attempt asks again with a new
 * request id, so a late answer or a second click on an earlier question is ignored.
 */
public final class Human {

  private Human() {
  }

  /**
   * Asks for a yes/no decision. Succeeds if approved, fails if rejected; {@code onResponse} sees the
   * response either way.
   */
  public static <BB> Consumer<SingleNodeBuilder<BB>> approval(HumanChannel channel, String name,
      Function<BB, String> question, BiConsumer<BB, HumanResponse> onResponse) {
    return ask(channel, name, "human-approval", HumanRequest.Kind.APPROVAL, question, (blackboard, response) -> {
      onResponse.accept(blackboard, response);
      return response.approved() ? TickResult.SUCCESS : TickResult.FAILURE;
    });
  }

  /** Asks for free text and succeeds with the answer. */
  public static <BB> Consumer<SingleNodeBuilder<BB>> input(HumanChannel channel, String name,
      Function<BB, String> question, BiConsumer<BB, String> onAnswer) {
    return ask(channel, name, "human-input", HumanRequest.Kind.INPUT, question, (blackboard, response) -> {
      onAnswer.accept(blackboard, response.answer());
      return TickResult.SUCCESS;
    });
  }

  private static <BB> Consumer<SingleNodeBuilder<BB>> ask(HumanChannel channel, String name,
      String nodeKind, HumanRequest.Kind kind, Function<BB, String> question,
      BiFunction<BB, HumanResponse, TickResult> onResponse) {
    return fragment -> fragment
        .requestReply(question, request -> send(channel, name, kind, request),
            HumanResponse.class, HumanResponse::requestId, onResponse)
        .kind(nodeKind)
        .label(name);
  }

  private static String send(HumanChannel channel, String name, HumanRequest.Kind kind,
      CorrelatedRequest<String> request) {
    TaskContext task = TaskContext.current()
        .orElseThrow(() -> new JabetExecutionException("human request " + name + " outside of a task"));
    channel.send(new HumanRequest(task.runId(), request.correlationId(), name, kind, request.payload()));
    return request.correlationId();
  }
}
