package com.github.warmuuh.jabet.agentic;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.NodeMetadata;
import com.github.warmuuh.jabet.core.TickResult;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.support.ManualTaskExecutor;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class LlmTest {

  record Hypothesis(String cause, double confidence) {}

  private final ManualTaskExecutor executor = new ManualTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final List<Object> blackboard = new ArrayList<>();

  @Test
  void callAppliesStructuredAnswer() {
    // given
    ScriptedLlmClient client = new ScriptedLlmClient(prompt -> new Hypothesis("bad deploy", 0.7));
    Llm<List<Object>> llm = Llm.using(client);
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(llm
            .call(bb -> LlmPrompt.of("You investigate incidents.", "Errors since 10:02", Hypothesis.class))
            .thenApply(List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly(new Hypothesis("bad deploy", 0.7));
    assertThat(client.prompts()).containsExactly(
        LlmPrompt.of("You investigate incidents.", "Errors since 10:02", Hypothesis.class));
  }

  @Test
  void callAppliesTextAnswer() {
    // given
    Llm<List<Object>> llm = Llm.using(new ScriptedLlmClient(prompt -> "summary of " + prompt.user()));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(llm.call(bb -> LlmPrompt.user("the chat")).thenApply(List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("summary of the chat");
  }

  @Test
  void conditionSucceedsWhenVerdictHolds() {
    // given
    ScriptedLlmClient client = new ScriptedLlmClient(prompt -> new Verdict(true, "error spike matches"));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.<List<Object>>using(client).condition(bb -> LlmPrompt.user("Is the deploy the cause?"),
            List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly(new Verdict(true, "error spike matches"));
    assertThat(client.prompts()).containsExactly(
        LlmPrompt.of(Llm.VERDICT_INSTRUCTION, "Is the deploy the cause?", Verdict.class));
  }

  @Test
  void conditionFailsWhenVerdictDoesNotHold() {
    // given
    ScriptedLlmClient client = new ScriptedLlmClient(prompt -> new Verdict(false, "no deploy"));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.<List<Object>>using(client)
            .condition(bb -> LlmPrompt.of("Be strict.", "Is the deploy the cause?"))));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(client.prompts().getFirst().system()).isEqualTo("Be strict.\n\n" + Llm.VERDICT_INSTRUCTION);
  }

  @Test
  void selectorRunsOptionPickedByLlm() {
    // given
    ScriptedLlmClient client = new ScriptedLlmClient(prompt -> new Selection(1, "db metrics look odd"));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.<List<Object>>using(client).selector(bb -> "latency up since 10:02", options -> options
            .action("check recent deploys", bb -> bb.add("checked deploys"))
            .action("check database load", bb -> bb.add("checked db")))));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("checked db");
    assertThat(client.prompts()).containsExactly(LlmPrompt.of(Llm.SELECTOR_INSTRUCTION,
        "Situation:\nlatency up since 10:02\n\nOptions:\n0. check recent deploys\n1. check database load",
        Selection.class));
  }

  @Test
  void withToolsPassesToolsToClient() {
    // given
    Object grafanaTools = new Object();
    ScriptedLlmClient client = new ScriptedLlmClient(prompt -> new Hypothesis("db overload", 0.6));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.<List<Object>>using(client).withTools(grafanaTools)
            .call(bb -> LlmPrompt.user("Investigate").returning(Hypothesis.class))
            .thenApply(List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(client.tools()).containsExactly(grafanaTools);
    assertThat(tree.getMetadata().kind()).isEqualTo("llm-agent");
    assertThat(blackboard).containsExactly(new Hypothesis("db overload", 0.6));
  }

  @Test
  void fragmentsDescribeTheirNodes() {
    // given
    Llm<List<Object>> llm = Llm.using(new ScriptedLlmClient(prompt -> null));

    // when
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .subtree("propose hypothesis",
                llm.call(bb -> LlmPrompt.user("?").returning(Hypothesis.class)).thenApply(List::add))
            .subtree("judge", llm.condition(bb -> LlmPrompt.user("?")))
            .subtree(llm.selector(bb -> "?", options -> options.action("a", bb -> {})))));

    // then
    assertThat(tree.getChildren()).extracting(JabetNode::getMetadata).containsExactly(
        new NodeMetadata("llm", "propose hypothesis"),
        new NodeMetadata("llm-condition", "judge"),
        new NodeMetadata("llm-selector", null));
  }

  @Test
  void failsWhenLlmCallFails() {
    // given
    Llm<List<Object>> llm = Llm.using(new ScriptedLlmClient(prompt -> {
      throw new IllegalStateException("rate limited");
    }));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(llm.call(bb -> LlmPrompt.user("?").returning(Hypothesis.class)).thenApply(List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
  }

  /** Blackboard that tracks LLM usage. */
  static final class Tracked implements LlmUsageTracking {
    private LlmUsage llmUsage = LlmUsage.NONE;
    private final List<Object> results = new ArrayList<>();

    @Override
    public LlmUsage getLlmUsage() {
      return llmUsage;
    }

    @Override
    public void setLlmUsage(LlmUsage llmUsage) {
      this.llmUsage = llmUsage;
    }
  }

  @Test
  void fragmentsAddUsageToTrackingBlackboard() {
    // given
    Llm<Tracked> llm = Llm.using(new ScriptedLlmClient(prompt -> switch (prompt.user()) {
      case "hypothesis" -> new Hypothesis("bad deploy", 0.7);
      case "summary" -> "all good";
      default -> prompt.user().startsWith("Situation") ? new Selection(0, "first")
          : new Verdict(true, "holds");
    }, new LlmUsage(100, 20)));
    JabetNode<Tracked, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .subtree(llm.call(bb -> LlmPrompt.user("hypothesis").returning(Hypothesis.class))
                .thenApply((bb, h) -> bb.results.add(h)))
            .subtree(llm.call(bb -> LlmPrompt.user("summary"))
                .thenApply((bb, text) -> bb.results.add(text)))
            .subtree(llm.condition(bb -> LlmPrompt.user("holds?")))
            .subtree(llm.selector(bb -> "next", options -> options
                .action("first", bb -> bb.results.add("option 0"))))));
    Tracked tracked = new Tracked();

    // when
    TickResult result = tickUntilDone(tree, tracked);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(tracked.results).containsExactly(new Hypothesis("bad deploy", 0.7), "all good", "option 0");
    assertThat(tracked.getLlmUsage()).isEqualTo(new LlmUsage(400, 80));
  }

  @Test
  void budgetCancelsBodyOnceTokensAreUsedUp() {
    // given
    ScriptedLlmClient client = new ScriptedLlmClient(prompt -> "more", new LlmUsage(8, 2));
    Llm<Tracked> llm = Llm.using(client);
    JabetNode<Tracked, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.budget(25, body -> body
            .repeat(10, again -> again
                .subtree(llm.call(bb -> LlmPrompt.user("next"))
                    .thenApply((bb, text) -> bb.results.add(text)))))));
    Tracked tracked = new Tracked();

    // when
    TickResult result = tickUntilDone(tree, tracked);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(tracked.results).hasSize(3); // the third call crosses the budget
    assertThat(tracked.getLlmUsage().totalTokens()).isEqualTo(30);
    assertThat(client.prompts()).hasSize(4); // the fourth call started in the same tick; its result is dropped
    assertThat(tree.getMetadata().kind()).isEqualTo("llm-budget");
  }

  @Test
  void budgetSucceedsWithinLimit() {
    // given
    Llm<Tracked> llm = Llm.using(new ScriptedLlmClient(prompt -> "done", new LlmUsage(8, 2)));
    JabetNode<Tracked, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.budget(25, body -> body
            .subtree(llm.call(bb -> LlmPrompt.user("once")).thenApply((bb, text) -> bb.results.add(text))))));
    Tracked tracked = new Tracked();

    // when
    TickResult result = tickUntilDone(tree, tracked);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(tracked.results).containsExactly("done");
  }

  private TickResult tickUntilDone(JabetNode<List<Object>, ?> tree) {
    return tickUntilDone(tree, blackboard);
  }

  private <BB> TickResult tickUntilDone(JabetNode<BB, ?> tree, BB blackboard) {
    TreeState treeState = new TreeState();
    TickResult result = tree.onTick(blackboard, treeState);
    while (result == TickResult.RUNNING) {
      executor.completeAll();
      result = tree.onTick(blackboard, treeState);
    }
    return result;
  }
}
