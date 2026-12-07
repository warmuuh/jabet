package com.github.warmuuh.jabet.core;

import com.github.warmuuh.jabet.exception.JabetException;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Function;
import java.util.function.ToIntFunction;

/**
 * A slot a {@code semaphore} node takes before it runs its body: at most {@code limit} holders per
 * semaphore {@code name} and key, e.g. {@code Permit.of("sandbox-per-team", StoryRun::getTeam, 3)}.
 * Key and limit are read from the blackboard once, when the node starts; the key is turned into a
 * string ({@code String.valueOf}). A limit function lets the limit come from configuration, so it
 * can change without a new tree version.
 */
public final class Permit<BB> {

  private final String name;
  private final Function<BB, ?> key;
  private final ToIntFunction<BB> limit;
  private final Duration acquireTimeout;

  private Permit(String name, Function<BB, ?> key, ToIntFunction<BB> limit, Duration acquireTimeout) {
    if (name == null || name.isBlank()) {
      throw new JabetException("a permit needs a name");
    }
    this.name = name;
    this.key = Objects.requireNonNull(key, "key");
    this.limit = Objects.requireNonNull(limit, "limit");
    this.acquireTimeout = acquireTimeout;
  }

  /** At most {@code limit} (at least 1) holders per key. */
  public static <BB> Permit<BB> of(String name, Function<BB, ?> key, int limit) {
    if (limit < 1) {
      throw new JabetException("permit " + name + " needs a limit of at least 1, got " + limit);
    }
    return new Permit<>(name, key, bb -> limit, null);
  }

  /** At most {@code limit.applyAsInt(bb)} holders per key, resolved when the node starts. */
  public static <BB> Permit<BB> of(String name, Function<BB, ?> key, ToIntFunction<BB> limit) {
    return new Permit<>(name, key, limit, null);
  }

  /** The node fails with a {@code PermitTimeoutException} if it waits longer for this slot. */
  public Permit<BB> acquireTimeout(Duration timeout) {
    if (timeout == null || timeout.isNegative() || timeout.isZero()) {
      throw new JabetException("permit " + name + " needs a positive acquire timeout, got " + timeout);
    }
    return new Permit<>(name, key, limit, timeout);
  }

  public String name() {
    return name;
  }

  /** The acquire timeout, or null for none. */
  public Duration acquireTimeout() {
    return acquireTimeout;
  }

  String keyOf(BB blackboard) {
    Object value = key.apply(blackboard);
    return value == null ? null : String.valueOf(value);
  }

  int limitOf(BB blackboard) {
    return limit.applyAsInt(blackboard);
  }
}
