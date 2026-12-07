package com.github.warmuuh.jabet.support;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.JabetAsyncAction.AsyncMemory;
import com.github.warmuuh.jabet.core.JabetChoose.ChooseMemory;
import com.github.warmuuh.jabet.core.JabetCooldown.CooldownMemory;
import com.github.warmuuh.jabet.core.JabetDelay.DelayMemory;
import com.github.warmuuh.jabet.core.JabetEnsure.EnsureMemory;
import com.github.warmuuh.jabet.core.JabetEnsure.Phase;
import com.github.warmuuh.jabet.core.JabetOnFailure.OnFailureMemory;
import com.github.warmuuh.jabet.core.JabetOnce.OnceMemory;
import com.github.warmuuh.jabet.core.JabetParallel.ParallelMemory;
import com.github.warmuuh.jabet.core.JabetReactiveSelector.ReactiveSelectorMemory;
import com.github.warmuuh.jabet.core.JabetReactiveSequence.ReactiveSequenceMemory;
import com.github.warmuuh.jabet.core.JabetRequestReply.RequestReplyMemory;
import com.github.warmuuh.jabet.core.CorrelatedRequest;
import com.github.warmuuh.jabet.core.JabetForEach.ForEachMemory;
import com.github.warmuuh.jabet.core.JabetRepeat.RepeatMemory;
import com.github.warmuuh.jabet.core.JabetRepeatWhile.RepeatWhileMemory;
import com.github.warmuuh.jabet.core.JabetRetry.RetryMemory;
import com.github.warmuuh.jabet.core.JabetSelector.SelectorMemory;
import com.github.warmuuh.jabet.core.JabetSemaphore.ResolvedPermit;
import com.github.warmuuh.jabet.core.JabetSemaphore.SemaphoreMemory;
import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import com.github.warmuuh.jabet.core.JabetTimeout.TimeoutMemory;
import com.github.warmuuh.jabet.core.JabetWithLocal.LocalMemory;
import com.github.warmuuh.jabet.core.Choice;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMemory;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.support.Fixtures.ChatChannel;
import com.github.warmuuh.jabet.support.Fixtures.CustomMemory;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import com.github.warmuuh.jabet.support.Fixtures.Routed;
import com.github.warmuuh.jabet.support.Fixtures.Tagged;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Contract every {@link JabetCodec} must fulfil; extend it in the codec's tests. */
public abstract class AbstractCodecTest {

  private static final TreeRef TREE = new TreeRef("investigation", 1, "0123456789abcdef");

  protected abstract JabetCodec createCodec();

  @Test
  void roundTripsTreeStateWithAllBuiltInMemoryTypes() {
    // given
    JabetCodec codec = createCodec();
    Instant instant = Instant.parse("2026-12-01T10:15:30.123Z");
    Map<NodeId, NodeMemory> memory = Map.ofEntries(
        Map.entry(new NodeId("root"), new SequenceMemory(1)),
        Map.entry(new NodeId("root/0"), new SelectorMemory(2)),
        Map.entry(new NodeId("root/1"), new ParallelMemory(Map.of(0, TickResult.SUCCESS, 2, TickResult.FAILURE))),
        Map.entry(new NodeId("root/2"), new ReactiveSequenceMemory(0)),
        Map.entry(new NodeId("root/3"), new ReactiveSelectorMemory(1)),
        Map.entry(new NodeId("root/4"), new OnceMemory(TickResult.FAILURE)),
        Map.entry(new NodeId("root/5"), new RetryMemory(2, instant, 3)),
        Map.entry(new NodeId("root/6"), new RepeatMemory(3)),
        Map.entry(new NodeId("root/7"), new TimeoutMemory(instant)),
        Map.entry(new NodeId("root/8"), new CooldownMemory(instant)),
        Map.entry(new NodeId("root/9"), new AsyncMemory(new TaskId("task-1"))),
        Map.entry(new NodeId("root/10"), new CustomMemory("cursor-42", 3)),
        Map.entry(new NodeId("root/11"), new ChooseMemory(new TaskId("task-2"), null)),
        Map.entry(new NodeId("root/12"), new ChooseMemory(null, 1)),
        Map.entry(new NodeId("root/13"), new RequestReplyMemory(new TaskId("task-3"), "root/13#a")),
        Map.entry(new NodeId("root/14"), new RequestReplyMemory(null, "root/14#b")),
        Map.entry(new NodeId("root/15"), new RepeatWhileMemory(4)),
        Map.entry(new NodeId("root/16"), new ForEachMemory(2, new Hypothesis("element", 0.75, List.of("c")))),
        Map.entry(new NodeId("root/17"), new OnFailureMemory(true, 5, new Failure(new NodeId("root/17/0"), FailureKind.TRANSIENT, "com.example.RateLimited", "429"))),
        Map.entry(new NodeId("root/18"), new DelayMemory(instant)),
        Map.entry(new NodeId("root/19"), new EnsureMemory(Phase.USING, "sandbox-1", null, null)),
        Map.entry(new NodeId("root/20"), new EnsureMemory(Phase.RELEASING, new Hypothesis("held", 0.5, List.of("lock")), TickResult.FAILURE, new TaskId("task-4"))),
        Map.entry(new NodeId("root/21"), new LocalMemory(3)),
        Map.entry(new NodeId("root/22"), new LocalMemory(new Hypothesis("local", 0.25, List.of("a")))),
        Map.entry(new NodeId("root/23"), new LocalMemory(List.of(new Hypothesis("one", 0.1, List.of()),
            new Hypothesis("two", 0.2, List.of("b"))))),
        Map.entry(new NodeId("root/24"), new ForEachMemory(0, null)),
        Map.entry(new NodeId("root/25"), new ForEachMemory(1, "chapter")),
        Map.entry(new NodeId("root/26"), new SemaphoreMemory(List.of(
            new ResolvedPermit(1, "repo", "warmuuh/jabet", 1), new ResolvedPermit(0, "team", "blue", 3)),
            1, instant, instant.plusSeconds(30), 2, null, null)),
        Map.entry(new NodeId("root/27"), new SemaphoreMemory(List.of(new ResolvedPermit(0, "team", "blue", 3)),
            0, instant, null, 1, TickResult.FAILURE,
            new Failure(new NodeId("root/27"), FailureKind.ERROR, "com.github.warmuuh.jabet.exception.PermitTimeoutException", "no slot"))));
    TreeState state = TreeState.restore(RunId.random(), TREE, memory);

    // when
    TreeState decoded = codec.decodeState(codec.encodeState(state));

    // then
    assertThat(decoded.runId()).isEqualTo(state.runId());
    assertThat(decoded.tree()).isEqualTo(TREE);
    assertThat(decoded.memorySnapshot()).isEqualTo(memory);
  }

  @Test
  void roundTripsFailures() {
    // given
    JabetCodec codec = createCodec();
    TreeState state = new TreeState(RunId.random(), TREE);
    state.recordFailure(new Failure(new NodeId("root/0"), FailureKind.ERROR, "java.lang.IllegalStateException", "first"));
    state.recordFailure(new Failure(new NodeId("root/1"), FailureKind.TRANSIENT, "com.example.RateLimited", "429"));
    TreeState runFailure = new TreeState(RunId.random(), TREE);
    runFailure.recordFailure(new Failure(null, FailureKind.ERROR, null, null));

    // when
    TreeState decoded = codec.decodeState(codec.encodeState(state));
    TreeState decodedRunFailure = codec.decodeState(codec.encodeState(runFailure));
    TreeState decodedEmpty = codec.decodeState(codec.encodeState(new TreeState(RunId.random(), TREE)));

    // then
    assertThat(decoded.lastFailure()).contains(
        new Failure(new NodeId("root/1"), FailureKind.TRANSIENT, "com.example.RateLimited", "429"));
    assertThat(decoded.failureCount()).isEqualTo(2);
    assertThat(decodedRunFailure.lastFailure()).contains(new Failure(null, FailureKind.ERROR, null, null));
    assertThat(decodedEmpty.lastFailure()).isEmpty();
    assertThat(decodedEmpty.failureCount()).isZero();
    assertThat(decoded.takeRecordedFailures()).isEmpty(); // only for the current tick
  }

  @Test
  void roundTripsStartTime() {
    // given
    JabetCodec codec = createCodec();
    TreeState state = new TreeState(RunId.random(), TREE);
    state.startedAt(Instant.parse("2026-12-03T10:15:30.123Z"));

    // when
    TreeState decoded = codec.decodeState(codec.encodeState(state));
    TreeState decodedWithout = codec.decodeState(codec.encodeState(new TreeState(RunId.random(), TREE)));

    // then
    assertThat(decoded.startedAt()).contains(Instant.parse("2026-12-03T10:15:30.123Z"));
    assertThat(decodedWithout.startedAt()).isEmpty();
  }

  @Test
  void roundTripsEventInbox() {
    // given
    JabetCodec codec = createCodec();
    Hypothesis event = new Hypothesis("from chat", 0.5, List.of("message"));
    TreeState state = TreeState.restore(RunId.random(), TREE, Map.of(),
        List.of(event, "plain text"));

    // when
    TreeState decoded = codec.decodeState(codec.encodeState(state));

    // then
    assertThat(decoded.eventsSnapshot()).containsExactly(event, "plain text");
  }

  @Test
  void roundTripsReceiveTimesOfEvents() {
    // given
    JabetCodec codec = createCodec();
    Instant receivedAt = Instant.parse("2026-12-01T10:15:30.123Z");
    TreeState state = new TreeState();
    state.addEvent("timed", receivedAt);
    state.addEvent("untimed");

    // when
    TreeState decoded = codec.decodeState(codec.encodeState(state));

    // then
    assertThat(decoded.inboxSnapshot()).containsExactly(
        new TreeState.InboxEvent("timed", receivedAt), new TreeState.InboxEvent("untimed", null));
  }

  @Test
  void roundTripsEmptyTreeStateOfUnnamedTree() {
    // given
    JabetCodec codec = createCodec();
    TreeState state = new TreeState();

    // when
    TreeState decoded = codec.decodeState(codec.encodeState(state));

    // then
    assertThat(decoded.runId()).isEqualTo(state.runId());
    assertThat(decoded.tree()).isNull();
    assertThat(decoded.isEmpty()).isTrue();
  }

  @Test
  void roundTripsBlackboard() {
    // given
    JabetCodec codec = createCodec();
    Investigation investigation = new Investigation("INC-1");
    investigation.setAbortRequested(true);
    investigation.getLog().add("hypothesis: bad deploy");
    investigation.setChannel(new ChatChannel("#incidents"));

    // when
    Investigation decoded = codec.decodeBlackboard(codec.encodeBlackboard(investigation),
        Investigation.class);

    // then
    assertThat(decoded).usingRecursiveComparison().isEqualTo(investigation);
  }

  @Test
  void roundTripsTaskValues() {
    // given
    JabetCodec codec = createCodec();
    Hypothesis hypothesis = new Hypothesis("bad deploy", 0.8, List.of("error spike", "deploy at 10:02"));

    // when / then
    assertThat(codec.decodeValue(codec.encodeValue(hypothesis))).isEqualTo(hypothesis);
    assertThat(codec.decodeValue(codec.encodeValue("traces"))).isEqualTo("traces");
    assertThat(codec.decodeValue(codec.encodeValue(42))).isEqualTo(42);
    assertThat(codec.decodeValue(codec.encodeValue(null))).isNull();
    Choice choice = new Choice("error spike", List.of("check deploys", "check database"));
    assertThat(codec.decodeValue(codec.encodeValue(choice))).isEqualTo(choice);
    CorrelatedRequest<Hypothesis> request = new CorrelatedRequest<>("root/1#x", hypothesis);
    assertThat(codec.decodeValue(codec.encodeValue(request))).isEqualTo(request);
  }

  @Test
  void roundTripsInterfaceTypedProperties() {
    // given
    JabetCodec codec = createCodec();
    Routed routed = new Routed("Apply?", new ChatChannel("#incidents"),
        List.of(new ChatChannel("#oncall")));
    Investigation investigation = new Investigation("INC-1");
    investigation.setLog(List.of("immutable"));
    investigation.setChannel(new ChatChannel("#incidents"));

    // when
    Object decodedValue = codec.decodeValue(codec.encodeValue(routed));
    Investigation decodedBlackboard = codec.decodeBlackboard(codec.encodeBlackboard(investigation),
        Investigation.class);

    // then
    assertThat(decodedValue).isEqualTo(routed);
    assertThat(decodedBlackboard).usingRecursiveComparison().isEqualTo(investigation);
  }

  @Test
  void roundTripsGenericTaskValues() {
    // given
    JabetCodec codec = createCodec();
    Hypothesis hypothesis = new Hypothesis("bad deploy", 0.8, List.of("error spike"));
    Tagged<Hypothesis> tagged = new Tagged<>("llm", hypothesis);
    Tagged<List<Hypothesis>> nested = new Tagged<>("all", List.of(hypothesis));
    List<Hypothesis> list = List.of(hypothesis, hypothesis);
    Map<String, Hypothesis> map = Map.of("first", hypothesis);

    // when / then
    assertThat(codec.decodeValue(codec.encodeValue(tagged))).isEqualTo(tagged);
    assertThat(codec.decodeValue(codec.encodeValue(nested))).isEqualTo(nested);
    assertThat(codec.decodeValue(codec.encodeValue(list))).isEqualTo(list);
    assertThat(codec.decodeValue(codec.encodeValue(map))).isEqualTo(map);
    assertThat(codec.decodeValue(codec.encodeValue(new Tagged<>("count", 3)))).isEqualTo(new Tagged<>("count", 3));
  }
}
