package com.github.warmuuh.jabet.examples.incident;

import java.util.List;

/**
 * The systems the agent investigates with. In production these wrap the HTTP APIs; their calls run
 * as async tasks, so they may block and can be interrupted.
 */
public record Tools(Grafana grafana, Honeycomb honeycomb, Kibana kibana, GitHub github, Jira jira,
                    IncidentChat chat) {

  public interface Grafana {
    Incident incident(String incidentId);

    Evidence metrics(Hypothesis hypothesis);
  }

  public interface Honeycomb {
    Evidence traces(Hypothesis hypothesis);
  }

  public interface Kibana {
    Evidence logs(Hypothesis hypothesis);
  }

  public interface GitHub {
    Evidence recentDeploys(Hypothesis hypothesis);
  }

  public interface Jira {
    Evidence relatedIssues(Hypothesis hypothesis);
  }

  public interface IncidentChat {
    List<ChatMessage> history(String channelId);

    void post(ChatPost post);
  }
}
