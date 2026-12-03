package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;

class JabetFireAndForgetTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final MutableClock clock = new MutableClock();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor).withClock(clock);
  private final List<String> blackboard = new ArrayList<>(List.of("thread-1"));
  private final List<String> posted = new CopyOnWriteArrayList<>();

  private final JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
      .fireAndForget("still-processing", bb -> bb.getFirst(),
          thread -> posted.add(thread + ": still processing...")));

  @Test
  void submitsTaskAndSucceedsRightAway() {
    // given
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(executor.pendingTasks()).hasSize(1);
    assertThat(posted).isEmpty();
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void runsWorkWithInputWithoutWakingTheRun() {
    // given
    List<TaskId> notified = new ArrayList<>();
    executor.addCompletionListener((run, task) -> notified.add(task));
    tree.onTick(blackboard, new TreeState());

    // when
    executor.completeAll();

    // then
    assertThat(posted).containsExactly("thread-1: still processing...");
    assertThat(notified).isEmpty();
  }

  @Test
  void submitsAgainOnEveryTick() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(executor.pendingTasks()).hasSize(2);
  }

  @Test
  void failsAndRecordsWhenInputThrows() {
    // given
    JabetNode<List<String>, ?> failing = Jabet.tree(services, root -> root
        .<String>fireAndForget(bb -> {
          throw new IllegalStateException("no thread");
        }, posted::add));
    TreeState treeState = new TreeState();

    // when
    TickResult result = failing.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(executor.pendingTasks()).isEmpty();
    assertThat(treeState.lastFailure()).contains(new Failure(NodeId.root(), FailureKind.ERROR,
        IllegalStateException.class.getName(), "no thread"));
  }

  @Test
  void doesNotFailWhenWorkThrows() {
    // given
    JabetNode<List<String>, ?> throwing = Jabet.tree(services, root -> root
        .fireAndForget(bb -> bb.getFirst(), thread -> {
          throw new java.io.IOException("chat down");
        }));
    TreeState treeState = new TreeState();
    TickResult result = throwing.onTick(blackboard, treeState);

    // when
    executor.completeAll();

    // then: the failure only shows in the task metrics
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(treeState.lastFailure()).isEmpty();
  }

  @Test
  void waitsForNoTaskAndIgnoresCancel() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    JabetFireAndForget<?, ?> node = (JabetFireAndForget<?, ?>) tree;

    // when
    node.cancel(treeState);

    // then
    assertThat(node.pendingTask(treeState)).isEmpty();
    assertThat(executor.cancelledTasks()).isEmpty();
    assertThat(executor.pendingTasks()).hasSize(1);
  }

  @Test
  void heartbeatDoesNotPreemptLongTaskInReactiveSequence() {
    // given: a heartbeat every minute while the analysis runs
    JabetNode<List<String>, ?> withHeartbeat = Jabet.tree(services, root -> root
        .reactiveSequence("analyse-with-heartbeat", s -> s
            .forceSuccess(f -> f
                .cooldown(Duration.ofMinutes(1), c -> c
                    .fireAndForget("still-processing", bb -> bb.getFirst(),
                        thread -> posted.add(thread + ": still processing..."))))
            .asyncAction("analyse", bb -> bb.getFirst(), thread -> "analysis of " + thread,
                List::add)));
    TreeState treeState = new TreeState();
    withHeartbeat.onTick(blackboard, treeState);
    TaskId analysis = executor.pendingTaskOf(new NodeId("root/1"));
    clock.advance(Duration.ofSeconds(30));
    withHeartbeat.onTick(blackboard, treeState); // cooling down: no heartbeat
    clock.advance(Duration.ofSeconds(31));
    withHeartbeat.onTick(blackboard, treeState);

    // when
    executor.completeAll();
    TickResult result = withHeartbeat.onTick(blackboard, treeState);

    // then: two heartbeats, the analysis kept running and finished
    assertThat(posted).containsExactly("thread-1: still processing...", "thread-1: still processing...");
    assertThat(executor.cancelledTasks()).doesNotContain(analysis);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("thread-1", "analysis of thread-1");
  }
}
