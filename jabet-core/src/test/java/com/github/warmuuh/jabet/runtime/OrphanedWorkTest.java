package com.github.warmuuh.jabet.runtime;

import static com.github.warmuuh.jabet.metrics.JabetMetrics.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.spi.LivePod;
import com.github.warmuuh.jabet.spi.RunStatus;
import com.github.warmuuh.jabet.spi.StoredRun;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import com.github.warmuuh.jabet.support.MutableClock;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Runs of trees that no live pod has registered (pod registry in the store, #38). */
class OrphanedWorkTest {

  private static final String TREE = "investigation";
  private static final Duration LEASE = Duration.ofSeconds(30);

  private final MutableClock storeClock = new MutableClock();
  private final InMemoryRunStore store = new InMemoryRunStore(storeClock);
  private final JabetCodec codec = new JavaSerializationCodec();
  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<JabetRuntime> runtimes = new ArrayList<>();

  private final JabetNode<Investigation, ?> v1 = Jabet.tree(services, root -> root
      .asyncAction(Investigation::getIncidentId, id -> "hypothesis for " + id,
          (bb, hypothesis) -> bb.getLog().add(hypothesis)));
  private final JabetNode<Investigation, ?> v2 = Jabet.tree(services, root -> root
      .sequence(seq -> seq
          .action(bb -> bb.getLog().add("v2"))
          .asyncAction(Investigation::getIncidentId, id -> "hypothesis for " + id,
              (bb, hypothesis) -> bb.getLog().add(hypothesis))));
  private final TreeRef v1Ref = new TreeRef(TREE, 1, JabetTrees.fingerprint(v1));
  private final TreeRef v2Ref = new TreeRef(TREE, 2, JabetTrees.fingerprint(v2));

  @AfterEach
  void close() {
    runtimes.forEach(JabetRuntime::close);
  }

  @Test
  void podsSendHeartbeatsWithTheirTrees() {
    // given
    JabetRuntime podA = pod("pod-a", services, 1, v1);
    pod("pod-b", services, 2, v2);

    // when
    List<LivePod> live = podA.livePods();

    // then
    assertThat(live).extracting(LivePod::owner).containsExactlyInAnyOrder("pod-a", "pod-b");
    assertThat(live).filteredOn(pod -> pod.owner().equals("pod-a"))
        .singleElement().extracting(LivePod::trees).isEqualTo(Set.of(v1Ref));
  }

  @Test
  void runBecomesOrphanedWhenTheLastPodWithItsTreeCloses() {
    // given: pod A has v1 and a v1 run, pod B only v2
    JabetRuntime podA = pod("pod-a", services, 1, v1);
    JabetRuntime podB = pod("pod-b", services.withMeterRegistry(registry), 2, v2);
    RunId runId = podA.start(TREE, new Investigation("INC-1")).id();
    podB.refreshClusterMetrics();
    assertThat(podB.health().orphanedRuns()).isEmpty();

    // when
    podA.close();
    podB.refreshClusterMetrics();

    // then
    assertThat(store.load(runId).orElseThrow().status()).isEqualTo(RunStatus.ACTIVE);
    assertThat(podB.livePods()).extracting(LivePod::owner).containsExactly("pod-b");
    assertThat(orphanedRuns(v1Ref)).isEqualTo(1);
    assertThat(orphanedRuns(v2Ref)).isZero();
    assertThat(podB.health().orphanedRuns()).isEqualTo(Map.of(v1Ref, 1L));
    assertThat(podB.health().healthy()).isTrue();
  }

  @Test
  void runOfAChangedFingerprintIsOrphaned() {
    // given: a run of version 1 with a different tree, e.g. after a forgotten version bump
    TreeRef changed = new TreeRef(TREE, 1, "0000000000000000");
    storeRun(changed);
    JabetRuntime pod = pod("pod-a", services.withMeterRegistry(registry), 1, v1);

    // when
    pod.refreshClusterMetrics();

    // then
    assertThat(orphanedRuns(changed)).isEqualTo(1);
    assertThat(pod.health().orphanedRuns()).isEqualTo(Map.of(changed, 1L));
  }

  @Test
  void podCountsAsGoneAfterThePodTimeout() {
    // given: pod A has v1, but its heartbeats stop arriving (simulated by moving the store's clock)
    JabetRuntime podA = pod("pod-a", services, 1, v1);
    JabetRuntime podB = pod("pod-b", services.withMeterRegistry(registry), 2, v2);
    storeRun(v1Ref);
    podB.refreshClusterMetrics();
    assertThat(podB.health().orphanedRuns()).isEmpty();

    // when
    storeClock.advance(LEASE.multipliedBy(3));
    podB.refreshClusterMetrics();

    // then
    assertThat(podB.health().orphanedRuns()).isEqualTo(Map.of(v1Ref, 1L));

    // and when pod A's next heartbeat arrives, it is live again
    podA.heartbeat();
    podB.refreshClusterMetrics();
    assertThat(podB.health().orphanedRuns()).isEmpty();
    assertThat(orphanedRuns(v1Ref)).isZero();
  }

  @Test
  void closedPodRemovesItsEntry() {
    // given
    JabetRuntime podA = pod("pod-a", services, 1, v1);
    JabetRuntime podB = pod("pod-b", services, 2, v2);

    // when
    podA.close();

    // then
    assertThat(podB.livePods()).extracting(LivePod::owner).containsExactly("pod-b");
  }

  @Test
  void noOrphansWithoutPersistence() {
    // given
    JabetRuntime runtime = new JabetRuntime(services.withMeterRegistry(registry), Duration.ofMinutes(1))
        .register(TREE, v1, Investigation.class);
    runtimes.add(runtime);
    runtime.start(TREE, new Investigation("INC-1"));

    // when
    runtime.refreshClusterMetrics();

    // then
    assertThat(runtime.livePods()).isEmpty();
    assertThat(runtime.health().orphanedRuns()).isEmpty();
    assertThat(registry.find(CLUSTER_RUNS_ORPHANED).gauges()).isEmpty();
  }

  private double orphanedRuns(TreeRef tree) {
    Gauge gauge = registry.find(CLUSTER_RUNS_ORPHANED)
        .tags(Tags.of(TAG_FINGERPRINT, tree.fingerprint()).and(treeTags(tree))).gauge();
    return gauge == null ? 0 : gauge.value();
  }

  private void storeRun(TreeRef tree) {
    RunId runId = RunId.random();
    store.create(new StoredRun(runId, tree, codec.encodeState(new TreeState(runId, tree)),
        codec.encodeBlackboard(new Investigation("INC-0")), 0, RunStatus.ACTIVE), "dead-pod", Duration.ZERO);
  }

  private JabetRuntime pod(String name, JabetServices podServices, int version,
      JabetNode<Investigation, ?> tree) {
    JabetRuntime runtime = JabetRuntime.builder(podServices)
        .persistence(store, codec)
        .owner(name)
        .idleInterval(Duration.ofMinutes(1))
        .leaseDuration(LEASE)
        .recoverAutomatically(false)
        .build()
        .register(TREE, version, tree, Investigation.class);
    runtimes.add(runtime);
    return runtime;
  }
}
