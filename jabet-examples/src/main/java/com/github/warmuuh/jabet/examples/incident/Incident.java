package com.github.warmuuh.jabet.examples.incident;

/** An incident as reported by Grafana. */
public record Incident(String id, String title, String service, String channelId) {
}
