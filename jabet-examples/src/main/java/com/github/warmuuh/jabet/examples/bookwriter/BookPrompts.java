package com.github.warmuuh.jabet.examples.bookwriter;

import com.github.warmuuh.jabet.agentic.LlmPrompt;

/**
 * The prompts of the book writer. The personas play the roles of the CrewAI / Embabel original
 * (researcher, outliner, writer). Everything a call needs is in the prompt, as it may run on another
 * pod.
 */
final class BookPrompts {

  static final String RESEARCHER = """
      You are a research analyst. Your goal is to gather comprehensive, accurate information about \
      a topic that will be used to write a book. You are known for focusing on high-quality, \
      reliable sources and for distilling them into clear key points.""";
  static final String OUTLINER = """
      You are a book outliner. Your goal is to create a well-structured outline with chapters in \
      sequential order that covers the topic without duplicating chapters or topics.""";
  static final String WRITER = """
      You are a chapter writer. Your goal is to write a well-structured, engaging chapter in \
      markdown, based on the book's outline and the research for the chapter.""";

  static final String REQUEST_QUESTION = """
      What book should I write? Tell me the topic, the goal of the book and the maximum number of \
      words per chapter.""";

  private BookPrompts() {
  }

  static LlmPrompt<BookRequest> parseRequest(BookProject project) {
    return LlmPrompt.of("Extract a book request from the user's message.", """
        Message: %s

        Answer with the 'topic', the 'goal' and the maximum 'wordsPerChapter' (use 1000 if the \
        message doesn't say).""".formatted(project.getRequestText()), BookRequest.class);
  }

  static LlmPrompt<ResearchReport> researchTopic(BookProject project) {
    return LlmPrompt.of(RESEARCHER, """
        Book request:
        %s

        Research the topic to gather the most important information that will be useful in \
        creating a book outline. Answer with a 'summary' and a list of 'keyPoints'.""".formatted(
        project.getRequest().describe()), ResearchReport.class);
  }

  static LlmPrompt<BookOutline> createOutline(BookProject project, int maxChapters) {
    return LlmPrompt.of(OUTLINER, """
        Book request:
        %s

        Research:
        %s

        Create a book outline with at most %d chapters in sequential order, based on the research. \
        Each chapter has a 'title' and a brief description ('content') of the topics and subtopics \
        it covers. Do not duplicate chapters or topics. Answer with the book's 'title' and the \
        'chapterOutlines'.""".formatted(project.getRequest().describe(),
        project.getResearch().describe(), maxChapters), BookOutline.class);
  }

  static LlmPrompt<ResearchReport> researchChapter(BookProject project, int index) {
    ChapterOutline chapter = project.chapterOutline(index);
    return LlmPrompt.of(RESEARCHER, """
        Book request:
        %s

        Book outline:
        %s

        Research the topic of the chapter titled "%s" for the given book outline. Consider the \
        following chapter outline:
        %s

        Answer with a 'summary' and a list of 'keyPoints' that can be used to write the chapter."""
        .formatted(project.getRequest().describe(), project.getOutline().describe(),
            chapter.title(), chapter.content()), ResearchReport.class);
  }

  static LlmPrompt<Chapter> writeChapter(BookProject project, int index) {
    ChapterOutline chapter = project.chapterOutline(index);
    return LlmPrompt.of(WRITER, """
        Book request:
        %s

        Book outline:
        %s

        Research for this chapter:
        %s

        Write a well-structured chapter for the book based on the provided chapter title, goal and \
        outline, in markdown, with at most %d words.
        Chapter title: %s
        Chapter outline: %s

        Answer with the chapter's 'title' and its 'content'.""".formatted(
        project.getRequest().describe(), project.getOutline().describe(),
        project.getChapterResearch().get(index).describe(), project.getRequest().wordsPerChapter(),
        chapter.title(), chapter.content()), Chapter.class);
  }
}
