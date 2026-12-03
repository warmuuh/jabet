package com.github.warmuuh.jabet.jackson;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import com.github.warmuuh.jabet.core.Failure;
import com.github.warmuuh.jabet.core.FailureKind;
import com.github.warmuuh.jabet.core.NodeId;
import com.github.warmuuh.jabet.core.NodeMemory;
import com.github.warmuuh.jabet.core.RunId;
import com.github.warmuuh.jabet.core.TreeRef;
import com.github.warmuuh.jabet.core.TreeState;
import com.github.warmuuh.jabet.core.TreeState.InboxEvent;
import com.github.warmuuh.jabet.exception.JabetException;
import com.github.warmuuh.jabet.spi.JabetCodec;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.Set;
import tools.jackson.databind.DatabindContext;
import tools.jackson.databind.DefaultTyping;
import tools.jackson.databind.JavaType;
import tools.jackson.core.TreeNode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.jsontype.PolymorphicTypeValidator;
import tools.jackson.databind.jsontype.impl.DefaultTypeResolverBuilder;

/**
 * JSON codec on Jackson 3.
 * <ul>
 *   <li>Tree state: {@code {"runId": ..., "treeName": ..., "memory": {"root/0": {"@type": ..., ...}},
 *       "events": [...], "failure": {...}, "failureCount": ...}}; node memory records are written with their class name, so custom
 *       {@link NodeMemory} types work without registration; inbox events like task values.</li>
 *   <li>Blackboard: plain JSON of the registered blackboard type.</li>
 *   <li>Task values: {@code {"type": <class name>, "value": ...}}; lists, sets and maps are
 *       decoded as {@link ArrayList}, {@link LinkedHashSet} and {@link LinkedHashMap}.</li>
 *   <li>Everywhere: properties declared as {@code Object}, as an unbound type variable (e.g.
 *       {@code T value} of a generic record, or the elements of a {@code List<MyRecord>} task
 *       value) or as an interface or abstract class (e.g. {@code HumanConversation conversation})
 *       are written with their class name, so they decode to the right type. Collections and maps
 *       themselves stay plain (their elements follow the same rule), and so do strings, booleans,
 *       ints and doubles. Types with their own {@code @JsonTypeInfo} keep it.</li>
 * </ul>
 * Encoded data names classes that are loaded when decoding, so it must come from a trusted store.
 * Restrict the value types (task values and {@code Object} properties) with
 * {@link #JacksonCodec(JsonMapper, Predicate)} if needed.
 */
public final class JacksonCodec implements JabetCodec {

  @JsonTypeInfo(use = JsonTypeInfo.Id.CLASS, property = "@type")
  private interface NodeMemoryMixin {}

  /**
   * {@code failure} and {@code failureCount} are missing in states written before failures were
   * kept, {@code startedAt} in states written before metrics.
   */
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private record EncodedState(String runId, String treeName, Integer treeVersion, String treeFingerprint,
                              Map<String, NodeMemory> memory,
                              List<EncodedEvent> events, EncodedFailure failure, Long failureCount,
                              Instant startedAt) {}

  private record EncodedFailure(String nodeId, FailureKind kind, String type, String message) {

    static EncodedFailure of(Failure failure) {
      return new EncodedFailure(failure.nodeId() == null ? null : failure.nodeId().id(),
          failure.kind(), failure.type(), failure.message());
    }

    Failure decode() {
      return new Failure(nodeId == null ? null : new NodeId(nodeId), kind, type, message);
    }
  }

  private record EncodedValue(String type, JsonNode value) {}

  /** {@code receivedAt} is missing in states written before events could expire. */
  private record EncodedEvent(String type, JsonNode value, Instant receivedAt) {}

  private final JsonMapper mapper;
  private final Predicate<Class<?>> allowedValueTypes;

  /** Codec with a default {@link JsonMapper}, allowing any task value type. */
  public JacksonCodec() {
    this(JsonMapper.builder().build(), type -> true);
  }

  /**
   * @param baseMapper mapper with the application's modules and settings, e.g. the one of Spring
   * @param allowedValueTypes decides which classes may be decoded as task values and as values of
   *     {@code Object}, interface or abstract properties
   */
  public JacksonCodec(JsonMapper baseMapper, Predicate<Class<?>> allowedValueTypes) {
    PolymorphicTypeValidator validator = new TypeValidator(allowedValueTypes);
    this.mapper = baseMapper.rebuild()
        .addMixIn(NodeMemory.class, NodeMemoryMixin.class)
        .polymorphicTypeValidator(validator)
        .setDefaultTyping(new ValueTyping(validator))
        .build();
    this.allowedValueTypes = allowedValueTypes;
  }

  @Override
  public String encodeState(TreeState state) {
    Map<String, NodeMemory> memory = new TreeMap<>(); // sorted for stable, diff-friendly output
    state.memorySnapshot().forEach((nodeId, nodeMemory) -> memory.put(nodeId.id(), nodeMemory));
    List<EncodedEvent> events = state.inboxSnapshot().stream().map(entry -> {
      EncodedValue value = toEncodedValue(entry.event());
      return new EncodedEvent(value.type(), value.value(), entry.receivedAt());
    }).toList();
    return mapper.writeValueAsString(
        new EncodedState(state.runId().id(), state.treeName(),
            state.tree() == null ? null : state.tree().version(),
            state.tree() == null ? null : state.tree().fingerprint(), memory, events,
            state.lastFailure().map(EncodedFailure::of).orElse(null),
            state.failureCount() == 0 ? null : state.failureCount(),
            state.startedAt().orElse(null)));
  }

  @Override
  public TreeState decodeState(String encoded) {
    EncodedState decoded = mapper.readValue(encoded, EncodedState.class);
    Map<NodeId, NodeMemory> memory = new LinkedHashMap<>();
    decoded.memory().forEach((nodeId, nodeMemory) -> memory.put(new NodeId(nodeId), nodeMemory));
    List<InboxEvent> inbox = decoded.events() == null ? List.of()
        : decoded.events().stream().map(event -> new InboxEvent(
            fromEncodedValue(new EncodedValue(event.type(), event.value())), event.receivedAt())).toList();
    TreeRef tree = decoded.treeName() == null ? null // states from before fingerprints match no tree
        : new TreeRef(decoded.treeName(), Objects.requireNonNullElse(decoded.treeVersion(), 1),
            Objects.requireNonNullElse(decoded.treeFingerprint(), ""));
    TreeState state = TreeState.restoreWithInbox(new RunId(decoded.runId()), tree, memory, inbox);
    state.restoreFailures(decoded.failure() == null ? null : decoded.failure().decode(),
        decoded.failureCount() == null ? 0 : decoded.failureCount());
    state.startedAt(decoded.startedAt());
    return state;
  }

  @Override
  public String encodeBlackboard(Object blackboard) {
    return mapper.writeValueAsString(blackboard);
  }

  @Override
  public <BB> BB decodeBlackboard(String encoded, Class<BB> type) {
    return mapper.readValue(encoded, type);
  }

  /**
   * Fails if the type has properties that are written but can't be read back and are backed by a
   * field, e.g. a final field or a collection with only a getter: Jackson would silently drop their
   * values when decoding. Computed getters without a field are fine.
   */
  @Override
  public void checkBlackboardType(Class<?> type) {
    Set<String> written = new TreeSet<>();
    mapper._serializationContext().findValueSerializer(type).properties()
        .forEachRemaining(property -> written.add(property.getName()));
    mapper._deserializationContext().findRootValueDeserializer(mapper.constructType(type))
        .getKnownPropertyNames().forEach(name -> written.remove(String.valueOf(name)));
    written.removeIf(name -> !hasInstanceField(type, name));
    if (!written.isEmpty()) {
      throw new JabetException("blackboard " + type.getName() + ": " + written
          + " would be lost when the run is restored, as they can't be set (final field or no setter)."
          + " Make the fields non-final with setters, or @JsonIgnore them");
    }
  }

  private static boolean hasInstanceField(Class<?> type, String name) {
    for (Class<?> current = type; current != null && current != Object.class; current = current.getSuperclass()) {
      for (Field field : current.getDeclaredFields()) {
        int modifiers = field.getModifiers();
        if (field.getName().equals(name) && !Modifier.isStatic(modifiers) && !Modifier.isTransient(modifiers)) {
          return true;
        }
      }
    }
    return false;
  }

  @Override
  public String encodeValue(Object value) {
    return mapper.writeValueAsString(toEncodedValue(value));
  }

  @Override
  public Object decodeValue(String encoded) {
    return fromEncodedValue(mapper.readValue(encoded, EncodedValue.class));
  }

  private EncodedValue toEncodedValue(Object value) {
    return value == null ? new EncodedValue(null, null)
        : new EncodedValue(typeName(value), mapper.valueToTree(value));
  }

  /** Immutable collections like {@code List.of()} can't be instantiated by name. */
  private static String typeName(Object value) {
    return switch (value) {
      case List<?> list -> ArrayList.class.getName();
      case Set<?> set -> LinkedHashSet.class.getName();
      case Map<?, ?> map -> LinkedHashMap.class.getName();
      default -> value.getClass().getName();
    };
  }

  private Object fromEncodedValue(EncodedValue encoded) {
    if (encoded.type() == null) {
      return null;
    }
    return mapper.treeToValue(encoded.value(), loadValueType(encoded.type()));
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

  /**
   * Like {@link DefaultTyping#JAVA_LANG_OBJECT}, plus interfaces and abstract classes: their values
   * can't be decoded without a class name. Unlike {@link DefaultTyping#OBJECT_AND_NON_CONCRETE},
   * collections and maps are left out: they decode fine as plain JSON, and immutable ones like
   * {@code List.of()} couldn't be instantiated by name.
   */
  private static final class ValueTyping extends DefaultTypeResolverBuilder {

    ValueTyping(PolymorphicTypeValidator validator) {
      super(validator, DefaultTyping.JAVA_LANG_OBJECT, "@type");
    }

    @Override
    public boolean useForType(JavaType type) {
      JavaType valueType = type;
      while (valueType.isArrayType()) {
        valueType = valueType.getContentType();
      }
      while (valueType.isReferenceType()) {
        valueType = valueType.getReferencedType();
      }
      if (valueType.isJavaLangObject()) {
        return true;
      }
      return !valueType.isConcrete() && !valueType.isContainerType() && !valueType.isPrimitive()
          && !TreeNode.class.isAssignableFrom(valueType.getRawClass());
    }
  }

  /** Node memory is always allowed; other polymorphic values only if {@code allowedValueTypes} says so. */
  private static final class TypeValidator extends PolymorphicTypeValidator.Base {

    private final Predicate<Class<?>> allowedValueTypes;

    TypeValidator(Predicate<Class<?>> allowedValueTypes) {
      this.allowedValueTypes = allowedValueTypes;
    }

    @Override
    public Validity validateSubType(DatabindContext context, JavaType baseType, JavaType subType) {
      Class<?> type = subType.getRawClass();
      return NodeMemory.class.isAssignableFrom(type) || allowedValueTypes.test(type)
          ? Validity.ALLOWED : Validity.DENIED;
    }
  }
}
