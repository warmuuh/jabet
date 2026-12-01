package com.github.warmuuh.jabet.examples.bookwriter.demo;

import com.github.warmuuh.jabet.agentic.LlmClient;
import com.github.warmuuh.jabet.agentic.LlmPrompt;
import com.github.warmuuh.jabet.examples.bookwriter.BookOutline;
import com.github.warmuuh.jabet.examples.bookwriter.BookRequest;
import com.github.warmuuh.jabet.examples.bookwriter.Chapter;
import com.github.warmuuh.jabet.examples.bookwriter.ChapterOutline;
import com.github.warmuuh.jabet.examples.bookwriter.ResearchReport;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

/**
 * Stands in for a real LLM in the demo and tests: outlines a book about behavior trees in
 * {@value #CHAPTERS} chapters. To show that chapters are written in parallel, the research of a
 * chapter waits until the research of all chapters has started (at most 5 seconds); see
 * {@link #chaptersResearchedInParallel()}.
 */
public final class ScriptedBookLlm implements LlmClient {

  public static final int CHAPTERS = 3;
  public static final BookRequest REQUEST = new BookRequest("Behavior trees for LLM agents",
      "Show developers how to build reliable agents with behavior trees", 300);
  public static final BookOutline OUTLINE = new BookOutline("Trees That Think", List.of(
      new ChapterOutline("Ticks and Results", "How a tree is ticked; SUCCESS, FAILURE and RUNNING."),
      new ChapterOutline("Composites and Decorators", "Sequences, selectors, retries and timeouts."),
      new ChapterOutline("Agents as Trees", "LLM calls as async leaves, humans in the loop.")));

  private static final Pattern CHAPTER_RESEARCH =
      Pattern.compile("Research the topic of the chapter titled \"([^\"]+)\"");
  private static final Pattern CHAPTER_TITLE = Pattern.compile("Chapter title: (.+)");

  private final List<LlmPrompt> prompts = new CopyOnWriteArrayList<>();
  private final CountDownLatch chapterResearchStarted = new CountDownLatch(CHAPTERS);
  private final Consumer<String> log;
  private final int outlineChapters;
  private volatile boolean parallel = true;

  public ScriptedBookLlm(Consumer<String> log) {
    this(log, CHAPTERS);
  }

  /** @param outlineChapters how many chapters the first outline has (the next ones have {@value #CHAPTERS}) */
  public ScriptedBookLlm(Consumer<String> log, int outlineChapters) {
    this.log = log;
    this.outlineChapters = outlineChapters;
  }

  @Override
  public String complete(LlmPrompt prompt) {
    throw new UnsupportedOperationException("the agent only uses structured output");
  }

  @Override
  public <T> T complete(LlmPrompt prompt, Class<T> type) {
    prompts.add(prompt);
    Object answer;
    if (type == BookRequest.class) {
      log.accept("LLM extracts the book request: " + REQUEST.topic());
      answer = REQUEST;
    } else if (type == BookOutline.class) {
      answer = outline();
    } else if (type == ResearchReport.class) {
      answer = research(prompt.user());
    } else if (type == Chapter.class) {
      String title = match(CHAPTER_TITLE, prompt.user());
      log.accept("LLM writes chapter \"" + title + "\"");
      answer = new Chapter(title, "All about " + title.toLowerCase() + ".");
    } else {
      throw new IllegalArgumentException("unexpected type " + type);
    }
    return type.cast(answer);
  }

  private BookOutline outline() {
    boolean first = prompts.stream().filter(p -> p.user().contains("Create a book outline")).count() == 1;
    int chapters = first ? outlineChapters : CHAPTERS;
    BookOutline outline = new BookOutline(OUTLINE.title(), chapters <= CHAPTERS
        ? OUTLINE.chapterOutlines().subList(0, chapters)
        : IntStream.range(0, chapters)
            .mapToObj(i -> new ChapterOutline("Chapter " + (i + 1), "More.")).toList());
    log.accept("LLM outlines \"" + outline.title() + "\" in " + chapters + " chapters");
    return outline;
  }

  private ResearchReport research(String user) {
    Matcher chapter = CHAPTER_RESEARCH.matcher(user);
    if (!chapter.find()) {
      log.accept("LLM researches the topic");
      return new ResearchReport("Behavior trees structure agent control flow.",
          List.of("ticks", "composites", "async leaves"));
    }
    String title = chapter.group(1);
    log.accept("LLM researches chapter \"" + title + "\"");
    chapterResearchStarted.countDown();
    try {
      if (!chapterResearchStarted.await(5, TimeUnit.SECONDS)) {
        parallel = false;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("cancelled", e);
    }
    return new ResearchReport("Research for " + title, List.of("key point of " + title));
  }

  @Override
  public LlmClient withTools(Object... tools) {
    return this; // the script doesn't call tools
  }

  /** Whether the research of all chapters was running at the same time. */
  public boolean chaptersResearchedInParallel() {
    return parallel && chapterResearchStarted.getCount() == 0;
  }

  /** All prompts sent so far, in order. */
  public List<LlmPrompt> prompts() {
    return List.copyOf(prompts);
  }

  private static String match(Pattern pattern, String text) {
    Matcher matcher = pattern.matcher(text);
    if (!matcher.find()) {
      throw new IllegalArgumentException("no " + pattern + " in prompt");
    }
    return matcher.group(1).trim();
  }
}
