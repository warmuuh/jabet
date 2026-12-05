package com.github.warmuuh.jabet.agentic;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.HumanRequest.Kind;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.RunStatus;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

class HumanTest {

  static final class Incident implements HumanConversing {
    final List<String> log = new ArrayList<>();
    String fix = "roll back deploy 42";
    HumanConversation conversation = new InMemoryConversation("incident-42");

    @Override
    public HumanConversation getHumanConversation() {
      return conversation;
    }

    @Override
    public void setHumanConversation(HumanConversation conversation) {
      this.conversation = conversation;
    }
  }

  /** Opens a thread with the first message and keeps posting into it. */
  record ChatThread(String channel, String ts) implements HumanConversation {}

  static final class ThreadingChannel implements TypedHumanChannel<ChatThread> {
    final List<ChatThread> postedTo = new CopyOnWriteArrayList<>();

    @Override
    public ChatThread send(HumanRequest request, ChatThread conversation) {
      return post(conversation);
    }

    @Override
    public ChatThread notify(HumanNotification notification, ChatThread conversation) {
      return post(conversation);
    }

    private ChatThread post(ChatThread conversation) {
      postedTo.add(conversation);
      return conversation.ts() == null ? new ChatThread(conversation.channel(), "ts-1") : conversation;
    }
  }

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final JabetRuntime runtime = new JabetRuntime(services, Duration.ofMinutes(1));
  private final InMemoryHumanChannel channel = new InMemoryHumanChannel();
  private final Incident incident = new Incident();

  @AfterEach
  void close() {
    runtime.close();
    executor.close();
  }

  @Test
  void approvalSucceedsWhenApproved() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .subtree(Human.approval(channel, "apply-fix", bb -> "Apply fix: " + bb.fix + "?",
            (bb, response) -> bb.log.add("decided by " + response.responder())))));
    HumanRequest request = awaitRequest(1);

    // when
    channel.approve(runtime, request, "alice");

    // then
    assertThat(request).isEqualTo(new HumanRequest(run.id(), request.requestId(), "apply-fix",
        Kind.APPROVAL, "Apply fix: roll back deploy 42?", new InMemoryConversation("incident-42")));
    assertThat(request.requestId()).isNotBlank();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(incident.log).containsExactly("decided by alice");
  }

  @Test
  void approvalFailsWhenRejected() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?",
            (bb, response) -> bb.log.add("rejected: " + response.answer())))));

    // when
    channel.reject(runtime, awaitRequest(1), "bob", "too risky");

    // then
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.FAILED);
    assertThat(incident.log).containsExactly("rejected: too risky");
  }

  @Test
  void inputHandsAnswerToBlackboard() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .subtree(Human.input(channel, "which-service", bb -> "Which service is affected?",
            (bb, answer) -> bb.log.add("service: " + answer)))));
    HumanRequest request = awaitRequest(1);

    // when
    channel.answer(runtime, request, "checkout", "alice");

    // then
    assertThat(request.kind()).isEqualTo(Kind.INPUT);
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(incident.log).containsExactly("service: checkout");
  }

  @Test
  void asksAgainOnRetry() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .retry(2, attempt -> attempt
            .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?", (bb, response) -> { })))));
    channel.reject(runtime, awaitRequest(1), "bob", "not yet");

    // when
    channel.approve(runtime, awaitRequest(2), "alice");

    // then
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(channel.requests()).hasSize(2);
  }

  @Test
  void ignoresResponsesToOtherQuestions() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?", (bb, response) -> { }))));
    HumanRequest request = awaitRequest(1);

    // when
    runtime.signal(run.id(), new HumanResponse("other-request", true, null, "mallory"));
    Thread.sleep(50);
    boolean doneAfterWrongAnswer = run.awaitResult().isDone();
    channel.reject(runtime, request, "alice", "no");

    // then
    assertThat(doneAfterWrongAnswer).isFalse();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.FAILED);
  }

  @Test
  void ignoresLateAnswerToAnEarlierAttempt() throws Exception {
    // given: the first attempt times out unanswered, the second asks again
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .retry(2, attempt -> attempt
            .timeout(Duration.ofSeconds(1), wait -> wait
                .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?",
                    (bb, response) -> bb.log.add("decided by " + response.responder())))))));
    HumanRequest first = awaitRequest(1);
    HumanRequest second = awaitRequest(2);

    // when: the answer to the first question arrives late, then the second one is rejected
    channel.approve(runtime, first, "bob");
    Thread.sleep(50);
    boolean doneAfterLateAnswer = run.awaitResult().isDone();
    channel.reject(runtime, second, "alice", "no");

    // then
    assertThat(first.requestId()).isNotEqualTo(second.requestId());
    assertThat(doneAfterLateAnswer).isFalse();
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.FAILED);
    assertThat(incident.log).containsExactly("decided by alice");
  }

  @Test
  void notifySendsMessageToConversation() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .subtree(Human.notify(channel, "fix-applied", bb -> "Applied: " + bb.fix))));

    // when
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(channel.notifications()).containsExactly(new HumanNotification(run.id(), "fix-applied",
        "Applied: roll back deploy 42", new InMemoryConversation("incident-42")));
  }

  @Test
  void continuesInConversationTheChannelMovedOn() throws Exception {
    // given: the first message opens a thread, the question goes into it
    ThreadingChannel threads = new ThreadingChannel();
    HumanChannel routed = HumanChannels.routing().on(ChatThread.class, threads).build();
    incident.conversation = new ChatThread("#incidents", null);
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .sequence(steps -> steps
            .subtree(Human.notify(routed, "investigating", bb -> "Looking into it"))
            .subtree(Human.notify(routed, "fix-applied", bb -> "Applied: " + bb.fix)))));

    // when
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(threads.postedTo).containsExactly(new ChatThread("#incidents", null),
        new ChatThread("#incidents", "ts-1"));
    assertThat(incident.conversation).isEqualTo(new ChatThread("#incidents", "ts-1"));
  }

  @Test
  void failsWithoutConversation() throws Exception {
    // given
    incident.conversation = null;
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?", (bb, response) -> { }))));

    // when
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.FAILED);
    assertThat(run.awaitResult().get(5, TimeUnit.SECONDS).failure())
        .hasValueSatisfying(failure -> assertThat(failure.message()).contains("no human conversation"));
    assertThat(channel.requests()).isEmpty();
  }

  @Test
  void describesFragmentNode() {
    // when
    JabetNode<Incident, ?> tree = Jabet.tree(services, root -> root
        .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?", (bb, response) -> { })));

    // then
    assertThat(tree.getMetadata()).isEqualTo(new NodeMetadata("human-approval", "apply-fix"));
  }

  @Test
  void describesNotificationNode() {
    // when
    JabetNode<Incident, ?> tree = Jabet.tree(services, root -> root
        .subtree(Human.notify(channel, "fix-applied", bb -> "Applied")));

    // then
    assertThat(tree.getMetadata()).isEqualTo(new NodeMetadata("human-notification", "fix-applied"));
  }

  @Test
  void canBeBoundedByTimeout() throws Exception {
    // given
    JabetRun<Incident> run = start(Jabet.tree(services, root -> root
        .timeout(Duration.ofMillis(100), wait -> wait
            .subtree(Human.approval(channel, "apply-fix", bb -> "Apply?", (bb, response) -> { })))));

    // when
    RunStatus status = run.awaitResult().get(5, TimeUnit.SECONDS).status();

    // then
    assertThat(status).isEqualTo(RunStatus.FAILED);
  }

  private JabetRun<Incident> start(JabetNode<Incident, ?> tree) {
    runtime.register("incident", tree, Incident.class);
    return runtime.start("incident", incident);
  }

  private HumanRequest awaitRequest(int count) throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(5);
    while (channel.requests().size() < count) {
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError("expected " + count + " requests, got " + channel.requests());
      }
      Thread.sleep(1);
    }
    return channel.requests().get(count - 1);
  }
}
