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

class JabetCooldownTest {

  private final MutableClock clock = new MutableClock();
  private final JabetServices services = JabetServices.defaults().withClock(clock);
  private final List<String> blackboard = new ArrayList<>();

  private final JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
      .cooldown(Duration.ofSeconds(30), c -> c.action(bb -> bb.add("poll grafana"))));

  @Test
  void failsWithoutTickingChildWhileCoolingDown() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(29));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).containsExactly("poll grafana");
  }

  @Test
  void runsChildAgainAfterCooldown() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    clock.advance(Duration.ofSeconds(30));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("poll grafana", "poll grafana");
  }

  @Test
  void startsCooldownOnlyWhenChildFinishes() {
    // given
    JabetNode<List<String>, ?> polling = Jabet.tree(services, root -> root
        .cooldown(Duration.ofSeconds(30), c -> c.actionWithResult(bb -> {
          bb.add("tick");
          return bb.size() < 2 ? TickResult.RUNNING : TickResult.SUCCESS;
        })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = polling.onTick(blackboard, treeState);
    TickResult second = polling.onTick(blackboard, treeState);
    TickResult third = polling.onTick(blackboard, treeState);

    // then
    assertThat(List.of(first, second, third))
        .containsExactly(TickResult.RUNNING, TickResult.SUCCESS, TickResult.FAILURE);
  }

  @Test
  void resetEndsCooldown() {
    // given
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);

    // when
    tree.reset(treeState);
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(treeState.isEmpty()).isFalse(); // cooling down again
  }

  @Test
  void requestsWakeUpAtEndOfCooldown() {
    // given
    TreeState treeState = new TreeState();
    Instant end = clock.instant().plusSeconds(30);

    // when
    tree.onTick(blackboard, treeState);
    Instant afterChildFinished = treeState.takeWakeUpRequest();
    clock.advance(Duration.ofSeconds(10));
    tree.onTick(blackboard, treeState);
    Instant whileCooling = treeState.takeWakeUpRequest();

    // then
    assertThat(afterChildFinished).isEqualTo(end);
    assertThat(whileCooling).isEqualTo(end);
  }

  @Test
  void requestsNoWakeUpWhileChildIsRunning() {
    // given
    JabetNode<List<String>, ?> running = Jabet.tree(services, root -> root
        .cooldown(Duration.ofSeconds(30), c -> c.actionWithResult(bb -> TickResult.RUNNING)));
    TreeState treeState = new TreeState();

    // when
    running.onTick(blackboard, treeState);

    // then
    assertThat(treeState.takeWakeUpRequest()).isNull();
  }

  @Test
  void rejectsNonPositiveDuration() {
    assertThatThrownBy(() -> Jabet.tree(services, root -> root
        .cooldown(Duration.ofSeconds(-1), c -> c.action(bb -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessage("cooldown root needs a positive duration, got PT-1S");
  }
}
