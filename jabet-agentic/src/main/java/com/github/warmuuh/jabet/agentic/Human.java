package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.core.CorrelatedRequest;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.exception.JabetExecutionException;
import com.github.warmuuh.jabet.spi.TaskContext;
import java.io.Serializable;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Human-in-the-loop fragments, added with {@code .subtree(...)}:
 *
 * <pre>{@code
 * .timeout(Duration.ofHours(4), t -> t
 *     .subtree(Human.approval(channel, "deploy-fix",
 *         bb -> "Roll back " + bb.suspectedDeploy() + "?",
 *         (bb, response) -> bb.setApprovedBy(response.responder()))))
 * .subtree(Human.notify(channel, "rolled-back", bb -> "Rolled back " + bb.suspectedDeploy()))
 * }</pre>
 *
 * The blackboard implements {@link HumanConversing}: every question and notification goes to its
 * {@link HumanConversation}, so the tree doesn't know whether a run talks over Slack, a web UI or
 * something else. If the channel moves the conversation on (e.g. the first question opened a
 * thread), the new conversation is written back to the blackboard. A missing conversation fails
 * the fragment.
 *
 * <p>The fragment's node has kind {@code human-approval} / {@code human-input} /
 * {@code human-notification} and the fragment's name as label. Questions are sent once through the
 * {@link HumanChannel} (as a task, so a slow channel doesn't block the tick); then the fragment
 * waits for the {@link HumanResponse} to that request ({@code requestReply}, matched by
 * {@link HumanRequest#requestId()}). The wait survives restarts and moves between pods with the
 * run. Inside a {@code retry}, every attempt asks again with a new request id, so a late answer or a
 * second click on an earlier question is ignored.
 */
public final class Human {

  /** Task input of a question: what the channel needs, read from the blackboard. */
  public record Question(String text, HumanConversation conversation) implements Serializable {}

  /** Task input of a notification: what the channel needs, read from the blackboard. */
  public record Message(String text, HumanConversation conversation) implements Serializable {}

  private Human() {
  }

  /**
   * Asks for a yes/no decision. Succeeds if approved, fails if rejected; {@code onResponse} sees the
   * response either way.
   */
  public static <BB extends HumanConversing> Fragment<BB> approval(HumanChannel channel, String name,
      Function<BB, String> question, BiConsumer<BB, HumanResponse> onResponse) {
    return ask(channel, name, "human-approval", HumanRequest.Kind.APPROVAL, question, (blackboard, response) -> {
      onResponse.accept(blackboard, response);
      return response.approved() ? TickResult.SUCCESS : TickResult.FAILURE;
    });
  }

  /** Asks for free text and succeeds with the answer. */
  public static <BB extends HumanConversing> Fragment<BB> input(HumanChannel channel, String name,
      Function<BB, String> question, BiConsumer<BB, String> onAnswer) {
    return ask(channel, name, "human-input", HumanRequest.Kind.INPUT, question, (blackboard, response) -> {
      onAnswer.accept(blackboard, response.answer());
      return TickResult.SUCCESS;
    });
  }

  /**
   * Posts a message to the conversation and succeeds once it was sent; nothing is expected back.
   * Like every task, it runs at least once, so a message may arrive twice.
   */
  public static <BB extends HumanConversing> Fragment<BB> notify(HumanChannel channel, String name,
      Function<BB, String> message) {
    return fragment -> fragment
        .asyncAction(name,
            blackboard -> new Message(message.apply(blackboard), conversationOf(blackboard, name)),
            text -> channel.notify(new HumanNotification(currentTask(name).runId(), name,
                text.text(), text.conversation())),
            Human::moveOn)
        .kind("human-notification");
  }

  private static <BB extends HumanConversing> Fragment<BB> ask(HumanChannel channel, String name,
      String nodeKind, HumanRequest.Kind kind, Function<BB, String> question,
      BiFunction<BB, HumanResponse, TickResult> onResponse) {
    return fragment -> fragment
        .requestReply(name,
            blackboard -> new Question(question.apply(blackboard), conversationOf(blackboard, name)),
            request -> send(channel, name, kind, request),
            Human::moveOn,
            HumanResponse.class, HumanResponse::requestId, onResponse)
        .kind(nodeKind);
  }

  private static HumanConversation send(HumanChannel channel, String name, HumanRequest.Kind kind,
      CorrelatedRequest<Question> request) {
    Question question = request.payload();
    return channel.send(new HumanRequest(currentTask(name).runId(), request.correlationId(), name,
        kind, question.text(), question.conversation()));
  }

  private static HumanConversation conversationOf(HumanConversing blackboard, String name) {
    HumanConversation conversation = blackboard.getHumanConversation();
    if (conversation == null) {
      throw new JabetExecutionException("no human conversation for " + name
          + ": the blackboard's getHumanConversation() returned null");
    }
    return conversation;
  }

  /** Writes a conversation the channel moved on back to the blackboard. */
  private static void moveOn(HumanConversing blackboard, HumanConversation conversation) {
    if (conversation != null && !conversation.equals(blackboard.getHumanConversation())) {
      blackboard.setHumanConversation(conversation);
    }
  }

  private static TaskContext currentTask(String name) {
    return TaskContext.current()
        .orElseThrow(() -> new JabetExecutionException("human request " + name + " outside of a task"));
  }
}
