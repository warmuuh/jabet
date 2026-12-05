package com.github.warmuuh.jabet.examples.bookwriter.demo;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.JabetTrees;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryConversation;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.examples.bookwriter.BookProject;
import com.github.warmuuh.jabet.examples.bookwriter.BookWriterAgent;
import com.github.warmuuh.jabet.examples.bookwriter.FileBookPublisher;
import com.github.warmuuh.jabet.examples.incident.demo.ClaudeLlm;
import com.github.warmuuh.jabet.runtime.FinishedRun;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Writes a book with a scripted LLM (or Claude) and saves it to {@code target/books}:
 * <pre>
 * mvn -q -pl jabet-examples exec:java -Dexec.mainClass=com.github.warmuuh.jabet.examples.bookwriter.demo.BookWriterDemo
 * ... -Dexec.args=claude                  # with Claude instead of the script
 * ... -Dexec.args="claude Rust for Java developers"   # and this book description
 * </pre>
 * The run starts without a book request, so the agent asks a human first; the demo answers with
 * the arguments after {@code claude} (or a default description).
 */
public final class BookWriterDemo {

  private static final String DEFAULT_DESCRIPTION = "A short book on behavior trees for LLM agents, "
      + "to show developers how to build reliable agents with them. 300 words per chapter.";

  private BookWriterDemo() {
  }

  public static void main(String[] args) throws Exception {
    List<String> options = List.of(args);
    boolean claude = !options.isEmpty() && options.getFirst().equals("claude");
    if (claude && !ClaudeLlm.configured()) {
      System.err.println("Set ANTHROPIC_API_KEY (or ANTHROPIC_AUTH_TOKEN) to run the demo with Claude.");
      System.exit(1);
    }
    List<String> words = claude ? options.subList(1, options.size()) : options;
    String description = words.isEmpty() ? DEFAULT_DESCRIPTION : String.join(" ", words);
    Consumer<String> log = line ->
        System.out.println(LocalTime.now().truncatedTo(ChronoUnit.MILLIS) + "  " + line);
    LlmClient llm = claude ? ClaudeLlm.create() : new ScriptedBookLlm(log);
    Duration patience = claude ? Duration.ofMinutes(30) : Duration.ofSeconds(30);

    InMemoryHumanChannel humans = new InMemoryHumanChannel();
    try (InMemoryTaskExecutor executor = new InMemoryTaskExecutor()) {
      JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
      JabetNode<BookProject, ?> tree = BookWriterAgent.tree(services, llm, new Object[0], humans,
          new FileBookPublisher(Path.of("target")));
      System.out.println(JabetTrees.render(tree));

      try (JabetRuntime runtime = new JabetRuntime(services)) {
        runtime.register(BookWriterAgent.TREE_NAME, tree, BookProject.class);
        BookProject project = new BookProject(new InMemoryConversation("author"));
        JabetRun<BookProject> run = runtime.start(BookWriterAgent.TREE_NAME, project);

        HumanRequest question = awaitQuestion(humans, patience);
        log.accept("Human asked: " + question.question());
        log.accept("Human: " + description);
        humans.answer(runtime, question, description, "alice");

        FinishedRun<BookProject> finished = run.awaitResult().get(patience.toSeconds(), TimeUnit.SECONDS);
        log.accept("Run finished with " + finished.status());
        log.accept("Book: " + (project.getOutline() == null ? "-" : project.getOutline().title())
            + ", saved to " + project.getPublishedTo());
        log.accept("LLM tokens: " + project.getLlmUsage().totalTokens());
      }
    }
  }

  private static HumanRequest awaitQuestion(InMemoryHumanChannel humans, Duration patience)
      throws InterruptedException {
    long deadline = System.nanoTime() + patience.toNanos();
    while (humans.requests().isEmpty()) {
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException("no question within " + patience);
      }
      Thread.sleep(10);
    }
    return humans.requests().getFirst();
  }
}
