package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.core.TickResult;
import java.io.Serializable;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/** Test blackboard; mutable fields with setters, so that every codec can restore it. */
@Getter
@Setter
@NoArgsConstructor
public class Greeting implements Serializable {

  private String name;
  private String text;

  Greeting(String name) {
    this.name = name;
  }

  /** Tree that greets the name in an async task. */
  static JabetTreeDefinition<Greeting> tree(String treeName) {
    return JabetTreeDefinition.of(treeName, Greeting.class, root -> root
        .asyncAction(Greeting::getName, name -> "hello " + name, Greeting::setText));
  }

  /** Tree that keeps running until it is cancelled or handed over. */
  static JabetTreeDefinition<Greeting> endless(String treeName) {
    return JabetTreeDefinition.of(treeName, Greeting.class, root -> root
        .actionWithResult(bb -> TickResult.RUNNING));
  }
}
