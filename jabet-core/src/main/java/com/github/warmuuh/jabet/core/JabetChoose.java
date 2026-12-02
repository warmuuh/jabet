package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetChoose.ChooseMemory;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.List;
import java.util.Optional;
import java.util.function.BiFunction;
import java.util.function.Function;

/**
 * Composite that first decides, as a task, which single child to run (e.g. an LLM picking the most
 * promising investigation), then runs only that child and returns its result. The decision gets a
 * {@link Choice} with the children's labels and returns a value; {@code apply} turns it into the
 * child index on the ticking thread (and may record more of the decision on the blackboard). An
 * index out of range fails the node. A new decision is made every time the node starts again.
 */
public final class JabetChoose<BB> extends JabetAbstractNode<BB, ChooseMemory> implements TaskNode {

  /** While deciding, {@code task} is set; once decided, {@code chosen} is the child index. */
  public record ChooseMemory(TaskId task, Integer chosen) implements NodeMemory {}

  private final TaskExecutor taskExecutor;
  private final Function<BB, String> situation;
  private final Work<Choice, ?> decide;
  private final BiFunction<BB, Object, Integer> apply;
  private final List<JabetNode<BB, ?>> nodes;
  private final List<String> options;

  @SuppressWarnings("unchecked")
  public <R> JabetChoose(NodeId nodeId, TaskExecutor taskExecutor, Function<BB, String> situation,
      Work<Choice, R> decide, BiFunction<BB, ? super R, Integer> apply, List<JabetNode<BB, ?>> nodes) {
    super(nodeId, new ChooseMemory(null, null));
    this.taskExecutor = taskExecutor;
    this.situation = situation;
    this.decide = decide;
    this.apply = (blackboard, value) -> apply.apply(blackboard, (R) value);
    this.nodes = List.copyOf(nodes);
    this.options = this.nodes.stream().map(JabetChoose::describe).toList();
  }

  private static String describe(JabetNode<?, ?> node) {
    String label = node.getMetadata().label();
    return label != null ? label : node.getNodeId().id();
  }

  /** The options the decision chooses from, in child order. */
  public List<String> options() {
    return options;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return nodes;
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    ChooseMemory memory = getMemory(treeState);
    Integer chosen = memory.chosen();
    if (chosen == null) {
      if (memory.task() == null) {
        return startDecision(blackboard, treeState);
      }
      TaskStatus status = taskExecutor.poll(memory.task());
      if (status instanceof TaskStatus.Pending) {
        return TickResult.RUNNING;
      }
      if (!(status instanceof TaskStatus.Succeeded(Object value))) {
        resetMemory(treeState);
        return failTask(treeState, status);
      }
      Integer index;
      try {
        index = apply.apply(blackboard, value);
      } catch (Exception e) {
        resetMemory(treeState);
        return fail(treeState, e);
      }
      if (index == null || index < 0 || index >= nodes.size()) {
        resetMemory(treeState);
        return fail(treeState, new Failure(getNodeId(), FailureKind.ERROR, null,
            "decision " + index + " is not one of the " + nodes.size() + " options"));
      }
      chosen = index;
      setMemory(treeState, new ChooseMemory(null, chosen));
    }
    TickResult result = nodes.get(chosen).onTick(blackboard, treeState);
    if (result != TickResult.RUNNING) {
      resetMemory(treeState);
    }
    return result;
  }

  private TickResult startDecision(BB blackboard, TreeState treeState) {
    String text;
    try {
      text = situation.apply(blackboard);
    } catch (Exception e) {
      return fail(treeState, e);
    }
    Choice choice = new Choice(text, options);
    TaskId task = taskExecutor.submit(
        new TaskRequest(treeState.runId(), treeState.treeName(), getNodeId(), choice), this::execute);
    setMemory(treeState, new ChooseMemory(task, null));
    return TickResult.RUNNING;
  }

  @Override
  public Object execute(Object taskInput) {
    return Work.run(decide, (Choice) taskInput);
  }

  @Override
  public Optional<TaskId> pendingTask(TreeState treeState) {
    return Optional.ofNullable(getMemory(treeState).task());
  }

  @Override
  public void cancel(TreeState treeState) {
    ChooseMemory memory = getMemory(treeState);
    if (memory.task() != null) {
      taskExecutor.cancel(memory.task());
    }
    if (memory.chosen() != null) {
      nodes.get(memory.chosen()).cancel(treeState);
    }
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    nodes.forEach(node -> node.reset(treeState));
    resetMemory(treeState);
  }
}
