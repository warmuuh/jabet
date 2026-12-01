package com.github.warmuuh.jabet.jackson;

import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMemory;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.BasicPolymorphicTypeValidator;

/**
 * JSON codec on Jackson 3.
 * <ul>
 *   <li>Tree state: {@code {"runId": ..., "treeName": ..., "memory": {"root/0": {"@type": ..., ...}}}};
 *       node memory records are written with their class name, so custom {@link NodeMemory} types
 *       work without registration.</li>
 *   <li>Blackboard: plain JSON of the registered blackboard type.</li>
 *   <li>Task values: {@code {"type": <class name>, "value": ...}}. Generic type arguments are lost,
 *       so use records or simple types as inputs and results, not e.g. {@code List<MyRecord>}.</li>
 * </ul>
 * Encoded data names classes that are loaded when decoding, so it must come from a trusted store.
 * Restrict the value types with {@link #JacksonCodec(JsonMapper, Predicate)} if needed.
 */
public final class JacksonCodec implements JabetCodec {

  @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@type")
  private interface NodeMemoryMixin {}

  private record EncodedState(String runId, String treeName, Map<String, NodeMemory> memory) {}

  private record EncodedValue(String type, JsonNode value) {}

  private final JsonMapper mapper;
  private final Predicate<Class<?>> allowedValueTypes;

  /** Codec with a default {@link JsonMapper}, allowing any task value type. */
  public JacksonCodec() {
    this(JsonMapper.builder().build(), type -> true);
  }

  /**
   * @param baseMapper mapper with the application's modules and settings, e.g. the one of Spring
   * @param allowedValueTypes decides which classes may be decoded as task values
   */
  public JacksonCodec(JsonMapper baseMapper, Predicate<Class<?>> allowedValueTypes) {
    this.mapper = baseMapper.rebuild()
        .addMixIn(NodeMemory.class, NodeMemoryMixin.class)
        .polymorphicTypeValidator(BasicPolymorphicTypeValidator.builder()
            .allowIfSubType(NodeMemory.class)
            .build())
        .build();
    this.allowedValueTypes = allowedValueTypes;
  }

  @Override
  public String encodeState(TreeState state) {
    Map<String, NodeMemory> memory = new TreeMap<>(); // sorted for stable, diff-friendly output
    state.memorySnapshot().forEach((nodeId, nodeMemory) -> memory.put(nodeId.id(), nodeMemory));
    return mapper.writeValueAsString(new EncodedState(state.runId().id(), state.treeName(), memory));
  }

  @Override
  public TreeState decodeState(String encoded) {
    EncodedState decoded = mapper.readValue(encoded, EncodedState.class);
    Map<NodeId, NodeMemory> memory = new LinkedHashMap<>();
    decoded.memory().forEach((nodeId, nodeMemory) -> memory.put(new NodeId(nodeId), nodeMemory));
    return TreeState.restore(new RunId(decoded.runId()), decoded.treeName(), memory);
  }

  @Override
  public String encodeBlackboard(Object blackboard) {
    return mapper.writeValueAsString(blackboard);
  }

  @Override
  public <BB> BB decodeBlackboard(String encoded, Class<BB> type) {
    return mapper.readValue(encoded, type);
  }

  @Override
  public String encodeValue(Object value) {
    if (value == null) {
      return mapper.writeValueAsString(new EncodedValue(null, null));
    }
    return mapper.writeValueAsString(
        new EncodedValue(value.getClass().getName(), mapper.valueToTree(value)));
  }

  @Override
  public Object decodeValue(String encoded) {
    EncodedValue decoded = mapper.readValue(encoded, EncodedValue.class);
    if (decoded.type() == null) {
      return null;
    }
    Class<?> type = loadValueType(decoded.type());
    return mapper.treeToValue(decoded.value(), type);
  }

  private Class<?> loadValueType(String name) {
    Class<?> type;
    try {
      type = Class.forName(name, false, Thread.currentThread().getContextClassLoader());
    } catch (ClassNotFoundException e) {
      throw new JabetException("unknown task value type " + name, e);
    }
    if (!allowedValueTypes.test(type)) {
      throw new JabetException("task value type " + name + " is not allowed");
    }
    return type;
  }
}
