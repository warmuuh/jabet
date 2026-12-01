package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetTimeoutTest {

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final MutableClock clock = new MutableClock();
  private final JabetServices services = new JabetServices(executor, clock);
  private final List<String> blackboard = new ArrayList<>();

  private final JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
      .timeout(Duration.ofSeconds(60), slow -> slow
          .asyncAction(bb -> "query", query -> query, List::add)));

  @Test
  void passesThroughResultBeforeDeadline() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(59));
    executor.completeAll();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("query");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsAndCancelsChildAfterDeadline() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    TaskId taskId = executor.pendingTasks().getFirst();
    clock.advance(Duration.ofSeconds(60));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(executor.cancelledTasks()).containsExactly(taskId);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void startsNewDeadlineForNextRun() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(60));
    tree.onTick(blackboard, treeState); // timed out

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
  }

  @Test
  void requestsWakeUpAtDeadlineWhileRunning() {
    // given
    TreeState treeState = new TreeState();

    // when
    tree.onTick(blackboard, treeState);

    // then
    assertThat(treeState.takeWakeUpRequest()).isEqualTo(clock.instant().plusSeconds(60));
    assertThat(treeState.takeWakeUpRequest()).isNull();
  }

  @Test
  void rejectsNonPositiveDuration() {
    assertThatThrownBy(() -> Jabet.tree(services, root -> root
        .timeout(Duration.ZERO, c -> c.action(bb -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessage("timeout root needs a positive duration, got PT0S");
  }
}
