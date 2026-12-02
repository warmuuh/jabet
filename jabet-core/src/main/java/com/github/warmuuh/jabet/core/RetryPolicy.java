package com.github.warmuuh.jabet.core;

import java.util.Optional;
import java.util.function.Predicate;

/**
 * How {@code retry} retries its child, e.g.
 * {@code RetryPolicy.attempts(5).withBackoff(Backoff.exponential(ofSeconds(1), ofSeconds(30))).retryOn(Failure::isTransient)}.
 *
 * @param maxAttempts how often the child runs at most, including the first attempt
 * @param backoff the wait between attempts
 * @param retryOn which errors to retry (see {@link #shouldRetry}); others fail the retry at once
 */
public record RetryPolicy(int maxAttempts, Backoff backoff, Predicate<? super Failure> retryOn) {

  /** Retries any failure right away, up to {@code maxAttempts} attempts in total. */
  public static RetryPolicy attempts(int maxAttempts) {
    return new RetryPolicy(maxAttempts, Backoff.none(), failure -> true);
  }

  public RetryPolicy withBackoff(Backoff backoff) {
    return new RetryPolicy(maxAttempts, backoff, retryOn);
  }

  /**
   * Only retries errors that match, e.g. {@code Failure::isTransient}. A plain {@code FAILURE} of
   * the child (without an error, e.g. a judge saying "no") is always retried.
   */
  public RetryPolicy retryOn(Predicate<? super Failure> retryOn) {
    return new RetryPolicy(maxAttempts, backoff, retryOn);
  }

  /** Whether a failed attempt is retried: {@code failure} is the attempt's error, if it had one. */
  public boolean shouldRetry(Optional<Failure> failure) {
    return failure.map(retryOn::test).orElse(true);
  }
}
