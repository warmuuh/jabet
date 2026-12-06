package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.core.JabetOnFailure.OnFailureMemory;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;

/**
 * Runs {@code body}; if it fails, runs {@code handler} with the body's {@link Failure} as a
 * read-only {@link Local}, e.g. to tell a human why the investigation failed, roll back side
 * effects, or try another strategy depending on the error. The handler's result is the node's
 * result (like a selector's fallback): {@code SUCCESS} means it recovered, which also clears the
 * run's recorded failure; wrap the handler in {@code forceFailure} to only react and still fail.
 *
 * <p>The failure is kept in the node's memory while the handler runs (persisted with the run), so
 * a resumed handler reads the same failure. The local is null if the body failed without an error
 * (a plain {@code FAILURE}).
 */
public final class JabetOnFailure<BB> extends JabetAbstractNode<BB, OnFailureMemory>
    implements LocalScope {

  /**
   * @param handling whether the handler is running (otherwise the body is)
   * @param failuresBefore {@link TreeState#failureCount()} when the body started
   * @param failure the body's failure while the handler runs; null otherwise or if the body
   *     failed without an error
   */
  public record OnFailureMemory(boolean handling, long failuresBefore, Failure failure)
      implements NodeMemory {}

  private final JabetNode<BB, ?> body;
  private final Local<Failure> local;
  private final JabetNode<BB, ?> handler;

  public JabetOnFailure(NodeId nodeId, JabetNode<BB, ?> body, Local<Failure> local,
      JabetNode<BB, ?> handler) {
    super(nodeId, new OnFailureMemory(false, 0, null));
    this.body = body;
    this.local = local;
    this.handler = handler;
  }

  /** The local exposing the body's failure to the handler. */
  public Local<Failure> local() {
    return local;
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
        setMemory(treeState, new OnFailureMemory(false, failuresBefore, null));
        return TickResult.RUNNING;
      }
      if (result == TickResult.SUCCESS) {
        resetMemory(treeState);
        return TickResult.SUCCESS;
      }
      // the handler reads the failure from memory
      setMemory(treeState, new OnFailureMemory(true, 0,
          treeState.failureSince(failuresBefore).orElse(null)));
    }
    TickResult result = local.within(treeState, this, () -> handler.onTick(blackboard, treeState));
    if (result == TickResult.RUNNING) {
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

  @Override
  public Object read(TreeState treeState) {
    return getMemory(treeState).failure();
  }

  @Override
  public void write(TreeState treeState, Object value) {
    throw new JabetException("local '" + local.name() + "' of onFailure " + getNodeId()
        + " is read-only");
  }
}
