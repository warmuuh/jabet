package com.github.warmuuh.jabet.examples.bookwriter;

import com.github.warmuuh.jabet.agentic.HumanConversation;
import com.github.warmuuh.jabet.agentic.HumanConversing;
import com.github.warmuuh.jabet.agentic.LlmUsage;
import com.github.warmuuh.jabet.agentic.LlmUsageTracking;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.stream.IntStream;

/**
 * Blackboard of one book. Only the run's thread touches it. Fields are not final, so that a JSON
 * codec can fill them. Research and chapters are indexed like the outline's chapters; the index of
 * the chapter being written is not stored here but is the agent's {@code forEach} local.
 */
public class BookProject implements LlmUsageTracking, HumanConversing {

  private String requestText;
  private BookRequest request;
  private ResearchReport research;
  private BookOutline outline;
  private List<ResearchReport> chapterResearch = new ArrayList<>();
  private List<Chapter> chapters = new ArrayList<>();
  private String publishedTo;
  private LlmUsage llmUsage = LlmUsage.NONE;
  private HumanConversation humanConversation;

  public BookProject() {
  }

  public BookProject(BookRequest request) {
    this.request = request;
  }

  /** Without a request: the agent asks for it in {@code humanConversation}. */
  public BookProject(HumanConversation humanConversation) {
    this.humanConversation = humanConversation;
  }

  @Override
  public HumanConversation getHumanConversation() {
    return humanConversation;
  }

  @Override
  public void setHumanConversation(HumanConversation humanConversation) {
    this.humanConversation = humanConversation;
  }

  public boolean hasRequest() {
    return request != null;
  }

  public String getRequestText() {
    return requestText;
  }

  public void setRequestText(String requestText) {
    this.requestText = requestText;
  }

  public BookRequest getRequest() {
    return request;
  }

  public void setRequest(BookRequest request) {
    this.request = request;
  }

  public ResearchReport getResearch() {
    return research;
  }

  public void setResearch(ResearchReport research) {
    this.research = research;
  }

  public BookOutline getOutline() {
    return outline;
  }

  /** A new outline starts the chapters from scratch. */
  public void setOutline(BookOutline outline) {
    this.outline = outline;
    int size = outline.chapterOutlines().size();
    chapterResearch = new ArrayList<>(Collections.nCopies(size, null));
    chapters = new ArrayList<>(Collections.nCopies(size, null));
  }

  public int chapterCount() {
    return outline == null ? 0 : outline.chapterOutlines().size();
  }

  /** Indexes of the outline's chapters, to loop over. */
  public List<Integer> chapterIndexes() {
    return IntStream.range(0, chapterCount()).boxed().toList();
  }

  public ChapterOutline chapterOutline(int index) {
    return outline.chapterOutlines().get(index);
  }

  public ResearchReport chapterResearch(int index) {
    return chapterResearch.get(index);
  }

  public List<ResearchReport> getChapterResearch() {
    return chapterResearch;
  }

  public void putChapterResearch(int index, ResearchReport report) {
    chapterResearch.set(index, report);
  }

  public List<Chapter> getChapters() {
    return chapters;
  }

  public void putChapter(int index, Chapter chapter) {
    chapters.set(index, chapter);
  }

  public Book book() {
    return new Book(request, outline.title(), List.copyOf(chapters));
  }

  public String getPublishedTo() {
    return publishedTo;
  }

  public void setPublishedTo(String publishedTo) {
    this.publishedTo = publishedTo;
  }

  @Override
  public LlmUsage getLlmUsage() {
    return llmUsage;
  }

  @Override
  public void setLlmUsage(LlmUsage llmUsage) {
    this.llmUsage = llmUsage;
  }
}
