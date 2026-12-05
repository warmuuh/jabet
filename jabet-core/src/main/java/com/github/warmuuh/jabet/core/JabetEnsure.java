package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetEnsure.EnsureMemory;
import com.github.warmuuh.jabet.spi.TaskExecutor;
import com.github.warmuuh.jabet.spi.TaskId;
import com.github.warmuuh.jabet.spi.TaskRequest;
import com.github.warmuuh.jabet.spi.TaskStatus;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * Runs {@code body} and then {@code release}, on every path: after the body succeeded or failed,
 * and when the node is cancelled while the body runs (a reactive parent preempts it, a
 * {@code timeout} above it expires, the run is cancelled or failed by the runtime). With an
 * {@code acquire} child it is the acquire / use / release shape: {@code acquire} runs first, the
 * body and the release only if it succeeded.
 *
 * <p>{@code releaseInput} reads what the release needs (e.g. a sandbox id) from the blackboard,
 * once: right after {@code acquire} succeeded, or when the body starts if there is no
 * {@code acquire}. The value is kept in the node's memory, so the release still has it when the
 * node is cancelled, and after a crash or takeover; like every task input it must be
 * codec-friendly. {@code release} runs as a task (at least once, on any pod), so it must be
 * idempotent.
 *
 * <ul>
 *   <li><b>Body finished:</b> submits the release task, returns {@code RUNNING} until it is done,
 *       then the body's result. If the release fails after a successful body, the node fails and
 *       records the release's failure; after a failed body the body's failure stays the recorded
 *       one (the release's error only shows in the {@code jabet.task} metrics).</li>
 *   <li><b>Cancelled while the body runs:</b> cancels the body and submits the release
 *       fire-and-forget ({@link TaskRequest#skipNotify()}), since {@code cancel} can't wait. Nobody
 *       waits for it and its failure isn't recorded; it may be dropped like any fire-and-forget
 *       task (e.g. cancelled as orphan when another pod takes the run over).</li>
 *   <li><b>Cancelled while releasing:</b> the release task keeps running.</li>
 *   <li><b>Cancelled while acquiring, or {@code acquire} failed:</b> nothing to release.</li>
 * </ul>
 */
public final class JabetEnsure<BB, I> extends JabetAbstractNode<BB, EnsureMemory>
    implements TaskNode {

  public enum Phase { ACQUIRING, USING, RELEASING }

  /**
   * @param input the release input, read once the resource is acquired (null before)
   * @param bodyResult the body's result while releasing
   * @param releaseTask the release task while releasing
   */
  public record EnsureMemory(Phase phase, Object input, TickResult bodyResult, TaskId releaseTask)
      implements NodeMemory {}

  private final TaskExecutor taskExecutor;
  private final JabetNode<BB, ?> acquire;
  private final Function<BB, I> releaseInput;
  private final JabetNode<BB, ?> body;
  private final SideEffect<I> release;

  /**
   * @param acquire runs before the body; null for none
   */
  public JabetEnsure(NodeId nodeId, TaskExecutor taskExecutor, JabetNode<BB, ?> acquire,
      Function<BB, I> releaseInput, JabetNode<BB, ?> body, SideEffect<I> release) {
    super(nodeId, new EnsureMemory(acquire == null ? Phase.USING : Phase.ACQUIRING, null, null, null));
    this.taskExecutor = taskExecutor;
    this.acquire = acquire;
    this.releaseInput = releaseInput;
    this.body = body;
    this.release = release;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return acquire == null ? List.of(body) : List.of(acquire, body);
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    boolean started = hasMemory(treeState);
    EnsureMemory memory = getMemory(treeState);
    if (memory.phase() == Phase.RELEASING) {
      return awaitRelease(memory, treeState);
    }
    if (memory.phase() == Phase.ACQUIRING) {
      TickResult acquired = acquire.onTick(blackboard, treeState);
      if (acquired == TickResult.RUNNING) {
        setMemory(treeState, memory);
        return TickResult.RUNNING;
      }
      resetMemory(treeState);
      if (acquired == TickResult.FAILURE) {
        return TickResult.FAILURE; // nothing acquired, nothing to release
      }
      started = false;
    }
    if (!started) {
      try {
        memory = new EnsureMemory(Phase.USING, releaseInput.apply(blackboard), null, null);
      } catch (Exception e) {
        resetMemory(treeState);
        return fail(treeState, e);
      }
    }
    TickResult result = body.onTick(blackboard, treeState);
    if (result == TickResult.RUNNING) {
      setMemory(treeState, memory);
      return TickResult.RUNNING;
    }
    TaskId releaseTask = taskExecutor.submit(
        new TaskRequest(treeState.runId(), treeState.tree(), getNodeId(), memory.input()),
        this::execute);
    setMemory(treeState, new EnsureMemory(Phase.RELEASING, memory.input(), result, releaseTask));
    return TickResult.RUNNING;
  }

  private TickResult awaitRelease(EnsureMemory memory, TreeState treeState) {
    TaskStatus status = taskExecutor.poll(memory.releaseTask());
    if (status instanceof TaskStatus.Pending) {
      return TickResult.RUNNING;
    }
    resetMemory(treeState);
    if (status instanceof TaskStatus.Succeeded) {
      return memory.bodyResult();
    }
    if (memory.bodyResult() == TickResult.SUCCESS) {
      return failTask(treeState, status);
    }
    return TickResult.FAILURE; // the body's failure stays the recorded one
  }

  /** Runs the release on an input read by {@code releaseInput} (on any pod). */
  @Override
  @SuppressWarnings("unchecked")
  public Object execute(Object taskInput) {
    return Work.run(in -> {
      release.accept(in);
      return null;
    }, (I) taskInput);
  }

  /** The release task while releasing; the fire-and-forget release on cancel isn't waited for. */
  @Override
  public Optional<TaskId> pendingTask(TreeState treeState) {
    return Optional.ofNullable(getMemory(treeState).releaseTask());
  }

  @Override
  public void cancel(TreeState treeState) {
    if (!hasMemory(treeState)) {
      return; // not running
    }
    EnsureMemory memory = getMemory(treeState);
    resetMemory(treeState);
    switch (memory.phase()) {
      case ACQUIRING -> acquire.cancel(treeState);
      case USING -> {
        body.cancel(treeState);
        taskExecutor.submit(
            new TaskRequest(treeState.runId(), treeState.tree(), getNodeId(), memory.input(), true),
            this::execute);
      }
      case RELEASING -> {
        // a cleanup is not cancelled: leave the release task running
      }
    }
  }

  @Override
  public void reset(TreeState treeState) {
    if (acquire != null) {
      acquire.reset(treeState);
    }
    body.reset(treeState);
    resetMemory(treeState);
  }
}
