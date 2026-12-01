package com.github.warmuuh.jabet;

import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeMetadata;
import java.util.List;

/** Utilities for looking at trees. */
public final class JabetTrees {

  private JabetTrees() {
  }

  /**
   * Renders the tree as text, one node per line with its type, label and kind, e.g.
   * <pre>
   * Sequence "investigate"
   * ├── AsyncAction "load incident"
   * └── Retry "hypothesis cycle"
   *     └── Sequence
   * </pre>
   */
  public static String render(JabetNode<?, ?> tree) {
    StringBuilder out = new StringBuilder(describe(tree)).append('\n');
    renderChildren(tree, "", out);
    return out.toString();
  }

  private static void renderChildren(JabetNode<?, ?> node, String indent, StringBuilder out) {
    List<? extends JabetNode<?, ?>> children = node.getChildren();
    for (int i = 0; i < children.size(); i++) {
      boolean last = i == children.size() - 1;
      JabetNode<?, ?> child = children.get(i);
      out.append(indent).append(last ? "└── " : "├── ").append(describe(child)).append('\n');
      renderChildren(child, indent + (last ? "    " : "│   "), out);
    }
  }

  private static String describe(JabetNode<?, ?> node) {
    StringBuilder text = new StringBuilder(node.getClass().getSimpleName().replaceFirst("^Jabet", ""));
    NodeMetadata metadata = node.getMetadata();
    if (metadata.label() != null) {
      text.append(" \"").append(metadata.label()).append('"');
    }
    if (metadata.kind() != null) {
      text.append(" [").append(metadata.kind()).append(']');
    }
    return text.toString();
  }
}
