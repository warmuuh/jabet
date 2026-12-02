package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetOnFailure.OnFailureMemory;
import java.util.List;
import java.util.function.BiConsumer;

/**
 * Runs {@code body}; if it fails, writes the body's {@link Failure} to the blackboard with
 * {@code bind} and runs {@code handler}, e.g. to tell a human why the investigation failed, roll
 * back side effects, or try another strategy depending on the error. The handler's result is the
 * node's result (like a selector's fallback): {@code SUCCESS} means it recovered, which also
 * clears the run's recorded failure; wrap the handler in {@code forceFailure} to only react and
 * still fail.
 *
 * <p>{@code bind} gets null if the body failed without an error (a plain {@code FAILURE}).
 */
public final class JabetOnFailure<BB> extends JabetAbstractNode<BB, OnFailureMemory> {

  /**
   * @param handling whether the handler is running (otherwise the body is)
   * @param failuresBefore {@link TreeState#failureCount()} when the body started
   */
  public record OnFailureMemory(boolean handling, long failuresBefore) implements NodeMemory {}

  private final JabetNode<BB, ?> body;
  private final BiConsumer<BB, ? super Failure> bind;
  private final JabetNode<BB, ?> handler;

  public JabetOnFailure(NodeId nodeId, JabetNode<BB, ?> body, BiConsumer<BB, ? super Failure> bind,
      JabetNode<BB, ?> handler) {
    super(nodeId, new OnFailureMemory(false, 0));
    this.body = body;
    this.bind = bind;
    this.handler = handler;
  }

  @Override
  public List<JabetNode<BB, ?>> getChildren() {
    return List.of(body, handler);
  }

  @Override
  public TickResult onTick(BB blackboard, TreeState treeState) {
    OnFailureMemory memory = getMemory(treeState);
    if (!memory.handling()) {
      long failuresBefore = hasMemory(treeState) ? memory.failuresBefore() : treeState.failureCount();
      TickResult result = body.onTick(blackboard, treeState);
      if (result == TickResult.RUNNING) {
        setMemory(treeState, new OnFailureMemory(false, failuresBefore));
        return TickResult.RUNNING;
      }
      if (result == TickResult.SUCCESS) {
        resetMemory(treeState);
        return TickResult.SUCCESS;
      }
      try {
        bind.accept(blackboard, treeState.failureSince(failuresBefore).orElse(null));
      } catch (Exception e) {
        resetMemory(treeState);
        return fail(treeState, e);
      }
    }
    TickResult result = handler.onTick(blackboard, treeState);
    if (result == TickResult.RUNNING) {
      setMemory(treeState, new OnFailureMemory(true, 0));
      return TickResult.RUNNING;
    }
    resetMemory(treeState);
    if (result == TickResult.SUCCESS) {
      treeState.clearFailure(); // recovered
    }
    return result;
  }

  @Override
  public void cancel(TreeState treeState) {
    if (!hasMemory(treeState)) {
      return; // not running
    }
    (getMemory(treeState).handling() ? handler : body).cancel(treeState);
    resetMemory(treeState);
  }

  @Override
  public void reset(TreeState treeState) {
    body.reset(treeState);
    handler.reset(treeState);
    resetMemory(treeState);
  }
}
