package com.github.warmuuh.jabet.examples.bookwriter;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.Human;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.Llm;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.builder.Fragment;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.ParallelPolicy;

/**
 * Writes a book: research the topic, outline it, then research and write all chapters in parallel
 * and publish the result. A port of Embabel's
 * <a href="https://github.com/embabel/embabel-agent-examples/blob/main/examples-java/src/main/java/com/embabel/example/crew/bookwriter/BookWriter.java">BookWriter</a>,
 * itself based on CrewAI's "write a book with flows".
 * <ol>
 *   <li>if the run was started without a {@link BookRequest}, a human describes the book and the
 *       LLM extracts the request from the answer;</li>
 *   <li>the researcher researches the topic, the outliner creates an outline (retried if it has
 *       no or more than {@value #MAX_CHAPTERS} chapters);</li>
 *   <li>every chapter is researched and written, all chapters in parallel;</li>
 *   <li>the book is published.</li>
 * </ol>
 * Embabel plans the order from the actions' types; here the order is the tree. Its
 * {@code parallelMap} over the outline's chapters has no direct counterpart, because a tree's
 * structure (and so its node ids) is fixed: the tree has {@value #MAX_CHAPTERS} chapter slots in a
 * {@code parallel}, and a slot whose chapter isn't in the outline succeeds right away. As every
 * chapter is its own pair of tasks, a run that moves to another pod keeps the chapters already
 * written and only redoes the ones in flight.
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
            .parallel("write chapters", ParallelPolicy.REQUIRE_ALL, chapters -> {
              for (int index = 0; index < MAX_CHAPTERS; index++) {
                chapters.subtree("chapter " + (index + 1), chapter(llm, researcher, index));
              }
            })
            .asyncAction("publish book", BookProject::book, publisher::publish,
                BookProject::setPublishedTo)));
  }

  /** Researches and writes the chapter at {@code index}, or succeeds if the outline is shorter. */
  private static Fragment<BookProject> chapter(Llm<BookProject> llm, Llm<BookProject> researcher,
      int index) {
    return slot -> slot
        .selector(chapter -> chapter
            .condition("not in outline", bb -> index >= bb.chapterCount())
            .sequence(write -> write
                .subtree("research chapter", researcher
                    .call(bb -> BookPrompts.researchChapter(bb, index))
                    .thenApply((bb, report) -> bb.setChapterResearch(index, report)))
                .subtree("write chapter", llm
                    .call(bb -> BookPrompts.writeChapter(bb, index))
                    .thenApply((bb, written) -> bb.setChapter(index, written)))));
  }
}
