package com.github.warmuuh.jabet.core;

/**
 * The slow part of an async node (an LLM or tool call). Unlike {@link java.util.function.Function}
 * it may throw checked exceptions, e.g. {@code IOException} of an HTTP client; any exception fails
 * the node. It runs outside the tick, possibly on another pod, and must not touch the blackboard.
 * When the node is cancelled, the thread is interrupted.
 */
@FunctionalInterface
public interface Work<I, R> {

  R apply(I input) throws Exception;

  /**
   * Runs {@code work}, rethrowing checked exceptions as {@link WorkFailedException} (restoring the
   * interrupt flag for {@link InterruptedException}).
   */
  static <I, R> R run(Work<I, R> work, I input) {
    try {
      return work.apply(input);
    } catch (RuntimeException e) {
      throw e;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new WorkFailedException(e);
    } catch (Exception e) {
      throw new WorkFailedException(e);
    }
  }
}
