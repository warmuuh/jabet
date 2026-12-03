package com.github.warmuuh.jabet.examples.incident.multipod;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.examples.incident.IncidentInvestigationAgent;
import com.github.warmuuh.jabet.examples.incident.Investigation;
import com.github.warmuuh.jabet.examples.incident.demo.DemoTools;
import com.github.warmuuh.jabet.examples.incident.demo.LoggingHumanChannel;
import com.github.warmuuh.jabet.examples.incident.demo.ScriptedIncidentLlm;
import com.github.warmuuh.jabet.postgres.PostgresRunStore;
import com.github.warmuuh.jabet.postgres.PostgresTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.JabetCodec;
import java.time.Duration;
import java.util.Optional;
import java.util.function.Consumer;
import javax.sql.DataSource;

/**
 * What every pod of the incident service sets up at startup: a Postgres task executor (its workers
 * run tasks of any run), a runtime that persists runs to the shared store, and the incident tree,
 * built with this pod's own tool and LLM clients. All pods register the tree under the same name.
 *
 * <p>The lease is short so that a released run is taken over within seconds (the runtime looks for
 * runs to take over every half lease duration).
 */
public final class IncidentPod implements AutoCloseable {

  static final Duration LEASE_DURATION = Duration.ofSeconds(4);

  private final String name;
  private final DemoTools tools;
  private final PostgresRunStore store;
  private final PostgresTaskExecutor executor;
  private final JabetRuntime runtime;

  /** @param log receives what this pod's tools and LLM do, prefixed with the pod name */
  public IncidentPod(String name, DataSource dataSource, JabetCodec codec, HumanChannel humans,
      Consumer<String> log) {
    this.name = name;
    Consumer<String> podLog = line -> log.accept("[" + name + "] " + line);
    this.tools = new DemoTools(false, podLog);
    this.store = new PostgresRunStore(dataSource);
    this.executor = PostgresTaskExecutor.builder(dataSource, codec)
        .workerName(name)
        .pollInterval(Duration.ofMillis(200))
        .build();
    JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
    this.runtime = JabetRuntime.builder(services)
        .persistence(store, codec)
        .owner(name)
        .leaseDuration(LEASE_DURATION)
        .build()
        .register(IncidentInvestigationAgent.TREE_NAME, IncidentInvestigationAgent.tree(services,
            new ScriptedIncidentLlm(podLog), tools.tools(),
            new LoggingHumanChannel(humans, podLog)), Investigation.class);
  }

  public String name() {
    return name;
  }

  public JabetRuntime runtime() {
    return runtime;
  }

  /** The pod's connection to the shared run store, e.g. to read a run's saved blackboard. */
  public PostgresRunStore store() {
    return store;
  }

  /** This pod's fake tools, e.g. to see what it posted. */
  public DemoTools tools() {
    return tools;
  }

  /** Waits until this pod owns the run, e.g. after taking it over from another pod. */
  public JabetRun<Investigation> awaitRun(RunId runId, Duration timeout) throws InterruptedException {
    long deadline = System.nanoTime() + timeout.toNanos();
    Optional<JabetRun<Investigation>> run;
    while ((run = runtime.find(runId)).isEmpty()) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException(name + " did not take over run " + runId + " within " + timeout);
      }
      Thread.sleep(50);
    }
    return run.get();
  }

  /** Graceful shutdown: saves the pod's runs and releases their leases, so other pods continue them. */
  @Override
  public void close() {
    runtime.close();
    executor.close();
    store.close();
  }
}
