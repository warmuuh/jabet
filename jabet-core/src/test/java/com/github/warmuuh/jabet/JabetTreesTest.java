package com.github.warmuuh.jabet;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.core.JabetNode;
import org.junit.jupiter.api.Test;

class JabetTreesTest {

  @Test
  void rendersTreeWithLabelsAndKinds() {
    // given
    JabetNode<Object, ?> tree = Jabet.tree(root -> root
        .sequence(seq -> seq
            .action(bb -> {}).label("load incident")
            .retry(3, attempt -> attempt
                .selector(sel -> sel
                    .condition(bb -> true)
                    .action(bb -> {}).kind("llm").label("propose")))
            .label("hypothesis cycle")
            .action(bb -> {}))
        .label("investigate"));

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
}
