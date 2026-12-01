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
 * with the application's {@link JabetServices} and registers it under {@code name}, so all
 * instances register the same trees under the same names.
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
 * @param factory builds the tree from the services; it must use them, so that its async nodes run
 *     on the application's task executor
 */
public record JabetTreeDefinition<BB>(String name, Class<BB> blackboardType,
                                      Function<JabetServices, JabetNode<BB, ?>> factory) {

  public JabetTreeDefinition {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(blackboardType, "blackboardType");
    Objects.requireNonNull(factory, "factory");
  }

  /** A tree defined with the builder, like {@link Jabet#tree(JabetServices, Consumer)}. */
  public static <BB> JabetTreeDefinition<BB> of(String name, Class<BB> blackboardType,
      Consumer<SingleNodeBuilder<BB>> definition) {
    return new JabetTreeDefinition<>(name, blackboardType,
        services -> Jabet.tree(services, definition));
  }

  /**
   * A tree built by an existing factory method that takes the services, e.g.
   * {@code services -> IncidentAgent.tree(services, llm, tools)}.
   */
  public static <BB> JabetTreeDefinition<BB> fromFactory(String name, Class<BB> blackboardType,
      Function<JabetServices, JabetNode<BB, ?>> factory) {
    return new JabetTreeDefinition<>(name, blackboardType, factory);
  }

  /** Builds the tree with {@code services}. */
  public JabetNode<BB, ?> build(JabetServices services) {
    return factory.apply(services);
  }
}
