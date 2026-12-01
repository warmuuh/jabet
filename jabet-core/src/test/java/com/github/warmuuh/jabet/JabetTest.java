package com.github.warmuuh.jabet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetTest {

  @Test
  void assignsPathBasedNodeIds() {
    // when
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(bb -> {})
            .sequence(inner -> inner
                .action(bb -> {})
                .action(bb -> {}))));

    // then
    assertThat(tree.getNodeId()).isEqualTo(new NodeId("root"));
    List<JabetNode<Object, ?>> children = tree.getChildren();
    assertThat(children).extracting(JabetNode::getNodeId)
        .containsExactly(new NodeId("root/0"), new NodeId("root/1"));
    assertThat(children.get(1).getChildren()).extracting(JabetNode::getNodeId)
        .containsExactly(new NodeId("root/1/0"), new NodeId("root/1/1"));
  }

  @Test
  void buildsTreeWithSingleAction() {
    // when
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.action(bb -> {}));

    // then
    assertThat(tree.getNodeId()).isEqualTo(new NodeId("root"));
    assertThat(tree.getChildren()).isEmpty();
  }

  @Test
  void rejectsTreeWithoutRoot() {
    assertThatThrownBy(() -> Jabet.tree(root -> {}))
        .isInstanceOf(JabetException.class)
        .hasMessage("tree has no node");
  }

  @Test
  void rejectsMultipleRoots() {
    assertThatThrownBy(() -> Jabet.tree(root -> root.action(bb -> {}).action(bb -> {})))
        .isInstanceOf(JabetException.class)
        .hasMessage("tree can only have one node; wrap them in a sequence");
  }

  @Test
  void assignsChildIdToDecoratedNode() {
    // when
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .retry(3, attempt -> attempt
            .sequence(seq -> seq.action(bb -> {}))));

    // then
    JabetNode<Object, ?> sequence = tree.getChildren().getFirst();
    assertThat(sequence.getNodeId()).isEqualTo(new NodeId("root/0"));
    assertThat(sequence.getChildren()).extracting(JabetNode::getNodeId)
        .containsExactly(new NodeId("root/0/0"));
  }

  @Test
  void rejectsDecoratorWithoutChild() {
    assertThatThrownBy(() -> Jabet.tree(root -> root.inverter(child -> {})))
        .isInstanceOf(JabetException.class)
        .hasMessage("inverter root has no node");
  }

  @Test
  void rejectsDecoratorWithSeveralChildren() {
    assertThatThrownBy(() -> Jabet.tree(root -> root
        .once(child -> child.action(bb -> {}).action(bb -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessage("once root can only have one node; wrap them in a sequence");
  }

  @Test
  void rejectsRetryWithoutAttempts() {
    assertThatThrownBy(() -> Jabet.tree(root -> root.retry(0, child -> child.action(bb -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessage("retry root needs at least 1 attempt, got 0");
  }

  @Test
  void describesNodesWithLabelAndKind() {
    // when
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence("investigation", seq -> seq
            .action("load incident", bb -> {})
            .subtree("approve fix", fragment -> fragment.action("ask", bb -> {}).kind("human-approval"))
            .action(bb -> {})));

    // then
    assertThat(tree.getMetadata()).isEqualTo(new NodeMetadata(null, "investigation"));
    assertThat(tree.getChildren()).extracting(JabetNode::getMetadata).containsExactly(
        new NodeMetadata(null, "load incident"),
        new NodeMetadata("human-approval", "approve fix"),
        NodeMetadata.NONE);
  }

  @Test
  void describesNodesWithLabelFirst() {
    // given
    Fragment<Object> approval = fragment -> fragment.action(bb -> {}).kind("human-approval");

    // when
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence("investigation", seq -> seq
            .action("load incident", bb -> {})
            .subtree("approve fix", approval)
            .retry("hypothesis cycle", 3, attempt -> attempt
                .condition("proven", bb -> true))));

    // then
    assertThat(tree.getMetadata()).isEqualTo(new NodeMetadata(null, "investigation"));
    assertThat(tree.getChildren()).extracting(JabetNode::getMetadata).containsExactly(
        new NodeMetadata(null, "load incident"),
        new NodeMetadata("human-approval", "approve fix"),
        new NodeMetadata(null, "hypothesis cycle"));
    assertThat(tree.getChildren().get(2).getChildren().getFirst().getMetadata())
        .isEqualTo(new NodeMetadata(null, "proven"));
  }

  @Test
  void rejectsKindBeforeAnyNode() {
    assertThatThrownBy(() -> Jabet.tree(root -> root.kind("too early").action(bb -> {})))
        .isInstanceOf(JabetException.class)
        .hasMessage("kind must follow the node it describes");
  }

  @Test
  void rejectsEmptySequence() {
    assertThatThrownBy(() -> Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(bb -> {})
            .sequence(inner -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessage("sequence root/1 has no children");
  }
}
