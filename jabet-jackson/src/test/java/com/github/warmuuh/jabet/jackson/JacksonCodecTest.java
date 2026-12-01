package com.github.warmuuh.jabet.jackson;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.github.warmuuh.jabet.core.JabetSequence.SequenceMemory;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import com.github.warmuuh.jabet.support.AbstractCodecTest;
import com.github.warmuuh.jabet.support.Fixtures.Hypothesis;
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
    TreeState state = TreeState.restore(new RunId("run-1"), "investigation",
        Map.of(NodeId.root(), new SequenceMemory(2)));

    // when
    String json = new JacksonCodec().encodeState(state);

    // then
    assertThat(json).isEqualTo("{\"runId\":\"run-1\",\"treeName\":\"investigation\",\"memory\":"
        + "{\"root\":{\"@type\":\"com.github.warmuuh.jabet.core.JabetSequence$SequenceMemory\",\"index\":2}},"
        + "\"events\":[]}");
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
}
