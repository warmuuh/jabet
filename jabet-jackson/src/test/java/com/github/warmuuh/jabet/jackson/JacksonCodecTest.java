package com.github.warmuuh.jabet.jackson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.support.AbstractCodecTest;
import com.github.warmuuh.jabet.support.Fixtures.ChatChannel;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
import com.github.warmuuh.jabet.support.Fixtures.Investigation;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

class JacksonCodecTest extends AbstractCodecTest {

  @Override
  protected JabetCodec createCodec() {
    return new JacksonCodec();
  }

  @Test
  void writesReadableJson() {
    // given
    TreeState state = TreeState.restore(new RunId("run-1"), new TreeRef("investigation", 1, "0123456789abcdef"),
        Map.of(NodeId.root(), new SequenceMemory(2)));

    // when
    String json = new JacksonCodec().encodeState(state);

    // then
    assertThat(json).isEqualTo("{\"runId\":\"run-1\",\"treeName\":\"investigation\",\"treeVersion\":1,\"treeFingerprint\":\"0123456789abcdef\",\"memory\":"
        + "{\"root\":{\"@type\":\"com.github.warmuuh.jabet.core.JabetSequence$SequenceMemory\",\"index\":2}},"
        + "\"events\":[]}");
  }

  @Test
  void writesClassNameOnlyForInterfaceTypedPropertiesNotForCollections() {
    // given
    Investigation investigation = new Investigation("INC-1");
    investigation.setLog(List.of("hypothesis"));
    investigation.setChannel(new ChatChannel("#incidents"));

    // when
    String json = new JacksonCodec().encodeBlackboard(investigation);

    // then
    assertThat(json).contains("\"log\":[\"hypothesis\"]")
        .contains("\"channel\":{\"@type\":\"" + ChatChannel.class.getName() + "\",\"id\":\"#incidents\"}");
  }

  @Test
  void decodesStateWithoutVersionAndFingerprintAsMatchingNoTree() {
    // given: stored before fingerprints existed
    String json = "{\"runId\":\"run-1\",\"treeName\":\"investigation\",\"memory\":{},\"events\":[]}";

    // when
    TreeState state = new JacksonCodec().decodeState(json);

    // then
    assertThat(state.tree()).isEqualTo(new TreeRef("investigation", 1, ""));
  }

  /** Blackboard of an {@code onFailure} handler. */
  public static final class FailedInvestigation {
    private Failure failure;

    public Failure getFailure() {
      return failure;
    }

    public void setFailure(Failure failure) {
      this.failure = failure;
    }
  }

  @Test
  void roundTripsFailureBoundToBlackboard() {
    // given
    JacksonCodec codec = new JacksonCodec();
    codec.checkBlackboardType(FailedInvestigation.class);
    FailedInvestigation blackboard = new FailedInvestigation();
    blackboard.setFailure(new Failure(new NodeId("root/1"), FailureKind.TRANSIENT, "com.example.RateLimited", "429"));

    // when
    FailedInvestigation decoded = codec.decodeBlackboard(codec.encodeBlackboard(blackboard), FailedInvestigation.class);

    // then
    assertThat(decoded.getFailure()).isEqualTo(blackboard.getFailure());
  }

  @Test
  void rejectsValueTypesThatAreNotAllowed() {
    // given
    JacksonCodec codec = new JacksonCodec(JsonMapper.builder().build(),
        type -> type.getPackageName().startsWith("java.lang"));
    String encoded = codec.encodeValue(new Hypothesis("bad deploy", 0.8, List.of()));

    // when / then
    assertThat(codec.decodeValue(codec.encodeValue("allowed"))).isEqualTo("allowed");
    assertThatThrownBy(() -> codec.decodeValue(encoded))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("is not allowed");
  }

  /** Jackson writes {@code id} and {@code log} but can't set them again. */
  public static final class FinalFields {
    private final String id;
    private final List<String> log = new ArrayList<>();
    private int count;

    public FinalFields() {
      this.id = "new";
    }

    public String getId() {
      return id;
    }

    public List<String> getLog() {
      return log;
    }

    public int getCount() {
      return count;
    }

    public void setCount(int count) {
      this.count = count;
    }

    public String getSummary() {
      return id + ": " + count;
    }
  }

  @Test
  void rejectsBlackboardWithPropertiesThatCantBeRestored() {
    assertThatThrownBy(() -> new JacksonCodec().checkBlackboardType(FinalFields.class))
        .isInstanceOf(JabetException.class)
        .hasMessageContaining("[id, log]")
        .hasMessageNotContaining("summary");
  }

  @Test
  void acceptsBlackboardWithSettableProperties() {
    // when / then
    new JacksonCodec().checkBlackboardType(Investigation.class);
    new JacksonCodec().checkBlackboardType(Hypothesis.class);
  }
}
