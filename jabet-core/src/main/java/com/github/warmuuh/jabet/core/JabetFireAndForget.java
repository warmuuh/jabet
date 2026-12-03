package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.NodeMemory.EmptyNodeMemory;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Best-effort side effect, e.g. posting "still processing..." while a long task runs: reads
 * {@code input} from the blackboard, submits {@code work(input)} to the {@link TaskExecutor} and
 * returns SUCCESS right away. Nobody waits for the task: it is submitted with
 * {@link TaskRequest#skipNotify()}, so finishing doesn't wake the run, and its outcome only shows in
 * the {@code jabet.task} metrics. It runs at least once like every task (on any pod), but it may also
 * be dropped, e.g. cancelled as orphan when another pod takes the run over, or still run after the
 * run has finished. Keeps no memory; if {@code input} throws, the node fails and records it.
 */
public final class JabetFireAndForget<BB, I> extends JabetAbstractNode<BB, EmptyNodeMemory>
    implements TaskNode {

  private final TaskExecutor taskExecutor;
  private final Function<BB, I> input;
  private final SideEffect<I> work;

  public JabetFireAndForget(NodeId nodeId, TaskExecutor taskExecutor, Function<BB, I> input,
      SideEffect<I> work) {
    super(nodeId, NodeMemory.empty());
    this.taskExecutor = taskExecutor;
    this.input = input;
    this.work = work;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of();
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    I taskInput;
    try {
      taskInput = input.apply(blackboard);
    } catch (Exception e) {
      return fail(treeState, e);
    }
    taskExecutor.submit(
        new TaskRequest(treeState.runId(), treeState.tree(), getNodeId(), taskInput, true),
        this::execute);
    return TickResult.SUCCESS;
  }

  /** Runs the work function on an input produced by this node's input function (on any pod). */
  @Override
  @SuppressWarnings("unchecked")
  public Object execute(Object taskInput) {
    return Work.run(in -> {
      work.accept(in);
      return null;
    }, (I) taskInput);
  }

  /** Never waits for its task. */
  @Override
  public Optional<TaskId> pendingTask(TreeState treeState) {
    return Optional.empty();
  }

  @Override
  public void cancel(TreeState treeState) {
    // never running: the submitted task is not tracked
  }

  @Override
  public void reset(TreeState treeState) {
    // stateless: nothing to reset
  }
}
