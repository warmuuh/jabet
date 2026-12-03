package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetDelayTest {

  private final MutableClock clock = new MutableClock();
  private final JabetServices services = JabetServices.defaults().withClock(clock);
  private final List<String> blackboard = new ArrayList<>();

  private final JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
      .sequence(s -> s
          .delay(Duration.ofMinutes(1))
          .action(bb -> bb.add("heartbeat"))));

  @Test
  void runsUntilDurationHasPassed() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(59));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(blackboard).isEmpty();
  }

  @Test
  void succeedsAfterDuration() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofMinutes(1));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("heartbeat");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void measuresFromFirstTick() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(30));
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(30));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
  }

  @Test
  void requestsWakeUpAtDueTime() {
    // given
    TreeState treeState = new TreeState();
    Instant due = clock.instant().plus(Duration.ofMinutes(1));

    // when
    tree.onTick(blackboard, treeState);
    Instant firstTick = treeState.takeWakeUpRequest();
    clock.advance(Duration.ofSeconds(10));
    tree.onTick(blackboard, treeState);
    Instant laterTick = treeState.takeWakeUpRequest();

    // then
    assertThat(firstTick).isEqualTo(due);
    assertThat(laterTick).isEqualTo(due);
  }

  @Test
  void waitsAgainWhenTickedAfterSuccess() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofMinutes(1));
    tree.onTick(blackboard, treeState);

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(blackboard).containsExactly("heartbeat");
  }

  @Test
  void cancelClearsMemory() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);

    // when
    tree.cancel(treeState);

    // then
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void resetStartsWaitAnew() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(59));
    treeState.takeWakeUpRequest();

    // when
    tree.reset(treeState);
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(treeState.takeWakeUpRequest()).isEqualTo(clock.instant().plus(Duration.ofMinutes(1)));
  }

  @Test
  void rejectsNonPositiveDuration() {
    assertThatThrownBy(() -> Jabet.tree(services, root -> root.delay(Duration.ZERO)))
        .isInstanceOf(JabetException.class)
        .hasMessage("delay root needs a positive duration, got PT0S");
  }
}
