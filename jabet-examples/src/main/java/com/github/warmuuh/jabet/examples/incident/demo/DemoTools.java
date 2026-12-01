package com.github.warmuuh.jabet.examples.incident.demo;

import com.github.warmuuh.jabet.examples.incident.ChatMessage;
import com.github.warmuuh.jabet.examples.incident.ChatPost;
import com.github.warmuuh.jabet.examples.incident.Evidence;
import com.github.warmuuh.jabet.examples.incident.Hypothesis;
import com.github.warmuuh.jabet.examples.incident.Incident;
import com.github.warmuuh.jabet.examples.incident.Tools;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.function.Consumer;

/**
 * Fake Grafana, Honeycomb, Kibana, GitHub, Jira and chat for the demo and tests: checkout errors
 * after deploy abc123. Optionally Honeycomb hangs, to show cancellation.
 */
public final class DemoTools {

  public static final Incident INCIDENT =
      new Incident("INC-7", "Checkout error rate above 5%", "checkout", "#inc-7");

  private final boolean slowTraces;
  private final Consumer<String> log;
  private final List<ChatPost> posts = new CopyOnWriteArrayList<>();
  private final CountDownLatch slowQueryStarted = new CountDownLatch(1);
  private final CountDownLatch slowQueryInterrupted = new CountDownLatch(1);

  /** @param slowTraces whether Honeycomb hangs until the query is cancelled */
  public DemoTools(boolean slowTraces, Consumer<String> log) {
    this.slowTraces = slowTraces;
    this.log = log;
  }

  public Tools tools() {
    return new Tools(
        new Tools.Grafana() {
          @Override
          public Incident incident(String incidentId) {
            log.accept("Grafana: loaded incident " + incidentId);
            return INCIDENT;
          }

          @Override
          public Evidence metrics(Hypothesis hypothesis) {
            return found(new Evidence("grafana", "checkout-db CPU at 35%, connections normal"));
          }
        },
        this::traces,
        hypothesis -> found(new Evidence("kibana", hypothesis.statement().contains("deploy")
            ? "NullPointerException since deploy abc123 at 10:02" : "no database errors")),
        hypothesis -> found(new Evidence("github", "deploy abc123 of checkout at 10:02")),
        hypothesis -> found(new Evidence("jira", "no related issues")),
        new Tools.IncidentChat() {
          @Override
          public List<ChatMessage> history(String channelId) {
            log.accept("Chat: read history of " + channelId);
            return List.of(new ChatMessage("bob", "checkout is throwing 500s since 10:05"));
          }

          @Override
          public void post(ChatPost post) {
            log.accept("Chat: posted to " + post.channelId() + ": " + post.text());
            posts.add(post);
          }
        });
  }

  private Evidence traces(Hypothesis hypothesis) throws IOException {
    if (!slowTraces) {
      return found(new Evidence("honeycomb", "p99 of /checkout at 2.3s"));
    }
    log.accept("Honeycomb: query is slow...");
    slowQueryStarted.countDown();
    try {
      Thread.sleep(Duration.ofSeconds(30));
      return found(new Evidence("honeycomb", "too late"));
    } catch (InterruptedException e) {
      log.accept("Honeycomb: query cancelled");
      slowQueryInterrupted.countDown();
      throw new InterruptedIOException("cancelled");
    }
  }

  private Evidence found(Evidence evidence) {
    log.accept(capitalize(evidence.source()) + ": " + evidence.finding());
    return evidence;
  }

  private static String capitalize(String source) {
    return source.equals("github") ? "GitHub"
        : Character.toUpperCase(source.charAt(0)) + source.substring(1);
  }

  public List<ChatPost> posts() {
    return List.copyOf(posts);
  }

  /** Counted down when the slow Honeycomb query started. */
  public CountDownLatch slowQueryStarted() {
    return slowQueryStarted;
  }

  /** Counted down when the slow Honeycomb query was interrupted. */
  public CountDownLatch slowQueryInterrupted() {
    return slowQueryInterrupted;
  }
}
