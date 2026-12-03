package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetRequestReply.RequestReplyMemory;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Leaf that sends a request and waits for the reply to exactly that request, e.g. a question to a
 * human:
 * <ol>
 *   <li>first tick: creates a correlation id, submits {@code send} with a {@link CorrelatedRequest}
 *       of the id and {@code input(blackboard)} as a task and returns RUNNING;</li>
 *   <li>once the task succeeded: applies its result with {@code sent(blackboard, result)} (e.g. the
 *       message id of a posted question), then RUNNING until an event of the reply type arrives whose
 *       {@code correlationOf} is the id, then returns {@code apply(blackboard, reply)}.</li>
 * </ol>
 * Every activation sends a new request with a new id, so a late or duplicate reply to an earlier
 * request (e.g. of a previous {@code retry} attempt, or after a {@code timeout}) is never taken for
 * the current one. The ids start with the node id, so the node discards such stale replies from the
 * inbox. A failing task, input or apply fails the node; cancelling cancels the task.
 */
public final class JabetRequestReply<BB, I, S, E> extends JabetAbstractNode<BB, RequestReplyMemory>
    implements TaskNode {

  /** {@code task} is set while the request is being sent; {@code correlationId} while active. */
  public record RequestReplyMemory(TaskId task, String correlationId) implements NodeMemory {}

  private final TaskExecutor taskExecutor;
  private final Function<BB, I> input;
  private final Work<CorrelatedRequest<I>, S> send;
  private final BiConsumer<BB, ? super S> sent;
  private final Class<E> replyType;
  private final Function<? super E, String> correlationOf;
  private final BiFunction<BB, ? super E, TickResult> apply;

  public JabetRequestReply(NodeId nodeId, TaskExecutor taskExecutor, Function<BB, I> input,
      Work<CorrelatedRequest<I>, S> send, BiConsumer<BB, ? super S> sent, Class<E> replyType,
      Function<? super E, String> correlationOf, BiFunction<BB, ? super E, TickResult> apply) {
    super(nodeId, new RequestReplyMemory(null, null));
    this.taskExecutor = taskExecutor;
    this.input = input;
    this.send = send;
    this.sent = sent;
    this.replyType = replyType;
    this.correlationOf = correlationOf;
    this.apply = apply;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    RequestReplyMemory memory = getMemory(treeState);
    if (memory.correlationId() == null) {
      return start(blackboard, treeState);
    }
    if (memory.task() != null) {
      TaskStatus status = taskExecutor.poll(memory.task());
      if (status instanceof TaskStatus.Pending) {
        return TickResult.RUNNING;
      }
      if (!(status instanceof TaskStatus.Succeeded)) {
        resetMemory(treeState);
        return failTask(treeState, status);
      }
      try {
        sent.accept(blackboard, sentValue(status));
      } catch (Exception e) {
        resetMemory(treeState);
        return fail(treeState, e);
      }
      setMemory(treeState, new RequestReplyMemory(null, memory.correlationId()));
    }
    discardStaleReplies(memory.correlationId(), treeState);
    Optional<E> reply = treeState.takeEvent(replyType,
        event -> memory.correlationId().equals(correlationOfQuietly(event)));
    if (reply.isEmpty()) {
      return TickResult.RUNNING;
    }
    resetMemory(treeState);
    try {
      TickResult result = apply.apply(blackboard, reply.get());
      return result == TickResult.RUNNING || result == null ? TickResult.FAILURE : result;
    } catch (Exception e) {
      return fail(treeState, e);
    }
  }

  private TickResult start(BB blackboard, TreeState treeState) {
    I payload;
    try {
      payload = input.apply(blackboard);
    } catch (Exception e) {
      return fail(treeState, e);
    }
    String correlationId = getNodeId().id() + "#" + UUID.randomUUID();
    discardStaleReplies(correlationId, treeState);
    TaskRequest request = new TaskRequest(treeState.runId(), treeState.tree(), getNodeId(),
        new CorrelatedRequest<>(correlationId, payload));
    TaskId task = taskExecutor.submit(request, this::execute);
    setMemory(treeState, new RequestReplyMemory(task, correlationId));
    return TickResult.RUNNING;
  }

  /** Removes replies to earlier requests of this node: same id prefix, other id. */
  private void discardStaleReplies(String current, TreeState treeState) {
    String prefix = getNodeId().id() + "#";
    Optional<E> stale;
    do {
      stale = treeState.takeEvent(replyType, event -> {
        String id = correlationOfQuietly(event);
        return id != null && id.startsWith(prefix) && !id.equals(current);
      });
    } while (stale.isPresent());
  }

  @SuppressWarnings("unchecked")
  private S sentValue(TaskStatus status) {
    return (S) ((TaskStatus.Succeeded) status).value();
  }

  private String correlationOfQuietly(E event) {
    try {
      return correlationOf.apply(event);
    } catch (Exception e) {
      return null;
    }
  }

  @Override
  @SuppressWarnings("unchecked")
  public Object execute(Object taskInput) {
    return Work.run(send, (CorrelatedRequest<I>) taskInput);
  }

  @Override
  public Optional<TaskId> pendingTask(TreeState treeState) {
    return Optional.ofNullable(getMemory(treeState).task());
  }

  @Override
  public void cancel(TreeState treeState) {
    TaskId task = getMemory(treeState).task();
    if (task != null) {
      taskExecutor.cancel(task);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    resetMemory(treeState);
  }
}
