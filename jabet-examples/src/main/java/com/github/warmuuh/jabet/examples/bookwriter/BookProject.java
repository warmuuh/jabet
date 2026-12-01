package com.github.warmuuh.jabet.examples.bookwriter;

import com.github.warmuuh.jabet.agentic.LlmUsage;
import com.github.warmuuh.jabet.agentic.LlmUsageTracking;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Blackboard of one book. Only the run's thread touches it. Fields are not final, so that a JSON
 * codec can fill them. Research and chapters are indexed like the outline's chapters; a chapter
 * slot of the tree only writes its own index.
 */
public class BookProject implements LlmUsageTracking {

  private String requestText;
  private BookRequest request;
  private ResearchReport research;
  private BookOutline outline;
  private List<ResearchReport> chapterResearch = new ArrayList<>();
  private List<Chapter> chapters = new ArrayList<>();
  private String publishedTo;
  private LlmUsage llmUsage = LlmUsage.NONE;

  public BookProject() {
  }

  public BookProject(BookRequest request) {
    this.request = request;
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

  public ChapterOutline chapterOutline(int index) {
    return outline.chapterOutlines().get(index);
  }

  public List<ResearchReport> getChapterResearch() {
    return chapterResearch;
  }

  public void setChapterResearch(int index, ResearchReport report) {
    chapterResearch.set(index, report);
  }

  public List<Chapter> getChapters() {
    return chapters;
  }

  public void setChapter(int index, Chapter chapter) {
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
