package com.github.warmuuh.jabet.examples.bookwriter;

import static org.assertj.core.api.Assertions.assertThat;

import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.HumanRequest;
import com.github.warmuuh.jabet.agentic.InMemoryConversation;
import com.github.warmuuh.jabet.agentic.InMemoryHumanChannel;
import com.github.warmuuh.jabet.examples.bookwriter.demo.ScriptedBookLlm;
import com.github.warmuuh.jabet.runtime.InMemoryTaskExecutor;
import com.github.warmuuh.jabet.runtime.JabetRun;
import com.github.warmuuh.jabet.runtime.JabetRuntime;
import com.github.warmuuh.jabet.spi.RunStatus;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The book writer with a scripted LLM, from the request to the published book. */
class BookWriterAgentTest {

  private final InMemoryTaskExecutor executor = new InMemoryTaskExecutor();
  private final JabetServices services = JabetServices.defaults().withTaskExecutor(executor);
  private final JabetRuntime runtime = new JabetRuntime(services, Duration.ofMinutes(1));
  private final InMemoryHumanChannel humans = new InMemoryHumanChannel();
  private final List<Book> published = new CopyOnWriteArrayList<>();

  @AfterEach
  void close() {
    runtime.close();
    executor.close();
  }

  @Test
  void writesChaptersOneAfterTheOtherAndPublishesBook() throws Exception {
    // given
    ScriptedBookLlm llm = new ScriptedBookLlm(line -> { });
    BookProject project = new BookProject(ScriptedBookLlm.REQUEST);

    // when
    JabetRun<BookProject> run = start(llm, project, this::record);

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(llm.prompts().stream().skip(2)) // after topic research and outline
        .extracting(p -> p.type().getSimpleName() + " " + chapterOf(p.user()))
        .containsExactly(
            "ResearchReport Ticks and Results", "Chapter Ticks and Results",
            "ResearchReport Composites and Decorators", "Chapter Composites and Decorators",
            "ResearchReport Agents as Trees", "Chapter Agents as Trees");
    assertThat(published).singleElement().satisfies(book -> {
      assertThat(book.title()).isEqualTo("Trees That Think");
      assertThat(book.request()).isEqualTo(ScriptedBookLlm.REQUEST);
      assertThat(book.chapters()).extracting(Chapter::title)
          .containsExactly("Ticks and Results", "Composites and Decorators", "Agents as Trees");
    });
    assertThat(project.getPublishedTo()).isEqualTo("memory:Trees That Think");
    assertThat(humans.requests()).isEmpty();
    // every chapter is written from its own research
    assertThat(llm.prompts()).filteredOn(p -> p.user().contains("Chapter title: Agents as Trees"))
        .singleElement()
        .satisfies(p -> assertThat(p.user()).contains("Research for Agents as Trees")
            .doesNotContain("Research for Ticks and Results"));
  }

  @Test
  void asksHumanWhenStartedWithoutRequest() throws Exception {
    // given
    ScriptedBookLlm llm = new ScriptedBookLlm(line -> { });
    BookProject project = new BookProject(new InMemoryConversation("alice"));
    JabetRun<BookProject> run = start(llm, project, this::record);
    HumanRequest question = awaitQuestion();

    // when
    humans.answer(runtime, question, "a book on behavior trees, 300 words per chapter", "alice");

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(question.name()).isEqualTo(BookWriterAgent.BOOK_REQUEST);
    assertThat(llm.prompts().getFirst().user())
        .contains("a book on behavior trees, 300 words per chapter");
    assertThat(project.getRequest()).isEqualTo(ScriptedBookLlm.REQUEST);
    assertThat(published).hasSize(1);
  }

  @Test
  void retriesOutlineWithTooManyChapters() throws Exception {
    // given
    ScriptedBookLlm llm = new ScriptedBookLlm(line -> { }, BookWriterAgent.MAX_CHAPTERS + 1);
    BookProject project = new BookProject(ScriptedBookLlm.REQUEST);

    // when
    JabetRun<BookProject> run = start(llm, project, this::record);

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    assertThat(llm.prompts()).filteredOn(p -> p.user().contains("Create a book outline")).hasSize(2);
    assertThat(published).singleElement()
        .satisfies(book -> assertThat(book.chapters()).hasSize(ScriptedBookLlm.CHAPTERS));
  }

  @Test
  void savesBookAsMarkdownFile(@TempDir Path directory) throws Exception {
    // given
    ScriptedBookLlm llm = new ScriptedBookLlm(line -> { });
    BookProject project = new BookProject(ScriptedBookLlm.REQUEST);

    // when
    JabetRun<BookProject> run = start(llm, project, new FileBookPublisher(directory));

    // then
    assertThat(run.awaitResult().get(10, TimeUnit.SECONDS).status()).isEqualTo(RunStatus.SUCCEEDED);
    Path file = directory.resolve("books").resolve("trees_that_think.md");
    assertThat(project.getPublishedTo()).isEqualTo(file.toString());
    assertThat(Files.readString(file))
        .startsWith("# Trees That Think\n" + ScriptedBookLlm.REQUEST.goal())
        .contains("## Composites and Decorators\nAll about composites and decorators.");
  }

  private static String chapterOf(String prompt) {
    return ScriptedBookLlm.OUTLINE.chapterOutlines().stream()
        .map(ChapterOutline::title)
        .filter(title -> prompt.contains("\"" + title + "\"") || prompt.contains("Chapter title: " + title))
        .findFirst()
        .orElse("?");
  }

  private String record(Book book) {
    published.add(book);
    return "memory:" + book.title();
  }

  private JabetRun<BookProject> start(ScriptedBookLlm llm, BookProject project,
      BookPublisher publisher) {
    runtime.register(BookWriterAgent.TREE_NAME,
        BookWriterAgent.tree(services, llm, new Object[0], humans, publisher), BookProject.class);
    return runtime.start(BookWriterAgent.TREE_NAME, project);
  }

  private HumanRequest awaitQuestion() throws InterruptedException {
    Instant deadline = Instant.now().plusSeconds(10);
    while (humans.requests().isEmpty()) {
      if (Instant.now().isAfter(deadline)) {
        throw new AssertionError("no question within 10 seconds");
      }
      Thread.sleep(5);
    }
    return humans.requests().getFirst();
  }
}
