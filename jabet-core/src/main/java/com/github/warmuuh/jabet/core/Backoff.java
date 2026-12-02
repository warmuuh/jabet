package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Duration;
import java.util.concurrent.ThreadLocalRandom;

/**
 * How long {@code retry} waits before the next attempt: {@code initial * multiplier^(retry - 1)},
 * capped at {@code max}, then varied by up to {@code ±jitter} (a fraction, e.g. 0.2 for ±20%) so
 * that many runs hitting the same rate limit don't retry in lockstep.
 */
public record Backoff(Duration initial, double multiplier, Duration max, double jitter) {

  private static final Backoff NONE = new Backoff(Duration.ZERO, 1, Duration.ZERO, 0);

  public Backoff {
    if (initial.isNegative() || max.isNegative() || max.compareTo(initial) < 0) {
      throw new JabetException("backoff needs 0 <= initial <= max, got " + initial + " and " + max);
    }
    if (multiplier < 1) {
      throw new JabetException("backoff multiplier must be at least 1, got " + multiplier);
    }
    if (jitter < 0 || jitter > 1) {
      throw new JabetException("backoff jitter must be between 0 and 1, got " + jitter);
    }
  }

  /** Retries right away (the default). */
  public static Backoff none() {
    return NONE;
  }

  /** Waits {@code delay} before every retry. */
  public static Backoff fixed(Duration delay) {
    return new Backoff(delay, 1, delay, 0);
  }

  /** Waits {@code initial} before the first retry, then twice as long each time, at most {@code max}. */
  public static Backoff exponential(Duration initial, Duration max) {
    return new Backoff(initial, 2, max, 0);
  }

  /** The same backoff, varied by up to {@code ±jitter} (a fraction between 0 and 1). */
  public Backoff withJitter(double jitter) {
    return new Backoff(initial, multiplier, max, jitter);
  }

  /** The wait before retry number {@code retry} (1 for the first retry, i.e. the second attempt). */
  public Duration delay(int retry) {
    double millis = Math.min(max.toMillis(), initial.toMillis() * Math.pow(multiplier, retry - 1));
    if (jitter > 0) {
      millis *= 1 + jitter * ThreadLocalRandom.current().nextDouble(-1, 1);
    }
    return Duration.ofMillis(Math.round(millis));
  }
}
