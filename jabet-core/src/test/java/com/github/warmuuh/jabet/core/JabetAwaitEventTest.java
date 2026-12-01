package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.time.Duration;
import java.util.ArrayList;
import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class JabetAwaitEventTest {

  record Approval(String request, boolean approved) {}

  private final List<String> blackboard = new ArrayList<>();

  private final JabetNode<List<String>, ?> tree = Jabet.tree(root -> root
      .awaitEvent(Approval.class,
          (bb, approval) -> approval.request().equals("deploy-fix"),
          (bb, approval) -> bb.add("approved: " + approval.approved())));

  @Test
  void waitsUntilMatchingEventArrives() {
    // given
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(blackboard, treeState);
    treeState.addEvent(new Approval("other", true));
    treeState.addEvent("unrelated");
    TickResult second = tree.onTick(blackboard, treeState);
    treeState.addEvent(new Approval("deploy-fix", false));
    TickResult third = tree.onTick(blackboard, treeState);

    // then
    assertThat(List.of(first, second, third))
        .containsExactly(TickResult.RUNNING, TickResult.RUNNING, TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("approved: false");
    assertThat(treeState.eventsSnapshot()).containsExactly(new Approval("other", true), "unrelated");
  }

  @Test
  void expiredEventsAreNotConsumed() {
    // given
    TreeState treeState = new TreeState();
    Instant now = Instant.parse("2026-12-01T10:00:00Z");
    treeState.addEvent(new Approval("deploy-fix", true), now.minusSeconds(120));
    treeState.addEvent("recent", now.minusSeconds(10));
    treeState.addEvent("untimed");

    // when
    int expired = treeState.expireEvents(now.minusSeconds(60));
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(expired).isEqualTo(1);
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(treeState.eventsSnapshot()).containsExactly("recent", "untimed");
  }

  @Test
  void applyCanDecideResult() {
    // given
    JabetNode<List<String>, ?> approval = Jabet.tree(root -> root
        .awaitEventWithResult(Approval.class, (bb, a) -> true,
            (bb, a) -> a.approved() ? TickResult.SUCCESS : TickResult.FAILURE));
    TreeState treeState = new TreeState();
    treeState.addEvent(new Approval("deploy-fix", false));

    // when
    TickResult result = approval.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }

  @Test
  void consumesEventThatArrivedBeforeWaiting() {
    // given
    TreeState treeState = new TreeState();
    treeState.addEvent(new Approval("deploy-fix", true));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(treeState.eventsSnapshot()).isEmpty();
  }

  @Test
  void consumesEachEventOnce() {
    // given
    JabetNode<List<String>, ?> twoWaits = Jabet.tree(root -> root
        .sequence(seq -> seq
            .awaitEvent(String.class, (bb, message) -> bb.add(message))
            .awaitEvent(String.class, (bb, message) -> bb.add(message))));
    TreeState treeState = new TreeState();
    treeState.addEvent("first");

    // when
    TickResult result = twoWaits.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(blackboard).containsExactly("first");
  }

  @Test
  void pollEventAppliesAllEventsWithoutWaiting() {
    // given
    JabetNode<List<String>, ?> guard = Jabet.tree(root -> root
        .pollEvent(String.class, (bb, message) -> {
          bb.add(message);
          return message.contains("false alarm") ? TickResult.SUCCESS : TickResult.FAILURE;
        }));
    TreeState treeState = new TreeState();

    // when
    TickResult withoutEvents = guard.onTick(blackboard, treeState);
    treeState.addEvent("looking into it");
    TickResult unrelated = guard.onTick(blackboard, treeState);
    treeState.addEvent("still checking");
    treeState.addEvent("false alarm, chaos test");
    treeState.addEvent(new Approval("deploy-fix", true));
    TickResult abort = guard.onTick(blackboard, treeState);

    // then
    assertThat(List.of(withoutEvents, unrelated, abort))
        .containsExactly(TickResult.FAILURE, TickResult.FAILURE, TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("looking into it", "still checking", "false alarm, chaos test");
    assertThat(treeState.eventsSnapshot()).containsExactly(new Approval("deploy-fix", true));
  }

  @Test
  void pollEventLeavesEventsThatDontMatch() {
    // given: the guard only reacts to false alarms; the investigation awaits other messages
    JabetNode<List<String>, ?> tree = Jabet.tree(root -> root
        .sequence(seq -> seq
            .inverter(noAlarm -> noAlarm
                .pollEvent(String.class, (bb, message) -> message.contains("false alarm"),
                    (bb, message) -> TickResult.SUCCESS))
            .awaitEvent(String.class, (bb, message) -> bb.add("read: " + message))));
    TreeState treeState = new TreeState();
    treeState.addEvent("logs look odd");

    // when
    TickResult reading = tree.onTick(blackboard, treeState);
    treeState.addEvent("false alarm, chaos test");
    TickResult aborted = tree.onTick(blackboard, treeState);

    // then
    assertThat(reading).isEqualTo(TickResult.SUCCESS);
    assertThat(aborted).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).containsExactly("read: logs look odd");
    assertThat(treeState.eventsSnapshot()).isEmpty();
  }

  @Test
  void canBeBoundedByTimeout() {
    // given
    var clock = new com.github.warmuuh.jabet.support.MutableClock();
    JabetNode<List<String>, ?> bounded = Jabet.tree(
        JabetServices.defaults().withTaskExecutor(new ManualTaskExecutor()).withClock(clock),
        root -> root.timeout(Duration.ofMinutes(30), wait -> wait
            .awaitEvent(Approval.class, (bb, approval) -> bb.add("approved"))));
    TreeState treeState = new TreeState();
    bounded.onTick(blackboard, treeState);
    clock.advance(Duration.ofMinutes(30));

    // when
    TickResult result = bounded.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }

  @Test
  void subtreeAddsFragmentAtNextPosition() {
    // given: a reusable fragment, as other modules provide them
    Consumer<com.github.warmuuh.jabet.builder.SingleNodeBuilder<List<String>>> fragment = f -> f
        .sequence(s -> s.action(bb -> bb.add("a")).action(bb -> bb.add("b")));

    // when
    JabetNode<List<String>, ?> withFragment = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(bb -> bb.add("start"))
            .subtree(fragment)));
    withFragment.onTick(blackboard, new TreeState());

    // then
    assertThat(blackboard).containsExactly("start", "a", "b");
    JabetNode<List<String>, ?> fragmentRoot = withFragment.getChildren().get(1);
    assertThat(fragmentRoot.getNodeId()).isEqualTo(new NodeId("root/1"));
    assertThat(fragmentRoot.getChildren()).extracting(JabetNode::getNodeId)
        .containsExactly(new NodeId("root/1/0"), new NodeId("root/1/1"));
  }
}
