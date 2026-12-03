package com.github.warmuuh.jabet.core;

/**
 * The work of a fire-and-forget node, e.g. posting a message. Like {@link Work} it may throw
 * checked exceptions, runs outside the tick (possibly on another pod) and must not touch the
 * blackboard, but it returns nothing: nobody reads its result.
 */
@FunctionalInterface
public interface SideEffect<I> {

  void accept(I input) throws Exception;
}
