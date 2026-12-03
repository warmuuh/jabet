package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class JabetRequestReplyTest {

  record Reply(String correlationId, String text) {}

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<String> blackboard = new ArrayList<>();
  private final List<CorrelatedRequest<String>> sent = new CopyOnWriteArrayList<>();

  private final JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
      .requestReply(bb -> "Which service?",
          request -> {
            sent.add(request);
            return null;
          },
          Reply.class, Reply::correlationId,
          (bb, reply) -> {
            bb.add(reply.text());
            return TickResult.SUCCESS;
          }));

  @Test
  void sendsRequestThenAppliesItsReply() {
    // given
    TreeState treeState = new TreeState();
    TickResult sending = tree.onTick(blackboard, treeState);
    executor.completeAll();
    TickResult waiting = tree.onTick(blackboard, treeState);

    // when
    treeState.addEvent(new Reply(sent.getFirst().correlationId(), "checkout"));
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(List.of(sending, waiting, result))
        .containsExactly(TickResult.RUNNING, TickResult.RUNNING, TickResult.SUCCESS);
    assertThat(sent.getFirst().payload()).isEqualTo("Which service?");
    assertThat(blackboard).containsExactly("checkout");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void ignoresRepliesToOtherRequestsAndDiscardsStaleOnes() {
    // given: a first activation that was cancelled (e.g. by a timeout) before its reply came
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();
    tree.cancel(treeState);
    tree.onTick(blackboard, treeState); // asks again
    executor.completeAll();

    // when
    treeState.addEvent(new Reply(sent.get(0).correlationId(), "late answer"));
    treeState.addEvent(new Reply("someone-else#1", "other node"));
    TickResult afterStale = tree.onTick(blackboard, treeState);
    treeState.addEvent(new Reply(sent.get(1).correlationId(), "current answer"));
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(sent.get(0).correlationId()).isNotEqualTo(sent.get(1).correlationId());
    assertThat(afterStale).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("current answer");
    assertThat(treeState.eventsSnapshot()).containsExactly(new Reply("someone-else#1", "other node"));
  }

  @Test
  void failsWhenSendingFails() {
    // given
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .requestReply(bb -> "?", request -> {
          throw new IllegalStateException("Slack down");
        }, Reply.class, Reply::correlationId, (bb, reply) -> TickResult.SUCCESS));
    TreeState treeState = new TreeState();
    failing.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void appliesResultOfSendBeforeWaitingForReply() {
    // given
    JabetNode<List<String>, ?> tracking = Jabet.tree(services, root -> root
        .requestReply(bb -> "Which service?", request -> "message-1",
            (bb, messageId) -> bb.add("sent as " + messageId),
            Reply.class, Reply::correlationId, (bb, reply) -> TickResult.SUCCESS));
    TreeState treeState = new TreeState();
    tracking.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult waiting = tracking.onTick(blackboard, treeState);
    TickResult stillWaiting = tracking.onTick(blackboard, treeState);

    // then
    assertThat(List.of(waiting, stillWaiting)).containsOnly(TickResult.RUNNING);
    assertThat(blackboard).containsExactly("sent as message-1");
  }

  @Test
  void failsWhenApplyingResultOfSendFails() {
    // given
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .requestReply(bb -> "?", request -> "message-1",
            (bb, messageId) -> {
              throw new IllegalStateException("broken blackboard");
            },
            Reply.class, Reply::correlationId, (bb, reply) -> TickResult.SUCCESS));
    TreeState treeState = new TreeState();
    failing.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(treeState.lastFailure()).hasValueSatisfying(failure ->
        assertThat(failure.message()).isEqualTo("broken blackboard"));
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void cancelCancelsPendingSend() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).hasSize(1);
    assertThat(treeState.isEmpty()).isTrue();
  }
}
