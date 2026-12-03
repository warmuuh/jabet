package com.github.warmuuh.jabet.support;

import com.github.warmuuh.jabet.core.NodeMemory;
import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/** Types that every codec must handle: serializable for Java serialization, plain for JSON. */
public final class Fixtures {

  private Fixtures() {
  }

  /** A value object as used for task inputs and results. */
  public record Hypothesis(String summary, double confidence, List<String> evidence) implements Serializable {}

  /** A generic value, e.g. a result wrapper whose payload type the codec only sees at runtime. */
  public record Tagged<T>(String tag, T value) implements Serializable {}

  /** A property type that is an interface, e.g. where a run talks to humans. */
  public interface Channel extends Serializable {}

  public record ChatChannel(String id) implements Channel {}

  /** A value with an interface-typed property and a list of them. */
  public record Routed(String text, Channel channel, List<Channel> copies) implements Serializable {}

  /** A custom node memory, as users may write for their own stateful leaves. */
  public record CustomMemory(String cursor, int page) implements NodeMemory {}

  /** A mutable blackboard. */
  public static final class Investigation implements Serializable {
    private String incidentId;
    private boolean abortRequested;
    private List<String> log = new ArrayList<>();
    private Channel channel;

    public Investigation() {
    }

    public Investigation(String incidentId) {
      this.incidentId = incidentId;
    }

    public String getIncidentId() {
      return incidentId;
    }

    public void setIncidentId(String incidentId) {
      this.incidentId = incidentId;
    }

    public boolean isAbortRequested() {
      return abortRequested;
    }

    public void setAbortRequested(boolean abortRequested) {
      this.abortRequested = abortRequested;
    }

    public List<String> getLog() {
      return log;
    }

    public void setLog(List<String> log) {
      this.log = log;
    }

    public Channel getChannel() {
      return channel;
    }

    public void setChannel(Channel channel) {
      this.channel = channel;
    }
  }
}
