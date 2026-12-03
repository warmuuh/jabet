package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.runtime.RuntimeHealth;
import java.util.Comparator;
import org.springframework.boot.health.contributor.AbstractHealthIndicator;
import org.springframework.boot.health.contributor.Health;

/**
 * Health of the jabet runtime ({@code jabet} in the health endpoint): down when the runtime is
 * closed or its store can't be reached. Details: active and stuck runs, registered tree versions.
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
    if (health.storeError() != null) {
      builder.withDetail("storeError", health.storeError());
    }
  }
}
