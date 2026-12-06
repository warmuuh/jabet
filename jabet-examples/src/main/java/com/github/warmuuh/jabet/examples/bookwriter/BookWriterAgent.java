package com.github.warmuuh.jabet.examples.bookwriter;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.Human;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.Llm;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.Local;

/**
 * Writes a book: research the topic, outline it, then research and write the chapters one after
 * the other and publish the result. A port of Embabel's
 * <a href="https://github.com/embabel/embabel-agent-examples/blob/main/examples-java/src/main/java/com/embabel/example/crew/bookwriter/BookWriter.java">BookWriter</a>,
 * itself based on CrewAI's "write a book with flows".
 * <ol>
 *   <li>if the run was started without a {@link BookRequest}, a human describes the book and the
 *       LLM extracts the request from the answer;</li>
 *   <li>the researcher researches the topic, the outliner creates an outline (retried if it has
 *       no or more than {@value #MAX_CHAPTERS} chapters);</li>
 *   <li>every chapter of the outline is researched and written, one after the other;</li>
 *   <li>the book is published.</li>
 * </ol>
 * Embabel plans the order from the actions' types; here the order is the tree. Embabel's
 * {@code parallelMap} over the outline's chapters becomes a {@code forEach}, which runs one
 * chapter subtree per chapter, sequentially (parallel fan-out over a dynamic list is open, #22).
 * {@code forEach} gives the chapter subtree the index of the current chapter as a local, so the
 * blackboard needs no "current chapter" field. As every chapter is its own pair of tasks, a run that moves to another pod keeps the
 * chapters already written and only redoes the one in flight.
 */
public final class BookWriterAgent {

  public static final String TREE_NAME = "book-writer";
  public static final String BOOK_REQUEST = "book-request";
  static final int MAX_CHAPTERS = 10;
  static final int OUTLINE_ATTEMPTS = 3;

  private BookWriterAgent() {
  }

  /**
   * @param researchTools tools the researcher may call (e.g. a web search with Spring AI
   *     {@code @Tool} methods); may be empty
   */
  public static JabetNode<BookProject, ?> tree(JabetServices services, LlmClient client,
      Object[] researchTools, HumanChannel humans, BookPublisher publisher) {
    Llm<BookProject> llm = Llm.using(client);
    Llm<BookProject> researcher = llm.withTools(researchTools);
    return Jabet.<BookProject>tree(services, root -> root
        .sequence(book -> book
            .selector("book request", request -> request
                .condition("request given", BookProject::hasRequest)
                .sequence(ask -> ask
                    .subtree(Human.input(humans, BOOK_REQUEST, bb -> BookPrompts.REQUEST_QUESTION,
                        BookProject::setRequestText))
                    .subtree("parse request",
                        llm.call(BookPrompts::parseRequest).thenApply(BookProject::setRequest))))
            .subtree("research topic",
                researcher.call(BookPrompts::researchTopic).thenApply(BookProject::setResearch))
            .retry("create outline", OUTLINE_ATTEMPTS, attempt -> attempt
                .sequence(outline -> outline
                    .subtree("propose outline", llm
                        .call(bb -> BookPrompts.createOutline(bb, MAX_CHAPTERS))
                        .thenApply(BookProject::setOutline))
                    .condition("1 to " + MAX_CHAPTERS + " chapters",
                        bb -> bb.chapterCount() >= 1 && bb.chapterCount() <= MAX_CHAPTERS)))
            .forEach("chapter", BookProject::chapterIndexes,
                (index, chapter) -> chapter.subtree(chapter(llm, researcher, index)))
            .asyncAction("publish book", BookProject::book, publisher::publish,
                BookProject::setPublishedTo)));
  }

  /** Researches and writes the chapter {@code index} points to. */
  private static Fragment<BookProject> chapter(Llm<BookProject> llm, Llm<BookProject> researcher,
      Local<Integer> index) {
    return chapter -> chapter
        .sequence(write -> write
            .subtree("research chapter", researcher
                .call(bb -> BookPrompts.researchChapter(bb, index.get()))
                .thenApply((bb, report) -> bb.putChapterResearch(index.get(), report)))
            .subtree("write chapter", llm
                .call(bb -> BookPrompts.writeChapter(bb, index.get()))
                .thenApply((bb, written) -> bb.putChapter(index.get(), written))));
  }
}
