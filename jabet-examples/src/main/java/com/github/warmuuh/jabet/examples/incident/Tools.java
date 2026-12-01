package com.github.warmuuh.jabet.examples.incident;

import java.io.IOException;
import java.util.List;

/**
 * The systems the agent investigates with. In production these wrap the HTTP APIs; their calls run
 * as async tasks, so they may block, throw {@link IOException} (the step fails) and be interrupted.
 */
public record Tools(Grafana grafana, Honeycomb honeycomb, Kibana kibana, GitHub github, Jira jira,
                    IncidentChat chat) {

  public interface Grafana {
    Incident incident(String incidentId) throws IOException;

    Evidence metrics(Hypothesis hypothesis) throws IOException;
  }

  public interface Honeycomb {
    Evidence traces(Hypothesis hypothesis) throws IOException;
  }

  public interface Kibana {
    Evidence logs(Hypothesis hypothesis) throws IOException;
  }

  public interface GitHub {
    Evidence recentDeploys(Hypothesis hypothesis) throws IOException;
  }

  public interface Jira {
    Evidence relatedIssues(Hypothesis hypothesis) throws IOException;
  }

  public interface IncidentChat {
    List<ChatMessage> history(String channelId) throws IOException;

    void post(ChatPost post) throws IOException;
  }
}
