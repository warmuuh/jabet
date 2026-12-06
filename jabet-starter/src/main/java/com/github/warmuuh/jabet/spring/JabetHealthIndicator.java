package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.runtime.RuntimeHealth;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;

/**
 * Health of the jabet runtime ({@code jabet} in the health endpoint): down when the runtime is
 * closed or its store can't be reached. Details: active and stuck runs, registered tree versions,
 * and with cluster metrics the orphaned runs and tasks (of trees no live instance has registered),
 * which never make it {@code DOWN}: restarting this instance wouldn't fix them.
 */
public class JabetHealthIndicator extends AbstractHealthIndicator {

  private final JabetRuntime runtime;

  public JabetHealthIndicator(JabetRuntime runtime) {
    super("jabet health check failed");
    this.runtime = runtime;
  }

  @Override
  protected void doHealthCheck(Health.Builder builder) {
    RuntimeHealth health = runtime.health();
    if (health.healthy()) {
      builder.up();
    } else {
      builder.down();
    }
    builder.withDetail("running", health.running())
        .withDetail("activeRuns", health.activeRuns())
        .withDetail("stuckRuns", health.stuckRuns())
        .withDetail("trees", health.trees().stream()
            .sorted(Comparator.comparing(TreeRef::name).thenComparing(TreeRef::version))
            .map(tree -> tree.name() + " v" + tree.version())
            .toList());
    if (!health.orphanedRuns().isEmpty()) {
      builder.withDetail("orphanedRuns", byTree(health.orphanedRuns()));
    }
    if (!health.orphanedTasks().isEmpty()) {
      builder.withDetail("orphanedTasks", byTree(health.orphanedTasks()));
    }
    if (health.storeError() != null) {
      builder.withDetail("storeError", health.storeError());
    }
  }

  /** {@code name@version:fingerprint} → count, sorted. */
  private static Map<String, Long> byTree(Map<TreeRef, Long> counts) {
    Map<String, Long> details = new LinkedHashMap<>();
    counts.entrySet().stream()
        .sorted(Map.Entry.comparingByKey(Comparator.comparing(TreeRef::name)
            .thenComparing(TreeRef::version).thenComparing(TreeRef::fingerprint)))
        .forEach(entry -> details.put(entry.getKey().name() + "@" + entry.getKey().version() + ":"
            + entry.getKey().fingerprint(), entry.getValue()));
    return details;
  }
}
