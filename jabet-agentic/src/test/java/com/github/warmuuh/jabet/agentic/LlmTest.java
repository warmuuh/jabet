package com.github.warmuuh.jabet.agentic;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.core.JabetNode;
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

  private TickResult tickUntilDone(JabetNode<List<Object>, ?> tree) {
    TreeState treeState = new TreeState();
    TickResult result = tree.onTick(blackboard, treeState);
    while (result == TickResult.RUNNING) {
      executor.completeAll();
      result = tree.onTick(blackboard, treeState);
    }
    return result;
  }
}
