package com.github.warmuuh.jabet.core;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetRetry.RetryMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetRetryTest {

  private final MutableClock clock = new MutableClock();
  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withClock(clock).withTaskExecutor(executor);
  private final List<String> blackboard = new ArrayList<>();

  @Test
  void waitsBeforeNextAttempt() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(3).withBackoff(Backoff.fixed(Duration.ofSeconds(10))), r -> r
            .action(bb -> {
              bb.add("call");
              throw new TransientException("429");
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult first = tree.onTick(blackboard, treeState);
    Instant wakeUp = treeState.takeWakeUpRequest();
    clock.advance(Duration.ofSeconds(9));
    TickResult stillWaiting = tree.onTick(blackboard, treeState);

    // then
    assertThat(first).isEqualTo(TickResult.RUNNING);
    assertThat(stillWaiting).isEqualTo(TickResult.RUNNING);
    assertThat(wakeUp).isEqualTo(clock.instant().plusSeconds(1));
    assertThat(blackboard).containsExactly("call");
    assertThat(treeState.get(NodeId.root(), new RetryMemory(0)).retryAt()).isEqualTo(wakeUp);
  }

  @Test
  void runsNextAttemptWhenDueAndFailsAfterLast() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(3).withBackoff(Backoff.exponential(Duration.ofSeconds(1), Duration.ofSeconds(30))), r -> r
            .action(bb -> {
              bb.add("call at " + clock.instant().getEpochSecond());
              throw new TransientException("429");
            })));
    TreeState treeState = new TreeState();
    long start = clock.instant().getEpochSecond();

    // when
    List<TickResult> results = new ArrayList<>();
    results.add(tree.onTick(blackboard, treeState));
    clock.advance(Duration.ofSeconds(1));
    results.add(tree.onTick(blackboard, treeState));
    clock.advance(Duration.ofSeconds(2));
    results.add(tree.onTick(blackboard, treeState));

    // then
    assertThat(results).containsExactly(TickResult.RUNNING, TickResult.RUNNING, TickResult.FAILURE);
    assertThat(blackboard).containsExactly(
        "call at " + start, "call at " + (start + 1), "call at " + (start + 3));
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void failsAtOnceOnErrorThatIsNotRetried() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(5).retryOn(Failure::isTransient), r -> r
            .action(bb -> {
              bb.add("call");
              throw new IllegalArgumentException("invalid prompt");
            })));
    TreeState treeState = new TreeState();

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).containsExactly("call");
    assertThat(treeState.lastFailure()).hasValueSatisfying(
        failure -> assertThat(failure.type()).isEqualTo(IllegalArgumentException.class.getName()));
  }

  @Test
  void retriesMatchingErrorOfAsyncTask() {
    // given: the first call is rate limited, the second works
    List<String> answers = new ArrayList<>(List.of("429", "hypothesis"));
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(3).retryOn(Failure::isTransient), r -> r
            .asyncAction(bb -> "incident", incident -> {
              String answer = answers.removeFirst();
              if (answer.equals("429")) {
                throw new TransientException(answer);
              }
              return answer;
            }, List::add)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);
    executor.completeAll();

    // when
    TickResult retrying = tree.onTick(blackboard, treeState);
    executor.completeAll();
    TickResult result = tree.onTick(blackboard, treeState);

    // then
    assertThat(retrying).isEqualTo(TickResult.RUNNING);
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("hypothesis");
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void ignoresFailuresFromBeforeTheAttempt() {
    // given: an earlier, non-transient error in the run, then a child that fails without error
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(3).retryOn(Failure::isTransient), r -> r
            .actionWithResult(bb -> {
              bb.add("judge says no");
              return TickResult.FAILURE;
            })));
    TreeState treeState = new TreeState();
    treeState.recordFailure(new Failure(new NodeId("root/9"), FailureKind.ERROR, null, "earlier"));

    // when
    TickResult result = tree.onTick(blackboard, treeState);

    // then: plain failures are retried
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(blackboard).hasSize(3);
  }

  @Test
  void cancelWhileWaitingClearsMemory() {
    // given
    JabetNode<List<String>, ?> tree = Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(3).withBackoff(Backoff.fixed(Duration.ofSeconds(10))), r -> r
            .actionWithResult(bb -> TickResult.FAILURE)));
    TreeState treeState = new TreeState();
    tree.onTick(blackboard, treeState);

    // when
    tree.cancel(treeState);

    // then
    assertThat(treeState.isEmpty()).isTrue();
  }

  @Test
  void computesExponentialDelaysUpToMax() {
    // given
    Backoff backoff = Backoff.exponential(Duration.ofSeconds(1), Duration.ofSeconds(5));

    // when / then
    assertThat(List.of(backoff.delay(1), backoff.delay(2), backoff.delay(3), backoff.delay(4)))
        .containsExactly(Duration.ofSeconds(1), Duration.ofSeconds(2), Duration.ofSeconds(4), Duration.ofSeconds(5));
    assertThat(backoff.withJitter(0.5).delay(2)).isBetween(Duration.ofSeconds(1), Duration.ofSeconds(3));
  }

  @Test
  void rejectsInvalidPolicy() {
    assertThatThrownBy(() -> Jabet.tree(services, root -> root
        .retry(RetryPolicy.attempts(0), r -> r.action(bb -> { }))))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("root");
    assertThatThrownBy(() -> Backoff.exponential(Duration.ofSeconds(5), Duration.ofSeconds(1)))
        .isInstanceOf(JabetException.class);
  }
}
