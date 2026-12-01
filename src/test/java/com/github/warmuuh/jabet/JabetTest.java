package com.github.warmuuh.jabet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetTest {

  @Test
  void assignsPathBasedNodeIds() {
    // when
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(() -> {})
            .sequence(inner -> inner
                .action(() -> {})
                .action(() -> {}))));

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
    JabetNode<Object, ?> tree = Jabet.tree(root -> root.action(() -> {}));

    // then
    assertThat(tree.getNodeId()).isEqualTo(new NodeId("root"));
    assertThat(tree.getChildren()).isEmpty();
  }

  @Test
  void rejectsTreeWithoutRoot() {
    assertThatThrownBy(() -> Jabet.tree(root -> {}))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("no root");
  }

  @Test
  void rejectsMultipleRoots() {
    assertThatThrownBy(() -> Jabet.tree(root -> root.action(() -> {}).action(() -> {})))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("one root");
  }

  @Test
  void rejectsEmptySequence() {
    assertThatThrownBy(() -> Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(() -> {})
            .sequence(inner -> {}))))
        .isInstanceOf(JabetException.class)
        .hasMessage("sequence root/1 has no children");
  }
}
