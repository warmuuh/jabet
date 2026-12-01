package com.github.warmuuh.jabet.agentic;

import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.TreeState;
import java.util.function.Supplier;

public class Prompt {
  private static final ScopedValue<StringBuilder> PROMPT = ScopedValue.newInstance();

  public static String build(JabetNode<?, ?> node) {
    StringBuilder promptBuilder = new StringBuilder();
    ScopedValue.where(PROMPT, promptBuilder).run(() -> node.onTick(null, new TreeState()));
    return promptBuilder.toString();
  }

  public static Runnable with(Supplier<String> stringSupplier) {
      return () -> PROMPT.get().append(stringSupplier.get()).append("\n");
  }
}
