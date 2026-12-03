package com.github.warmuuh.jabet;

import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeMetadata;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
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

  /**
   * Fingerprint of the tree's structure: node types, how they are nested, labels and kinds (a short
   * hex SHA-256). Two trees with the same fingerprint assign the same node ids to nodes of the same
   * type, so a persisted state of one fits the other. The runtime stores it with every run and only
   * resumes a run with a tree of the same fingerprint.
   *
   * <p>It can't see into lambdas or node settings (retry attempts, timeouts, ...): changing those
   * keeps the fingerprint.
   */
  public static String fingerprint(JabetNode<?, ?> tree) {
    StringBuilder shape = new StringBuilder();
    appendShape(tree, shape);
    try {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(shape.toString().getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash, 0, 8);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 is not available", e); // required on every JVM
    }
  }

  /** Unambiguous: texts are length-prefixed, children enclosed in parentheses. */
  private static void appendShape(JabetNode<?, ?> node, StringBuilder shape) {
    NodeMetadata metadata = node.getMetadata();
    shape.append(node.getClass().getSimpleName());
    appendText(metadata.label(), shape);
    appendText(metadata.kind(), shape);
    shape.append('(');
    node.getChildren().forEach(child -> appendShape(child, shape));
    shape.append(')');
  }

  private static void appendText(String text, StringBuilder shape) {
    shape.append(text == null ? "|-" : "|" + text.length() + ":" + text);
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
