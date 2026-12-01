package com.github.warmuuh.jabet.examples.bookwriter;

import com.github.warmuuh.jabet.Jabet;
import com.github.warmuuh.jabet.JabetServices;
import com.github.warmuuh.jabet.agentic.Human;
import com.github.warmuuh.jabet.agentic.HumanChannel;
import com.github.warmuuh.jabet.agentic.Llm;
import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.builder.SingleNodeBuilder;
import com.github.warmuuh.jabet.core.JabetNode;
import com.github.warmuuh.jabet.core.ParallelPolicy;
import java.util.function.Consumer;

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
  public static JabetNode<BookProject, ?> tree(JabetServices services, LlmClient llm,
      Object[] researchTools, HumanChannel humans, BookPublisher publisher) {
    return Jabet.<BookProject>tree(services, root -> root
        .sequence(book -> book
            .selector(request -> request
                .condition(BookProject::hasRequest).label("request given")
                .sequence(ask -> ask
                    .subtree(Human.input(humans, BOOK_REQUEST, bb -> BookPrompts.REQUEST_QUESTION,
                        BookProject::setRequestText))
                    .subtree(Llm.call(llm, BookPrompts::parseRequest, BookRequest.class,
                        BookProject::setRequest)).label("parse request")))
            .label("book request")
            .subtree(Llm.agent(llm, researchTools, BookPrompts::researchTopic, ResearchReport.class,
                BookProject::setResearch)).label("research topic")
            .retry(OUTLINE_ATTEMPTS, attempt -> attempt
                .sequence(outline -> outline
                    .subtree(Llm.call(llm, bb -> BookPrompts.createOutline(bb, MAX_CHAPTERS),
                        BookOutline.class, BookProject::setOutline)).label("propose outline")
                    .condition(bb -> bb.chapterCount() >= 1 && bb.chapterCount() <= MAX_CHAPTERS)
                    .label("1 to " + MAX_CHAPTERS + " chapters")))
            .label("create outline")
            .parallel(ParallelPolicy.REQUIRE_ALL, chapters -> {
              for (int index = 0; index < MAX_CHAPTERS; index++) {
                chapters.subtree(chapter(llm, researchTools, index)).label("chapter " + (index + 1));
              }
            })
            .label("write chapters")
            .asyncAction(BookProject::book, publisher::publish, BookProject::setPublishedTo)
            .label("publish book")));
  }

  /** Researches and writes the chapter at {@code index}, or succeeds if the outline is shorter. */
  private static Consumer<SingleNodeBuilder<BookProject>> chapter(LlmClient llm,
      Object[] researchTools, int index) {
    return slot -> slot
        .selector(chapter -> chapter
            .condition(bb -> index >= bb.chapterCount()).label("not in outline")
            .sequence(write -> write
                .subtree(Llm.agent(llm, researchTools, bb -> BookPrompts.researchChapter(bb, index),
                    ResearchReport.class, (bb, report) -> bb.setChapterResearch(index, report)))
                .label("research chapter")
                .subtree(Llm.call(llm, bb -> BookPrompts.writeChapter(bb, index), Chapter.class,
                    (bb, written) -> bb.setChapter(index, written)))
                .label("write chapter")));
  }
}
