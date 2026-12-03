package com.github.warmuuh.jabet.spring;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.JabetNode;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * A named tree for the auto-configured runtime. Declare it as a bean; the starter builds the tree
 * with the application's {@link JabetServices} and registers it under {@code name} and
 * {@code version}, so all instances register the same trees under the same names.
 *
 * <p>To change a tree while runs are in progress, declare the changed tree as a new version with
 * {@link #withVersion} next to the old one; new runs start with the latest version, running ones
 * finish with theirs (see {@code JabetRuntime#register(String, int, JabetNode, Class)}).
 * Remove the old definition once {@code JabetRuntime#countActiveRuns()} shows no runs of it.
 *
 * <pre>{@code
 * @Bean
 * JabetTreeDefinition<Incident> incidentInvestigation(LlmClient client) {
 *   Llm<Incident> llm = Llm.using(client);
 *   return JabetTreeDefinition.of("incident-investigation", Incident.class, root -> root
 *       .subtree("propose", llm.call(Prompts::propose).thenApply(Incident::setHypothesis)));
 * }
 * }</pre>
 *
 * @param version at least 1; {@link #of} and {@link #fromFactory} define version 1
 * @param factory builds the tree from the services; it must use them, so that its async nodes run
 *     on the application's task executor
 */
public record JabetTreeDefinition<BB>(String name, int version, Class<BB> blackboardType,
                                      Function<JabetServices, JabetNode<BB, ?>> factory) {

  public JabetTreeDefinition {
    Objects.requireNonNull(name, "name");
    if (version < 1) {
      throw new IllegalArgumentException("version of tree " + name + " must be at least 1, was " + version);
    }
    Objects.requireNonNull(blackboardType, "blackboardType");
    Objects.requireNonNull(factory, "factory");
  }

  /** A tree defined with the builder, like {@link Jabet#tree(JabetServices, Consumer)}. */
  public static <BB> JabetTreeDefinition<BB> of(String name, Class<BB> blackboardType,
      Consumer<SingleNodeBuilder<BB>> definition) {
    return new JabetTreeDefinition<>(name, 1, blackboardType,
        services -> Jabet.tree(services, definition));
  }

  /**
   * A tree built by an existing factory method that takes the services, e.g.
   * {@code services -> IncidentAgent.tree(services, llm, tools)}.
   */
  public static <BB> JabetTreeDefinition<BB> fromFactory(String name, Class<BB> blackboardType,
      Function<JabetServices, JabetNode<BB, ?>> factory) {
    return new JabetTreeDefinition<>(name, 1, blackboardType, factory);
  }

  /** The same tree as another version, e.g. {@code JabetTreeDefinition.of(...).withVersion(2)}. */
  public JabetTreeDefinition<BB> withVersion(int version) {
    return new JabetTreeDefinition<>(name, version, blackboardType, factory);
  }

  /** Builds the tree with {@code services}. */
  public JabetNode<BB, ?> build(JabetServices services) {
    return factory.apply(services);
  }
}
