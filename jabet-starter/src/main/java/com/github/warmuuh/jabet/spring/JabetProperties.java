package com.github.warmuuh.jabet.spring;

import java.time.Duration;
import java.util.UUID;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Settings of the auto-configured jabet runtime ({@code jabet.*}).
 *
 * @param owner identifies this instance as lease owner and task worker, e.g. the pod name; must be
 *     unique among all instances sharing a store (default: {@code $HOSTNAME} with a random suffix)
 * @param idleInterval longest time a running tree sleeps without any event
 * @param leaseDuration how long a run's lease lasts without renewal (only with persistence)
 * @param recoverAutomatically whether to take over runs of other instances whose lease expired or
 *     was released (only with persistence)
 * @param retention shorthand for {@code runRetention} and {@code taskRetention}, used for those that
 *     aren't set
 * @param runRetention delete finished runs with all their tasks once they are older than this (the
 *     history window); kept forever if not set. Without persistence: how long
 *     {@code awaitResult(runId)} still finds a finished run in memory
 * @param taskRetention delete finished tasks once they are older than this, also of active runs;
 *     only deleted with their run if not set. Keep it well above the longest time an instance may be
 *     down (only with persistence)
 * @param eventExpiry drop events that waited longer than this in a run's inbox; kept until the run
 *     ends if not set
 * @param notificationRecheck how often an idle run rechecks the store for events whose notification
 *     got lost (only with persistence)
 * @param unloadAfter unload runs that only waited this long (e.g. for a human), loading them again
 *     when something happens to them (only with persistence); 3 lease durations if not set, {@code 0}
 *     keeps runs loaded
 * @param podTimeout how long after its last heartbeat an instance still counts as live; runs and
 *     tasks of trees that no live instance has registered are reported as orphaned (only with
 *     persistence); 3 lease durations if not set
 * @param postgres settings of the Postgres backend
 * @param metrics settings of the metrics
 */
@ConfigurationProperties("jabet")
public record JabetProperties(
    String owner,
    @DefaultValue("1s") Duration idleInterval,
    @DefaultValue("30s") Duration leaseDuration,
    @DefaultValue("true") boolean recoverAutomatically,
    Duration retention,
    Duration runRetention,
    Duration taskRetention,
    Duration eventExpiry,
    @DefaultValue("30s") Duration notificationRecheck,
    Duration unloadAfter,
    Duration podTimeout,
    @DefaultValue Postgres postgres,
    @DefaultValue Metrics metrics) {

  public JabetProperties {
    if (owner == null || owner.isBlank()) {
      owner = defaultOwner();
    }
    if (runRetention == null) {
      runRetention = retention;
    }
    if (taskRetention == null) {
      taskRetention = retention;
    }
  }

  /**
   * @param enabled use Postgres as run store and task executor when {@code jabet-postgres} is on
   *     the classpath and there is a {@code DataSource}
   * @param initializeSchema create the jabet tables at startup if they are missing; turn off when
   *     the schema is managed by Flyway or Liquibase
   * @param concurrency number of tasks this instance runs at the same time
   * @param claimDuration how long a task claim lasts without heartbeat before another worker may
   *     take the task over
   * @param pollInterval fallback polling interval of the workers, in case a notification is lost
   * @param maxAttempts how often a task is claimed at most; a task whose claim expired that often
   *     (its worker's pod died every time) fails instead of moving from pod to pod forever
   */
  public record Postgres(
      @DefaultValue("true") boolean enabled,
      @DefaultValue("true") boolean initializeSchema,
      @DefaultValue("4") int concurrency,
      @DefaultValue("30s") Duration claimDuration,
      @DefaultValue("1s") Duration pollInterval,
      @DefaultValue("5") int maxAttempts) {
  }

  /** @param cluster gauges of all instances, queried from the store */
  public record Metrics(@DefaultValue Cluster cluster) {
  }

  /**
   * @param enabled report the cluster gauges (active, unowned and orphaned runs, open and orphaned
   *     tasks of all instances); enable it on one instance or deployment, as every instance reports the same values
   * @param interval how often the store is queried; the gauges report the cached values
   */
  public record Cluster(
      @DefaultValue("false") boolean enabled,
      @DefaultValue("30s") Duration interval) {
  }

  private static String defaultOwner() {
    String suffix = UUID.randomUUID().toString().substring(0, 8);
    String hostname = System.getenv("HOSTNAME");
    return hostname == null || hostname.isBlank() ? "jabet-" + suffix : hostname + "-" + suffix;
  }
}
