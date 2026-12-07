package com.github.warmuuh.jabet.builder;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.Backoff;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.JabetAction;
import com.github.warmuuh.jabet.core.JabetAsyncAction;
import com.github.warmuuh.jabet.core.Choice;
import com.github.warmuuh.jabet.core.CorrelatedRequest;
import com.github.warmuuh.jabet.core.JabetAbstractNode;
import com.github.warmuuh.jabet.core.JabetAwaitEvent;
import com.github.warmuuh.jabet.core.JabetChoose;
import com.github.warmuuh.jabet.core.JabetCondition;
import com.github.warmuuh.jabet.core.JabetCooldown;
import com.github.warmuuh.jabet.core.JabetDelay;
import com.github.warmuuh.jabet.core.JabetEnsure;
import com.github.warmuuh.jabet.core.JabetFireAndForget;
import com.github.warmuuh.jabet.core.JabetForEach;
import com.github.warmuuh.jabet.core.JabetForceFailure;
import com.github.warmuuh.jabet.core.JabetForceSuccess;
import com.github.warmuuh.jabet.core.JabetInverter;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.JabetOnFailure;
import com.github.warmuuh.jabet.core.JabetOnce;
import com.github.warmuuh.jabet.core.JabetParallel;
import com.github.warmuuh.jabet.core.JabetPollEvent;
import com.github.warmuuh.jabet.core.JabetReactiveSelector;
import com.github.warmuuh.jabet.core.JabetReactiveSequence;
import com.github.warmuuh.jabet.core.JabetRequestReply;
import com.github.warmuuh.jabet.core.JabetRepeat;
import com.github.warmuuh.jabet.core.JabetRepeatWhile;
import com.github.warmuuh.jabet.core.JabetRetry;
import com.github.warmuuh.jabet.core.JabetSelector;
import com.github.warmuuh.jabet.core.JabetSemaphore;
import com.github.warmuuh.jabet.core.JabetSequence;
import com.github.warmuuh.jabet.core.JabetTimeout;
import com.github.warmuuh.jabet.core.JabetWithLocal;
import com.github.warmuuh.jabet.core.Local;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.core.ParallelPolicy;
import com.github.warmuuh.jabet.core.Permit;
import com.github.warmuuh.jabet.core.RetryPolicy;
import com.github.warmuuh.jabet.core.SideEffect;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.Work;
import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Duration;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Shared node factory methods of the fluent builder. Each method creates one node at the next
 * position and assigns its path-based {@link NodeId}.
 *
 * @param <SELF> concrete builder type, returned for chaining
 */
public abstract sealed class NodeBuilder<BB, SELF extends NodeBuilder<BB, SELF>>
    permits SingleNodeBuilder, CompositeBuilder {

  protected final JabetServices services;

  protected NodeBuilder(JabetServices services) {
    this.services = services;
  }

  private JabetNode<BB, ?> lastAdded;

  /** Id of the node that the next factory call will create. */
  protected abstract NodeId nextId();

  /** Stores the node in the concrete builder. */
  protected abstract SELF append(JabetNode<BB, ?> node);

  private SELF add(JabetNode<BB, ?> node) {
    lastAdded = node;
    return append(node);
  }

  /** Labels the node that {@code added}, the factory call passed in, just added. */
  private SELF labeled(String label, SELF added) {
    return describeLast(lastNode("label").getMetadata().withLabel(label));
  }

  /** Sets the kind of the node added last; meant for fragments, e.g. {@code "human-approval"}. */
  public SELF kind(String kind) {
    return describeLast(lastNode("kind").getMetadata().withKind(kind));
  }

  private JabetNode<BB, ?> lastNode(String what) {
    if (lastAdded == null) {
      throw new JabetException(what + " must follow the node it describes");
    }
    return lastAdded;
  }

  @SuppressWarnings("unchecked")
  private SELF describeLast(NodeMetadata metadata) {
    ((JabetAbstractNode<BB, ?>) lastAdded).describe(metadata);
    return (SELF) this;
  }

  /** Action that succeeds unless it throws. */
  public SELF action(Consumer<BB> action) {
    return actionWithResult(blackboard -> {
      action.accept(blackboard);
      return TickResult.SUCCESS;
    });
  }

  /** Action that decides its own result, e.g. {@code RUNNING} while polling an external job. */
  public SELF actionWithResult(Function<BB, TickResult> action) {
    return add(new JabetAction<>(nextId(), action));
  }

  /**
   * Runs {@code work} outside the tick (on the {@code TaskExecutor} of the services) and returns
   * RUNNING until it is done. {@code input} and {@code apply} run on the ticking thread and are the
   * only parts that touch the blackboard.
   *
   * @param input reads what the work needs from the blackboard
   * @param work the slow part, e.g. an LLM or tool call; may throw checked exceptions; must not
   *     access the blackboard
   * @param apply writes the result of the work to the blackboard
   */
  public <I, R> SELF asyncAction(Function<BB, I> input, Work<I, R> work, BiConsumer<BB, R> apply) {
    return asyncActionWithResult(input, work, (blackboard, result) -> {
      apply.accept(blackboard, result);
      return TickResult.SUCCESS;
    });
  }

  /**
   * Like {@link #asyncAction}, but {@code apply} decides the result ({@code SUCCESS} or
   * {@code FAILURE}), e.g. depending on an LLM's verdict.
   */
  public <I, R> SELF asyncActionWithResult(Function<BB, I> input, Work<I, R> work,
      BiFunction<BB, R, TickResult> apply) {
    return add(new JabetAsyncAction<>(nextId(), services.taskExecutor(), input, work, apply));
  }

  /**
   * Best-effort side effect: runs {@code work} as a task (on the {@code TaskExecutor} of the
   * services) and succeeds right after submitting it, without waiting for it. Use it for things the
   * tree doesn't track, e.g. posting "still processing..." while a long task runs; unlike
   * {@link #asyncAction} it doesn't return RUNNING, so it doesn't preempt its siblings in a reactive
   * composite. The task runs at least once (work must be idempotent) but may be dropped, e.g. when
   * another pod takes the run over; its failures only show in the {@code jabet.task} metrics.
   *
   * @param input reads what the work needs from the blackboard (on the ticking thread)
   * @param work the side effect; may throw checked exceptions; must not access the blackboard
   */
  public <I> SELF fireAndForget(Function<BB, I> input, SideEffect<I> work) {
    return add(new JabetFireAndForget<>(nextId(), services.taskExecutor(), input, work));
  }

  /**
   * Sends a request as a task and waits for the reply to exactly that request (see
   * {@code JabetRequestReply}): {@code send} gets a {@link CorrelatedRequest} with a new correlation
   * id and {@code input(blackboard)}, e.g. to post a question; the external system signals the reply
   * event with that id, which {@code correlationOf} reads; {@code apply} decides the result. Replies
   * to earlier requests of the node (e.g. a late answer after a timeout) are discarded. See
   * {@code Human} for questions to humans.
   */
  public <I, E> SELF requestReply(Function<BB, I> input, Work<CorrelatedRequest<I>, ?> send,
      Class<E> replyType, Function<? super E, String> correlationOf,
      BiFunction<BB, ? super E, TickResult> apply) {
    return requestReply(input, send, (blackboard, result) -> { }, replyType, correlationOf, apply);
  }

  /**
   * Like {@link #requestReply(Function, Work, Class, Function, BiFunction)}, but {@code sent}
   * applies the result of {@code send} to the blackboard once the request was sent (e.g. the id of
   * the message that asked the question), before the reply is awaited.
   */
  public <I, S, E> SELF requestReply(Function<BB, I> input, Work<CorrelatedRequest<I>, S> send,
      BiConsumer<BB, ? super S> sent, Class<E> replyType, Function<? super E, String> correlationOf,
      BiFunction<BB, ? super E, TickResult> apply) {
    return add(new JabetRequestReply<>(nextId(), services.taskExecutor(), input, send, sent,
        replyType, correlationOf, apply));
  }

  /**
   * RUNNING until an event of {@code type} arrives for the run (see
   * {@code JabetRuntime.signal}); then applies it to the blackboard and succeeds.
   */
  public <E> SELF awaitEvent(Class<E> type, BiConsumer<BB, ? super E> apply) {
    return awaitEvent(type, (blackboard, event) -> true, apply);
  }

  /** Like {@link #awaitEvent(Class, BiConsumer)}, but only takes events that match. */
  public <E> SELF awaitEvent(Class<E> type, BiPredicate<BB, ? super E> matches,
      BiConsumer<BB, ? super E> apply) {
    return awaitEventWithResult(type, matches, (blackboard, event) -> {
      apply.accept(blackboard, event);
      return TickResult.SUCCESS;
    });
  }

  /**
   * Like {@link #awaitEvent(Class, BiPredicate, BiConsumer)}, but {@code apply} decides the result,
   * e.g. {@code FAILURE} when a human rejects.
   */
  public <E> SELF awaitEventWithResult(Class<E> type, BiPredicate<BB, ? super E> matches,
      BiFunction<BB, ? super E, TickResult> apply) {
    return add(new JabetAwaitEvent<>(nextId(), type, matches, apply));
  }

  /**
   * Non-blocking: applies all events of {@code type} that are in the run's inbox; succeeds if
   * {@code apply} returned SUCCESS for one of them, fails otherwise (also without events). Use it in
   * guards, e.g. to abort when a chat message says "false alarm".
   */
  public <E> SELF pollEvent(Class<E> type, BiFunction<BB, ? super E, TickResult> apply) {
    return pollEvent(type, (blackboard, event) -> true, apply);
  }

  /**
   * Like {@link #pollEvent(Class, BiFunction)}, but only takes events that match; the others stay
   * in the inbox, so a guard and an {@code awaitEvent} can share an event type.
   */
  public <E> SELF pollEvent(Class<E> type, BiPredicate<BB, ? super E> matches,
      BiFunction<BB, ? super E, TickResult> apply) {
    return add(new JabetPollEvent<>(nextId(), type, matches, apply));
  }

  /**
   * Waits: RUNNING until {@code duration} has passed since its first tick (measured with the
   * services' clock), then SUCCESS, e.g. before posting a heartbeat or polling again.
   */
  public SELF delay(Duration duration) {
    return add(new JabetDelay<>(nextId(), duration, services.clock()));
  }

  /**
   * Adds a reusable fragment at this position, e.g. one provided by another module:
   * {@code .subtree(Human.approval(...))}. The fragment defines exactly one node (wrap several in a
   * sequence) and gets the same services as this tree.
   */
  public SELF subtree(Consumer<SingleNodeBuilder<BB>> fragment) {
    return add(SingleNodeBuilder.buildAt(nextId(), "subtree", services, fragment));
  }

  /** The services of the tree being built, for fragments that need infrastructure. */
  public JabetServices services() {
    return services;
  }

  public SELF condition(Predicate<BB> condition) {
    return add(new JabetCondition<>(nextId(), condition));
  }

  /**
   * Decides as a task which single child to run, then runs it. {@code decide} gets the
   * {@code situation} and the children's labels as options and returns the index to run; it may run
   * on another pod. See {@code Llm.selector} for an LLM making the choice.
   */
  public SELF choose(Function<BB, String> situation, Work<Choice, Integer> decide,
      Consumer<CompositeBuilder<BB>> children) {
    return choose(situation, decide, (blackboard, index) -> index, children);
  }

  /**
   * Like {@link #choose(Function, Work, Consumer)}, but {@code decide} returns any task value (e.g.
   * the index with a reason) and {@code apply} turns it into the index to run. {@code apply} runs on
   * the ticking thread, so it may also record the decision on the blackboard.
   */
  public <R> SELF choose(Function<BB, String> situation, Work<Choice, R> decide,
      BiFunction<BB, R, Integer> apply, Consumer<CompositeBuilder<BB>> children) {
    return composite("choose", children,
        (id, nodes) -> new JabetChoose<>(id, services.taskExecutor(), situation, decide, apply, nodes));
  }

  /** Runs children in order until one fails (logical AND). */
  public SELF sequence(Consumer<CompositeBuilder<BB>> children) {
    return composite("sequence", children, JabetSequence::new);
  }

  /** Runs children in order until one succeeds (logical OR, fallback). */
  public SELF selector(Consumer<CompositeBuilder<BB>> children) {
    return composite("selector", children, JabetSelector::new);
  }

  /**
   * Sequence that re-checks all children from the first one on every tick, so earlier conditions
   * guard the running child and cancel it as soon as they fail. Wrap actions before the running
   * child in {@link #once} so they don't repeat.
   */
  public SELF reactiveSequence(Consumer<CompositeBuilder<BB>> children) {
    return composite("reactiveSequence", children, JabetReactiveSequence::new);
  }

  /**
   * Selector that re-checks all children from the first one on every tick; an earlier child that
   * succeeds or runs cancels a later running child (priority preemption).
   */
  public SELF reactiveSelector(Consumer<CompositeBuilder<BB>> children) {
    return composite("reactiveSelector", children, JabetReactiveSelector::new);
  }

  /**
   * Ticks all children on every tick until the policy decides; children still running then are
   * cancelled. Use async children to get real concurrency.
   */
  public SELF parallel(ParallelPolicy policy, Consumer<CompositeBuilder<BB>> children) {
    return composite("parallel", children, (id, nodes) -> new JabetParallel<>(id, policy, nodes));
  }

  /** Swaps {@code SUCCESS} and {@code FAILURE} of the child. */
  public SELF inverter(Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("inverter", child, JabetInverter::new);
  }

  /** Succeeds even if the child fails, e.g. for optional steps. */
  public SELF forceSuccess(Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("forceSuccess", child, JabetForceSuccess::new);
  }

  /** Fails even if the child succeeds. */
  public SELF forceFailure(Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("forceFailure", child, JabetForceFailure::new);
  }

  /**
   * Runs the child until it finishes and keeps its result until reset (by an enclosing
   * retry / repeat or a new run). Use it for side effects inside reactive composites.
   */
  public SELF once(Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("once", child, JabetOnce::new);
  }

  /** Runs the child up to {@code maxAttempts} times until it succeeds, retrying right away. */
  public SELF retry(int maxAttempts, Consumer<SingleNodeBuilder<BB>> child) {
    return retry(RetryPolicy.attempts(maxAttempts), child);
  }

  /**
   * Runs the child until it succeeds, as the policy says: how often, how long to wait between
   * attempts ({@link Backoff}, measured with the services' clock) and which errors to retry, e.g.
   * {@code retry(RetryPolicy.attempts(5).withBackoff(Backoff.exponential(ofSeconds(1), ofMinutes(1)))
   * .retryOn(Failure::isTransient), ...)} for an LLM call that may hit a rate limit.
   */
  public SELF retry(RetryPolicy policy, Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("retry", child, (id, node) -> new JabetRetry<>(id, policy, services.clock(), node));
  }

  /**
   * Runs {@code body}; if it fails, runs {@code handler} and gives it the body's {@link Failure} as
   * a read-only {@link Local} (null if the body failed without an error), e.g. to tell a human why,
   * roll back or choose another strategy by {@code failure.kind()}: {@code onFailure(body -> ...,
   * (failure, h) -> h.action(bb -> bb.notify(failure.get().message())))}. The handler's result is
   * the result: it recovers with {@code SUCCESS}; wrap it in {@code forceFailure} to only react.
   * Like any local the failure is only available inside {@code handler} on the ticking thread;
   * pass it into a task through its {@code input}.
   */
  public SELF onFailure(Consumer<SingleNodeBuilder<BB>> body,
      BiConsumer<Local<Failure>, SingleNodeBuilder<BB>> handler) {
    return addOnFailure(new Local<>("failure"), body, handler);
  }

  /** Like {@link #onFailure(Consumer, BiConsumer)}; {@code name} is the local's name and the node's label. */
  public SELF onFailure(String name, Consumer<SingleNodeBuilder<BB>> body,
      BiConsumer<Local<Failure>, SingleNodeBuilder<BB>> handler) {
    return labeled(name, addOnFailure(new Local<>(name), body, handler));
  }

  private SELF addOnFailure(Local<Failure> local, Consumer<SingleNodeBuilder<BB>> body,
      BiConsumer<Local<Failure>, SingleNodeBuilder<BB>> handler) {
    NodeId id = nextId();
    JabetNode<BB, ?> bodyNode = SingleNodeBuilder.buildChild(id, "onFailure", services, body);
    JabetNode<BB, ?> handlerNode = SingleNodeBuilder.buildAt(id.child(1), "onFailure handler",
        services, builder -> handler.accept(local, builder));
    return add(new JabetOnFailure<>(id, bodyNode, local, handlerNode));
  }

  /**
   * Runs {@code body}, then {@code release} on every path: after the body succeeded or failed, and
   * when the node is cancelled while the body runs (preempted by a reactive parent, a
   * {@code timeout} above it, a cancelled run). The result is the body's, after the release
   * finished; if the release fails after a successful body, the node fails. On cancel the release
   * is submitted fire-and-forget (nobody waits for it).
   *
   * @param releaseInput reads what the release needs from the blackboard, once, when the body
   *     starts; kept in the node's memory, so it must be codec-friendly
   * @param release the cleanup, run as a task (at least once, on any pod): must be idempotent and
   *     must not access the blackboard
   */
  public <I> SELF ensure(Function<BB, I> releaseInput, Consumer<SingleNodeBuilder<BB>> body,
      SideEffect<I> release) {
    NodeId id = nextId();
    JabetNode<BB, ?> bodyNode = SingleNodeBuilder.buildChild(id, "ensure", services, body);
    add(new JabetEnsure<>(id, services.taskExecutor(), null, releaseInput, bodyNode, release));
    return kind("ensure");
  }

  /**
   * Acquire / use / release: runs {@code acquire}, and only if it succeeded {@code use} and then
   * {@code release}, on every path like {@link #ensure}. If {@code acquire} fails or is cancelled,
   * nothing is released.
   *
   * @param releaseInput reads what the release needs (e.g. the id {@code acquire} wrote) from the
   *     blackboard, once, right after {@code acquire} succeeded
   */
  public <I> SELF resource(Consumer<SingleNodeBuilder<BB>> acquire, Function<BB, I> releaseInput,
      Consumer<SingleNodeBuilder<BB>> use, SideEffect<I> release) {
    NodeId id = nextId();
    JabetNode<BB, ?> acquireNode = SingleNodeBuilder.buildChild(id, "resource", services, acquire);
    JabetNode<BB, ?> useNode = SingleNodeBuilder.buildAt(id.child(1), "resource use", services, use);
    add(new JabetEnsure<>(id, services.taskExecutor(), acquireNode, releaseInput, useNode, release));
    return kind("resource");
  }

  /**
   * Runs {@code body} while holding a slot of the semaphore {@code permit}: at most its limit of
   * runs per key run the body at the same time, e.g. {@code semaphore(Permit.of("sandbox-per-team",
   * StoryRun::getTeam, 3), body -> ...)}. A run without a free slot waits (durably, without a
   * thread, FIFO per key) until a release hands it one. The slot is freed on every path: after the
   * body, on cancel and when the run ends. See {@link JabetSemaphore}.
   */
  public SELF semaphore(Permit<BB> permit, Consumer<SingleNodeBuilder<BB>> body) {
    return semaphore(List.of(permit), body);
  }

  /**
   * Like {@link #semaphore(Permit, Consumer)} with several slots, e.g. one per team and one per
   * repository. They are taken in a fixed order (by name and key), so that no two runs deadlock.
   */
  public SELF semaphore(List<Permit<BB>> permits, Consumer<SingleNodeBuilder<BB>> body) {
    return decorator("semaphore", body, (id, node) -> new JabetSemaphore<>(id, permits,
        services.clock(), services.meterRegistry(), node));
  }

  /** Runs the child {@code times} times in a row; fails as soon as the child fails. */
  public SELF repeat(int times, Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("repeat", child, (id, node) -> new JabetRepeat<>(id, times, node));
  }

  /**
   * Like {@link #repeat(int, Consumer)}, and gives {@code body} the 0-based iteration as a
   * read-only {@link Local}, e.g. {@code repeat("round", 3, (round, b) -> b.action(bb ->
   * bb.log("round " + round.get())))}. Like any local it is only available inside {@code body} on
   * the ticking thread. {@code name} is also the node's label.
   */
  public SELF repeat(String name, int times, BiConsumer<Local<Integer>, SingleNodeBuilder<BB>> body) {
    NodeId id = nextId();
    Local<Integer> local = new Local<>(name);
    JabetNode<BB, ?> child = SingleNodeBuilder.buildChild(id, "repeat", services,
        builder -> body.accept(local, builder));
    return labeled(name, add(new JabetRepeat<>(id, times, local, child)));
  }

  /**
   * Runs the child as long as {@code condition} holds, checked before every iteration; succeeds
   * once it is false. Fails if the child fails or the condition still holds after
   * {@code maxIterations} iterations.
   */
  public SELF repeatWhile(Predicate<BB> condition, int maxIterations,
      Consumer<SingleNodeBuilder<BB>> child) {
    return repeatWhile((blackboard, iteration) -> condition.test(blackboard), maxIterations, child);
  }

  /**
   * Like {@link #repeatWhile(Predicate, int, Consumer)}, but the condition also gets the number of
   * iterations that already ran (0 before the first), e.g.
   * {@code repeatWhile((bb, i) -> i < bb.getMaxRounds(), 10, ...)}.
   */
  public SELF repeatWhile(BiPredicate<BB, Integer> condition, int maxIterations,
      Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("repeatWhile", child,
        (id, node) -> new JabetRepeatWhile<>(id, condition, maxIterations, node));
  }

  /**
   * Gives {@code body} a local value instead of a blackboard field, e.g. a loop counter:
   * {@code withLocal("round", () -> 0, (round, b) -> b.repeatWhile(bb -> round.get() < 3, 10, r -> r
   * .action(bb -> round.update(i -> i + 1))))}. The value is kept in the node's memory (persisted
   * with the run, so it must be codec-friendly) and dropped when the body finishes or is
   * cancelled. Only nodes inside {@code body} can use the handle, and only on the ticking thread,
   * not in work that runs as a task. {@code name} is also the node's label.
   *
   * @param initial creates the value when the body starts; may return null
   */
  public <T> SELF withLocal(String name, Supplier<? extends T> initial,
      BiConsumer<Local<T>, SingleNodeBuilder<BB>> body) {
    NodeId id = nextId();
    Local<T> local = new Local<>(name);
    JabetNode<BB, ?> child = SingleNodeBuilder.buildChild(id, "withLocal", services,
        builder -> body.accept(local, builder));
    return labeled(name, add(new JabetWithLocal<>(id, local, initial, child)));
  }

  /**
   * Runs {@code body} for every element of {@code items}, one after the other, and gives it the
   * current element as a read-only {@link Local}, e.g. {@code forEach("chapter", bb ->
   * bb.getChapters(), (chapter, b) -> b.subtree(writeChapter(chapter)))}. Fails as soon as the
   * body fails. The element is kept in the node's memory (persisted with the run, so it must be
   * codec-friendly); like any local it is only available inside {@code body} on the ticking thread,
   * and {@link Local#set} on it throws. {@code name} is also the node's label.
   */
  public <T> SELF forEach(String name, Function<BB, ? extends List<? extends T>> items,
      BiConsumer<Local<T>, SingleNodeBuilder<BB>> body) {
    NodeId id = nextId();
    Local<T> local = new Local<>(name);
    JabetNode<BB, ?> child = SingleNodeBuilder.buildChild(id, "forEach", services,
        builder -> body.accept(local, builder));
    return labeled(name, add(new JabetForEach<>(id, local, items, child)));
  }

  /** Fails and cancels the child if it is still running after {@code duration}. */
  public SELF timeout(Duration duration, Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("timeout", child,
        (id, node) -> new JabetTimeout<>(id, duration, services.clock(), node));
  }

  /**
   * After the child finishes, fails without ticking it until {@code duration} has passed.
   * Rate-limits tool calls or messages.
   */
  public SELF cooldown(Duration duration, Consumer<SingleNodeBuilder<BB>> child) {
    return decorator("cooldown", child,
        (id, node) -> new JabetCooldown<>(id, duration, services.clock(), node));
  }

  // Variants with a label, e.g. {@code .sequence("investigate", steps -> ...)}: the label describes
  // the node for humans and tooling, and is what {@code choose} offers as option.

  public SELF action(String label, Consumer<BB> action) {
    return labeled(label, action(action));
  }

  public SELF actionWithResult(String label, Function<BB, TickResult> action) {
    return labeled(label, actionWithResult(action));
  }

  public <I, R> SELF asyncAction(String label, Function<BB, I> input, Work<I, R> work,
      BiConsumer<BB, R> apply) {
    return labeled(label, asyncAction(input, work, apply));
  }

  public <I, R> SELF asyncActionWithResult(String label, Function<BB, I> input, Work<I, R> work,
      BiFunction<BB, R, TickResult> apply) {
    return labeled(label, asyncActionWithResult(input, work, apply));
  }

  public <I> SELF fireAndForget(String label, Function<BB, I> input, SideEffect<I> work) {
    return labeled(label, fireAndForget(input, work));
  }

  public <I, E> SELF requestReply(String label, Function<BB, I> input,
      Work<CorrelatedRequest<I>, ?> send, Class<E> replyType,
      Function<? super E, String> correlationOf, BiFunction<BB, ? super E, TickResult> apply) {
    return labeled(label, requestReply(input, send, replyType, correlationOf, apply));
  }

  public <I, S, E> SELF requestReply(String label, Function<BB, I> input,
      Work<CorrelatedRequest<I>, S> send, BiConsumer<BB, ? super S> sent, Class<E> replyType,
      Function<? super E, String> correlationOf, BiFunction<BB, ? super E, TickResult> apply) {
    return labeled(label, requestReply(input, send, sent, replyType, correlationOf, apply));
  }

  public <E> SELF awaitEvent(String label, Class<E> type, BiConsumer<BB, ? super E> apply) {
    return labeled(label, awaitEvent(type, apply));
  }

  public <E> SELF awaitEvent(String label, Class<E> type, BiPredicate<BB, ? super E> matches,
      BiConsumer<BB, ? super E> apply) {
    return labeled(label, awaitEvent(type, matches, apply));
  }

  public <E> SELF awaitEventWithResult(String label, Class<E> type,
      BiPredicate<BB, ? super E> matches, BiFunction<BB, ? super E, TickResult> apply) {
    return labeled(label, awaitEventWithResult(type, matches, apply));
  }

  public <E> SELF pollEvent(String label, Class<E> type,
      BiFunction<BB, ? super E, TickResult> apply) {
    return labeled(label, pollEvent(type, apply));
  }

  public <E> SELF pollEvent(String label, Class<E> type, BiPredicate<BB, ? super E> matches,
      BiFunction<BB, ? super E, TickResult> apply) {
    return labeled(label, pollEvent(type, matches, apply));
  }

  public SELF delay(String label, Duration duration) {
    return labeled(label, delay(duration));
  }

  /** Adds the fragment and labels its node, e.g. {@code .subtree("approve fix", Human.approval(...))}. */
  public SELF subtree(String label, Consumer<SingleNodeBuilder<BB>> fragment) {
    return labeled(label, subtree(fragment));
  }

  public SELF condition(String label, Predicate<BB> condition) {
    return labeled(label, condition(condition));
  }

  public SELF choose(String label, Function<BB, String> situation, Work<Choice, Integer> decide,
      Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, choose(situation, decide, children));
  }

  public <R> SELF choose(String label, Function<BB, String> situation, Work<Choice, R> decide,
      BiFunction<BB, R, Integer> apply, Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, choose(situation, decide, apply, children));
  }

  public SELF sequence(String label, Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, sequence(children));
  }

  public SELF selector(String label, Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, selector(children));
  }

  public SELF reactiveSequence(String label, Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, reactiveSequence(children));
  }

  public SELF reactiveSelector(String label, Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, reactiveSelector(children));
  }

  public SELF parallel(String label, ParallelPolicy policy, Consumer<CompositeBuilder<BB>> children) {
    return labeled(label, parallel(policy, children));
  }

  public SELF inverter(String label, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, inverter(child));
  }

  public SELF forceSuccess(String label, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, forceSuccess(child));
  }

  public SELF forceFailure(String label, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, forceFailure(child));
  }

  public SELF once(String label, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, once(child));
  }

  public SELF retry(String label, int maxAttempts, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, retry(maxAttempts, child));
  }

  public SELF retry(String label, RetryPolicy policy, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, retry(policy, child));
  }

  public <I> SELF ensure(String label, Function<BB, I> releaseInput,
      Consumer<SingleNodeBuilder<BB>> body, SideEffect<I> release) {
    return labeled(label, ensure(releaseInput, body, release));
  }

  public <I> SELF resource(String label, Consumer<SingleNodeBuilder<BB>> acquire,
      Function<BB, I> releaseInput, Consumer<SingleNodeBuilder<BB>> use, SideEffect<I> release) {
    return labeled(label, resource(acquire, releaseInput, use, release));
  }

  public SELF semaphore(String label, Permit<BB> permit, Consumer<SingleNodeBuilder<BB>> body) {
    return labeled(label, semaphore(permit, body));
  }

  public SELF semaphore(String label, List<Permit<BB>> permits, Consumer<SingleNodeBuilder<BB>> body) {
    return labeled(label, semaphore(permits, body));
  }

  public SELF repeat(String label, int times, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, repeat(times, child));
  }

  public SELF repeatWhile(String label, Predicate<BB> condition, int maxIterations,
      Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, repeatWhile(condition, maxIterations, child));
  }

  public SELF repeatWhile(String label, BiPredicate<BB, Integer> condition, int maxIterations,
      Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, repeatWhile(condition, maxIterations, child));
  }

  public SELF timeout(String label, Duration duration, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, timeout(duration, child));
  }

  public SELF cooldown(String label, Duration duration, Consumer<SingleNodeBuilder<BB>> child) {
    return labeled(label, cooldown(duration, child));
  }

  private SELF decorator(String type, Consumer<SingleNodeBuilder<BB>> child,
      BiFunction<NodeId, JabetNode<BB, ?>, JabetNode<BB, ?>> factory) {
    NodeId id = nextId();
    return add(factory.apply(id, SingleNodeBuilder.buildChild(id, type, services, child)));
  }

  private SELF composite(String type, Consumer<CompositeBuilder<BB>> children,
      BiFunction<NodeId, List<JabetNode<BB, ?>>, JabetNode<BB, ?>> factory) {
    NodeId id = nextId();
    CompositeBuilder<BB> childBuilder = new CompositeBuilder<>(id, services);
    children.accept(childBuilder);
    if (childBuilder.isEmpty()) {
      throw new JabetException(type + " " + id + " has no children");
    }
    return add(factory.apply(id, childBuilder.build()));
  }
}
