package com.github.warmuuh.jabet;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.JabetNode;
import java.util.List;
import org.junit.jupiter.api.Test;

class JabetTreesTest {

  @Test
  void rendersTreeWithLabelsAndKinds() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence("investigate", seq -> seq
            .action("load incident", bb -> {})
            .retry("hypothesis cycle", 3, attempt -> attempt
                .selector(sel -> sel
                    .condition(bb -> true)
                    .action("propose", bb -> {}).kind("llm")))
            .action(bb -> {})));

    // when
    String rendered = JabetTrees.render(tree);

    // then
    assertThat(rendered).isEqualTo("""
        Sequence "investigate"
        ├── Action "load incident"
        ├── Retry "hypothesis cycle"
        │   └── Selector
        │       ├── Condition
        │       └── Action "propose" [llm]
        └── Action
        """);
  }

  @Test
  void rendersLocalWithItsName() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .withLocal("round", () -> 0, (round, b) -> b.action(bb -> round.set(1))));

    // when
    String rendered = JabetTrees.render(tree);

    // then
    assertThat(rendered).isEqualTo("""
        WithLocal "round"
        └── Action
        """);
  }

  @Test
  void fingerprintStaysTheSameForTheSameStructure() {
    // given: same shape, different lambdas
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence("investigate", seq -> seq.action("load", bb -> {}).action(bb -> {})));
    JabetNode<Object, ?> sameShape = Jabet.tree(root -> root
        .sequence("investigate", seq -> seq.action("load", bb -> { }).action(bb -> System.gc())));

    // when / then
    assertThat(JabetTrees.fingerprint(tree)).isEqualTo(JabetTrees.fingerprint(sameShape))
        .matches("[0-9a-f]{16}");
  }

  @Test
  void fingerprintChangesWithStructureTypesLabelsAndKinds() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence(seq -> seq.action("load", bb -> {}).action(bb -> {})));
    List<JabetNode<Object, ?>> changed = List.of(
        Jabet.tree(root -> root.sequence(seq -> seq.action(bb -> {}).action("load", bb -> {}))),
        Jabet.tree(root -> root.sequence(seq -> seq.action("load", bb -> {}).action(bb -> {}).action(bb -> {}))),
        Jabet.tree(root -> root.selector(seq -> seq.action("load", bb -> {}).action(bb -> {}))),
        Jabet.tree(root -> root.sequence(seq -> seq.action("load", bb -> {}).condition(bb -> true))),
        Jabet.tree(root -> root.sequence(seq -> seq.action("loaded", bb -> {}).action(bb -> {}))),
        Jabet.tree(root -> root.sequence(seq -> seq.action("load", bb -> {}).kind("llm").action(bb -> {}))),
        Jabet.tree(root -> root.sequence(seq -> seq.action("load", bb -> {})
            .sequence(inner -> inner.action(bb -> {})))),
        Jabet.tree(root -> root.withLocal("round", () -> 0, (round, b) -> b
            .sequence(seq -> seq.action("load", bb -> {}).action(bb -> {})))),
        Jabet.tree(root -> root.withLocal("cycle", () -> 0, (round, b) -> b
            .sequence(seq -> seq.action("load", bb -> {}).action(bb -> {})))));

    // when / then
    assertThat(changed).extracting(JabetTrees::fingerprint)
        .doesNotContain(JabetTrees.fingerprint(tree))
        .doesNotHaveDuplicates();
  }
}
