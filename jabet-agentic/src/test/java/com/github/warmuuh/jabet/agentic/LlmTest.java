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
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> new Hypothesis("bad deploy", 0.7));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.call(llm, bb -> LlmPrompt.of("You investigate incidents.", "Errors since 10:02"),
            Hypothesis.class, List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly(new Hypothesis("bad deploy", 0.7));
    assertThat(llm.prompts()).containsExactly(
        LlmPrompt.of("You investigate incidents.", "Errors since 10:02"));
  }

  @Test
  void textAppliesTextAnswer() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> "summary of " + prompt.user());
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.text(llm, bb -> LlmPrompt.user("the chat"), List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("summary of the chat");
  }

  @Test
  void conditionSucceedsWhenVerdictHolds() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> new Verdict(true, "error spike matches"));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.condition(llm, bb -> LlmPrompt.user("Is the deploy the cause?"), List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly(new Verdict(true, "error spike matches"));
    assertThat(llm.prompts()).containsExactly(
        new LlmPrompt(Llm.VERDICT_INSTRUCTION, "Is the deploy the cause?"));
  }

  @Test
  void conditionFailsWhenVerdictDoesNotHold() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> new Verdict(false, "no deploy"));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.condition(llm, bb -> LlmPrompt.of("Be strict.", "Is the deploy the cause?"))));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(llm.prompts().getFirst().system()).isEqualTo("Be strict.\n\n" + Llm.VERDICT_INSTRUCTION);
  }

  @Test
  void selectorRunsOptionPickedByLlm() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> new Selection(1, "db metrics look odd"));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.selector(llm, bb -> "latency up since 10:02", options -> options
            .action(bb -> bb.add("checked deploys")).label("check recent deploys")
            .action(bb -> bb.add("checked db")).label("check database load"))));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(blackboard).containsExactly("checked db");
    assertThat(llm.prompts()).containsExactly(new LlmPrompt(Llm.SELECTOR_INSTRUCTION,
        "Situation:\nlatency up since 10:02\n\nOptions:\n0. check recent deploys\n1. check database load"));
  }

  @Test
  void agentPassesToolsToClient() {
    // given
    Object grafanaTools = new Object();
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> new Hypothesis("db overload", 0.6));
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.agent(llm, new Object[] {grafanaTools}, bb -> LlmPrompt.user("Investigate"),
            Hypothesis.class, List::add)));

    // when
    TickResult result = tickUntilDone(tree);

    // then
    assertThat(result).isEqualTo(TickResult.SUCCESS);
    assertThat(llm.tools()).containsExactly(grafanaTools);
    assertThat(blackboard).containsExactly(new Hypothesis("db overload", 0.6));
  }

  @Test
  void fragmentsDescribeTheirNodes() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> null);

    // when
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .subtree(Llm.call(llm, bb -> LlmPrompt.user("?"), Hypothesis.class, List::add))
            .label("propose hypothesis")
            .subtree(Llm.condition(llm, bb -> LlmPrompt.user("?")))
            .subtree(Llm.selector(llm, bb -> "?", options -> options.action(bb -> {}).label("a")))));

    // then
    assertThat(tree.getChildren()).extracting(JabetNode::getMetadata).containsExactly(
        new NodeMetadata("llm", "propose hypothesis"),
        new NodeMetadata("llm-condition", null),
        new NodeMetadata("llm-selector", null));
  }

  @Test
  void failsWhenLlmCallFails() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> {
      throw new IllegalStateException("rate limited");
    });
    JabetNode<List<Object>, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.call(llm, bb -> LlmPrompt.user("?"), Hypothesis.class, List::add)));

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
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> switch (prompt.user()) {
      case "hypothesis" -> new Hypothesis("bad deploy", 0.7);
      case "summary" -> "all good";
      default -> prompt.user().startsWith("Situation") ? new Selection(0, "first")
          : new Verdict(true, "holds");
    }, new LlmUsage(100, 20));
    JabetNode<Tracked, ?> tree = Jabet.tree(services, root -> root
        .sequence(seq -> seq
            .subtree(Llm.call(llm, bb -> LlmPrompt.user("hypothesis"), Hypothesis.class,
                (bb, h) -> bb.results.add(h)))
            .subtree(Llm.text(llm, bb -> LlmPrompt.user("summary"), (bb, text) -> bb.results.add(text)))
            .subtree(Llm.condition(llm, bb -> LlmPrompt.user("holds?")))
            .subtree(Llm.selector(llm, bb -> "next", options -> options
                .action(bb -> bb.results.add("option 0")).label("first")))));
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
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> "more", new LlmUsage(8, 2));
    JabetNode<Tracked, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.budget(25, body -> body
            .repeat(10, again -> again
                .subtree(Llm.text(llm, bb -> LlmPrompt.user("next"), (bb, text) -> bb.results.add(text)))))));
    Tracked tracked = new Tracked();

    // when
    TickResult result = tickUntilDone(tree, tracked);

    // then
    assertThat(result).isEqualTo(TickResult.FAILURE);
    assertThat(tracked.results).hasSize(3); // the third call crosses the budget
    assertThat(tracked.getLlmUsage().totalTokens()).isEqualTo(30);
    assertThat(llm.prompts()).hasSize(4); // the fourth call started in the same tick; its result is dropped
    assertThat(tree.getMetadata().kind()).isEqualTo("llm-budget");
  }

  @Test
  void budgetSucceedsWithinLimit() {
    // given
    ScriptedLlmClient llm = new ScriptedLlmClient(prompt -> "done", new LlmUsage(8, 2));
    JabetNode<Tracked, ?> tree = Jabet.tree(services, root -> root
        .subtree(Llm.budget(25, body -> body
            .subtree(Llm.text(llm, bb -> LlmPrompt.user("once"), (bb, text) -> bb.results.add(text))))));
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
