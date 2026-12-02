package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetAsyncAction.AsyncMemory;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Leaf that runs slow work (LLM / tool calls) outside the tick:
 * <ol>
 *   <li>first tick: reads {@code input} from the blackboard, submits {@code work(input)} to the
 *       {@link TaskExecutor} and returns RUNNING;</li>
 *   <li>later ticks: polls the task; RUNNING while it is pending;</li>
 *   <li>when it is done: returns {@code apply(blackboard, result)}.</li>
 * </ol>
 * The work function never sees the blackboard, as it runs on another thread (or later another pod).
 * If input, work or apply throws, or the task is lost, the node fails and records a {@link Failure}
 * (kind {@link FailureKind#LOST} for a lost task). Cancelling interrupts the task.
 */
public final class JabetAsyncAction<BB, I, R> extends JabetAbstractNode<BB, AsyncMemory>
    implements TaskNode {

  public record AsyncMemory(TaskId taskId) implements NodeMemory {}

  private final TaskExecutor taskExecutor;
  private final Function<BB, I> input;
  private final Work<I, R> work;
  private final BiFunction<BB, R, TickResult> apply;

  public JabetAsyncAction(NodeId nodeId, TaskExecutor taskExecutor, Function<BB, I> input,
      Work<I, R> work, BiFunction<BB, R, TickResult> apply) {
    super(nodeId, new AsyncMemory(null));
    this.taskExecutor = taskExecutor;
    this.input = input;
    this.work = work;
    this.apply = apply;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    TaskId taskId = getMemory(treeState).taskId();
    if (taskId == null) {
      return start(blackboard, treeState);
    }
    TaskStatus status = taskExecutor.poll(taskId);
    if (status instanceof TaskStatus.Pending) {
      return TickResult.RUNNING;
    }
    resetMemory(treeState);
    if (status instanceof TaskStatus.Succeeded(Object value)) {
      return applyResult(blackboard, value, treeState);
    }
    return failTask(treeState, status);
  }

  private TickResult start(BB blackboard, TreeState treeState) {
    I taskInput;
    try {
      taskInput = input.apply(blackboard);
    } catch (Exception e) {
      return fail(treeState, e);
    }
    TaskRequest request = new TaskRequest(treeState.runId(), treeState.treeName(), getNodeId(), taskInput);
    TaskId taskId = taskExecutor.submit(request, this::execute);
    setMemory(treeState, new AsyncMemory(taskId));
    return TickResult.RUNNING;
  }

  /**
   * Runs the work function on an input produced by this node's input function. Used by executors,
   * also on pods that did not submit the task.
   */
  @Override
  @SuppressWarnings("unchecked")
  public Object execute(Object taskInput) {
    return Work.run(work, (I) taskInput);
  }

  @SuppressWarnings("unchecked")
  private TickResult applyResult(BB blackboard, Object value, TreeState treeState) {
    try {
      TickResult result = apply.apply(blackboard, (R) value);
      return result == TickResult.RUNNING || result == null ? TickResult.FAILURE : result;
    } catch (Exception e) {
      return fail(treeState, e);
    }
  }

  @Override
  public Optional<TaskId> pendingTask(TreeState treeState) {
    return Optional.ofNullable(getMemory(treeState).taskId());
  }

  @Override
  public void cancel(TreeState treeState) {
    TaskId taskId = getMemory(treeState).taskId();
    if (taskId != null) {
      taskExecutor.cancel(taskId);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    resetMemory(treeState);
  }
}
