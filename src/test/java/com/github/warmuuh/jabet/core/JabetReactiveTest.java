package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetReactiveTest {

  /** Blackboard of an incident investigation. */
  static final class Investigation {
    boolean abortRequested;
    boolean budgetLeft = true;
    final List<String> log = new ArrayList<>();
  }

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final Investigation investigation = new Investigation();

  @Test
  void reactiveSelectorPreemptsRunningWorkWhenGuardSucceeds() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSelector(sel -> sel
            .sequence(abort -> abort
                .condition(bb -> bb.abortRequested)
                .action(bb -> bb.log.add("aborted")))
            .asyncAction(bb -> "traces", query -> query, (bb, traces) -> bb.log.add(traces))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);
    TaskId query = executor.pendingTasks().getFirst();

    // when
    investigation.abortRequested = true;
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(executor.cancelledTasks()).containsExactly(query);
    assertThat(investigation.log).containsExactly("aborted");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void reactiveSelectorKeepsRunningWorkWhileGuardFails() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSelector(sel -> sel
            .condition(bb -> bb.abortRequested)
            .asyncAction(bb -> "traces", query -> query, (bb, traces) -> bb.log.add(traces))));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(investigation, treeState);
    TickResult second = tree.onTick(investigation, treeState);
    executor.completeAll();
    TickResult third = tree.onTick(investigation, treeState);

    // then
    assertThat(List.of(first, second, third))
        .containsExactly(TickResult.RUNNING, TickResult.RUNNING, TickResult.SUCCESS);
    assertThat(executor.cancelledTasks()).isEmpty();
    assertThat(investigation.log).containsExactly("traces");
  }

  @Test
  void selectorWithoutReactivityDoesNotPreempt() {
    // given: same tree with a plain selector
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .selector(sel -> sel
            .condition(bb -> bb.abortRequested)
            .asyncAction(bb -> "traces", query -> query, (bb, traces) -> bb.log.add(traces))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);

    // when
    investigation.abortRequested = true;
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(executor.cancelledTasks()).isEmpty();
  }

  @Test
  void reactiveSequenceCancelsRunningWorkWhenGuardFails() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSequence(seq -> seq
            .condition(bb -> bb.budgetLeft)
            .asyncAction(bb -> "llm", prompt -> prompt, (bb, answer) -> bb.log.add(answer))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);
    TaskId llmCall = executor.pendingTasks().getFirst();

    // when
    investigation.budgetLeft = false;
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(executor.cancelledTasks()).containsExactly(llmCall);
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void reactiveSequenceDoesNotRepeatOnceGuardedSteps() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSequence(seq -> seq
            .condition(bb -> bb.budgetLeft)
            .once(o -> o.action(bb -> bb.log.add("posted to slack")))
            .once(o -> o.asyncAction(bb -> "hypothesis", h -> h, (bb, h) -> bb.log.add(h)))
            .asyncAction(bb -> "evidence", e -> e, (bb, e) -> bb.log.add(e))));
    TreeState treeState = new TreeState();

    // when
    tree.onTick(investigation, treeState);                 // posts, starts hypothesis task
    executor.completeAll();
    tree.onTick(investigation, treeState);                 // hypothesis done, starts evidence task
    tree.onTick(investigation, treeState);                 // evidence still running
    executor.completeAll();
    TickResult result = tree.onTick(investigation, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(investigation.log).containsExactly("posted to slack", "hypothesis", "evidence");
    assertThat(executor.cancelledTasks()).isEmpty();
  }

  @Test
  void reactiveSequenceRestartsAsyncStepThatIsNotOnceGuarded() {
    // given: documents the behavior tree caveat that once(...) exists for
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSequence(seq -> seq
            .asyncAction(bb -> "first", q -> q, (bb, r) -> bb.log.add(r))
            .asyncAction(bb -> "second", q -> q, (bb, r) -> bb.log.add(r))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);
    executor.completeAll();
    tree.onTick(investigation, treeState);                 // first done, second started
    TaskId second = executor.pendingTaskOf(new NodeId("root/1"));

    // when
    TickResult result = tree.onTick(investigation, treeState); // first is ticked again

    // then: first restarts and, as an earlier child, preempts second
    assertThat(result).isEqualTo(TickResult.RUNNING);
    assertThat(executor.cancelledTasks()).containsExactly(second);
    assertThat(executor.pendingTasks()).containsExactly(executor.pendingTaskOf(new NodeId("root/0")));
  }

  @Test
  void cancelCancelsRunningChild() {
    // given
    JabetNode<Investigation, ?> tree = Jabet.tree(services, root -> root
        .reactiveSequence(seq -> seq
            .condition(bb -> bb.budgetLeft)
            .asyncAction(bb -> "llm", prompt -> prompt, (bb, answer) -> bb.log.add(answer))));
    TreeState treeState = new TreeState();
    tree.onTick(investigation, treeState);

    // when
    tree.cancel(treeState);

    // then
    assertThat(executor.cancelledTasks()).hasSize(1);
    assertThat(treeState.isEmpty()).isTrue();
  }
}
