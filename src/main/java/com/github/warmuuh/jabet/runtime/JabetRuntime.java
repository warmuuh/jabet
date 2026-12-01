package com.github.warmuuh.jabet.runtime;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.TaskCompletionListener;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Event-driven tick loop. Every run ticks on its own virtual thread and sleeps until something can
 * change the outcome:
 * <ul>
 *   <li>a task of the run finished ({@link com.github.warmuuh.jabet.spi.TaskExecutor} listener),</li>
 *   <li>a node's requested wake-up time is reached (e.g. a timeout deadline),</li>
 *   <li>{@link JabetRun#update} or {@link JabetRun#wakeUp} was called, or</li>
 *   <li>the idle interval passed, for leaves that poll by returning RUNNING.</li>
 * </ul>
 * Trees must be built with the same {@link JabetServices} as the runtime, so that the runtime
 * listens to the executor the tree's async nodes use.
 */
public final class JabetRuntime implements AutoCloseable {

  private static final Duration DEFAULT_IDLE_INTERVAL = Duration.ofSeconds(1);

  private final JabetServices services;
  private final Duration idleInterval;
  private final ConcurrentMap<RunId, Run<?>> runs = new ConcurrentHashMap<>();
  private final TaskCompletionListener completionListener = (runId, taskId) -> {
    Run<?> run = runs.get(runId);
    if (run != null) {
      run.wakeUp();
    }
  };

  public JabetRuntime(JabetServices services) {
    this(services, DEFAULT_IDLE_INTERVAL);
  }

  /** @param idleInterval longest time a running tree sleeps without any event */
  public JabetRuntime(JabetServices services, Duration idleInterval) {
    this.services = services;
    this.idleInterval = idleInterval;
    services.taskExecutor().addCompletionListener(completionListener);
  }

  /** Starts a new run of {@code tree} on {@code blackboard}. */
  public <BB> JabetRun<BB> start(JabetNode<BB, ?> tree, BB blackboard) {
    return start(tree, blackboard, new TreeState());
  }

  /** Starts (or resumes) a run with the given state, e.g. one restored from storage. */
  public <BB> JabetRun<BB> start(JabetNode<BB, ?> tree, BB blackboard, TreeState treeState) {
    Run<BB> run = new Run<>(tree, blackboard, treeState);
    if (runs.putIfAbsent(run.id(), run) != null) {
      throw new JabetException("run " + run.id() + " is already running");
    }
    run.result().whenComplete((result, error) -> runs.remove(run.id()));
    Thread.ofVirtual().name("jabet-run-" + run.id()).start(run::loop);
    return run;
  }

  /** Looks up an active run, e.g. to deliver a webhook event to it. */
  @SuppressWarnings("unchecked")
  public <BB> Optional<JabetRun<BB>> find(RunId runId) {
    return Optional.ofNullable((JabetRun<BB>) runs.get(runId));
  }

  /** Cancels all active runs and stops listening to the task executor. */
  @Override
  public void close() {
    runs.values().forEach(Run::cancel);
    services.taskExecutor().removeCompletionListener(completionListener);
  }

  private final class Run<BB> implements JabetRun<BB> {

    /** Mailbox entry; {@code change == null} is a plain wake-up. */
    private record Event<BB>(Consumer<BB> change, CompletableFuture<Void> applied) {}

    private final JabetNode<BB, ?> tree;
    private final BB blackboard;
    private final TreeState treeState;
    private final CompletableFuture<TickResult> result = new CompletableFuture<>();
    private final BlockingQueue<Event<BB>> mailbox = new LinkedBlockingQueue<>();
    private volatile boolean cancelRequested;

    private Run(JabetNode<BB, ?> tree, BB blackboard, TreeState treeState) {
      this.tree = tree;
      this.blackboard = blackboard;
      this.treeState = treeState;
    }

    @Override
    public RunId id() {
      return treeState.runId();
    }

    @Override
    public CompletableFuture<TickResult> result() {
      return result;
    }

    @Override
    public CompletableFuture<Void> update(Consumer<BB> change) {
      CompletableFuture<Void> applied = new CompletableFuture<>();
      mailbox.add(new Event<>(change, applied));
      if (result.isDone()) {
        rejectPendingUpdates(); // the loop may have drained the mailbox before we added
      }
      return applied;
    }

    @Override
    public void wakeUp() {
      mailbox.add(new Event<>(null, null));
    }

    @Override
    public void cancel() {
      cancelRequested = true;
      wakeUp();
    }

    private void loop() {
      try {
        while (!cancelRequested) {
          TickResult tickResult = tree.onTick(blackboard, treeState);
          if (tickResult != TickResult.RUNNING) {
            result.complete(tickResult);
            return;
          }
          awaitNextTick(treeState.takeWakeUpRequest());
        }
        tree.cancel(treeState);
        result.cancel(false);
      } catch (InterruptedException e) {
        tree.cancel(treeState);
        result.cancel(false);
        Thread.currentThread().interrupt();
      } catch (RuntimeException e) {
        tree.cancel(treeState);
        result.completeExceptionally(e);
      } finally {
        rejectPendingUpdates();
      }
    }

    /** Sleeps until an event arrives or the wake-up time is reached, then applies all events. */
    private void awaitNextTick(Instant requestedWakeUp) throws InterruptedException {
      Duration wait = idleInterval;
      if (requestedWakeUp != null) {
        Duration untilRequested = Duration.between(services.clock().instant(), requestedWakeUp);
        if (untilRequested.compareTo(wait) < 0) {
          wait = untilRequested.isNegative() ? Duration.ZERO : untilRequested;
        }
      }
      Event<BB> event = mailbox.poll(wait.toNanos(), TimeUnit.NANOSECONDS);
      while (event != null) {
        apply(event);
        event = mailbox.poll();
      }
    }

    private void apply(Event<BB> event) {
      if (event.change() == null) {
        return;
      }
      try {
        event.change().accept(blackboard);
        event.applied().complete(null);
      } catch (RuntimeException e) {
        event.applied().completeExceptionally(e);
      }
    }

    private void rejectPendingUpdates() {
      Event<BB> event;
      while ((event = mailbox.poll()) != null) {
        if (event.change() != null) {
          event.applied().completeExceptionally(
              new JabetException("run " + id() + " has already finished"));
        }
      }
    }
  }
}
