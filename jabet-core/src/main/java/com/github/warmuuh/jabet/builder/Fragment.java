package com.github.warmuuh.jabet.builder;

import java.util.function.Consumer;

/**
 * A reusable piece of a tree that defines exactly one node (wrap several in a sequence), added with
 * {@code .subtree(fragment)}, or with a label: {@code .subtree("propose hypothesis", fragment)}.
 * Fragments of other modules (e.g. {@code Llm.call(...)}, {@code Human.approval(...)}) are of this
 * type; write your own as a lambda: {@code Fragment<Incident> notify = node -> node.action(...)}.
 *
 * <p>It is only a shorter name for {@code Consumer<SingleNodeBuilder<BB>>}, so builder methods
 * keep taking plain lambdas. It deliberately has no chainable methods like {@code label}: calling
 * a method on {@code Llm.call(bb -> ..., ...)} would stop Java from inferring {@code BB} from where
 * the fragment is used.
 */
@FunctionalInterface
public interface Fragment<BB> extends Consumer<SingleNodeBuilder<BB>> {
}
