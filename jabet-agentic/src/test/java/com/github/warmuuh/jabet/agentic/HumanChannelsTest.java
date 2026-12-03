package com.github.warmuuh.jabet.agentic;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.agentic.HumanRequest.Kind;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.exception.JabetException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class HumanChannelsTest {

  record Slack(String thread) implements HumanConversation {}

  record Web(String session) implements HumanConversation {}

  interface Email extends HumanConversation {}

  record Mailbox(String address) implements Email {}

  /** Records what it got and answers with a fixed conversation. */
  static final class Recording<C extends HumanConversation> implements TypedHumanChannel<C> {
    final List<String> log = new ArrayList<>();
    final C next;

    Recording(C next) {
      this.next = next;
    }

    @Override
    public C send(HumanRequest request, C conversation) {
      log.add("send " + request.question() + " in " + conversation);
      return next;
    }

    @Override
    public C notify(HumanNotification notification, C conversation) {
      log.add("notify " + notification.message() + " in " + conversation);
      return next;
    }
  }

  private final Recording<Slack> slack = new Recording<>(new Slack("ts-2"));
  private final Recording<Web> web = new Recording<>(new Web("s-1"));
  private final HumanChannel channels = HumanChannels.routing()
      .on(Slack.class, slack)
      .on(Web.class, web)
      .build();

  @Test
  void routesByConversationType() {
    // when
    HumanConversation afterQuestion = channels.send(request(new Slack("ts-1")));
    HumanConversation afterNotification = channels.notify(
        new HumanNotification(new RunId("run-1"), "done", "Done", new Web("s-1")));

    // then
    assertThat(afterQuestion).isEqualTo(new Slack("ts-2"));
    assertThat(afterNotification).isEqualTo(new Web("s-1"));
    assertThat(slack.log).containsExactly("send Apply? in Slack[thread=ts-1]");
    assertThat(web.log).containsExactly("notify Done in Web[session=s-1]");
  }

  @Test
  void routesSubtypesToChannelOfTheirSupertype() {
    // given
    Recording<Email> email = new Recording<>(null);
    HumanChannel routed = HumanChannels.routing().on(Email.class, email).build();

    // when
    routed.send(request(new Mailbox("oncall@example.com")));

    // then
    assertThat(email.log).containsExactly("send Apply? in Mailbox[address=oncall@example.com]");
  }

  @Test
  void failsForConversationWithoutChannel() {
    // when / then
    assertThatThrownBy(() -> channels.send(request(new Mailbox("oncall@example.com"))))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("no human channel for conversation " + Mailbox.class.getName());
  }

  @Test
  void rejectsDuplicateRegistration() {
    // when / then
    assertThatThrownBy(() -> HumanChannels.routing().on(Slack.class, slack).on(Slack.class, slack))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("registered twice");
  }

  private static HumanRequest request(HumanConversation conversation) {
    return new HumanRequest(new RunId("run-1"), "root#1", "apply-fix", Kind.APPROVAL, "Apply?",
        conversation);
  }
}
